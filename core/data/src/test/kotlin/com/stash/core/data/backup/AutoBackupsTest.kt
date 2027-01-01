package com.stash.core.data.backup

import android.content.Context
import android.net.Uri
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.testing.SynchronousExecutor
import androidx.work.testing.WorkManagerTestInitHelper
import com.google.common.truth.Truth.assertThat
import io.mockk.mockk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertThrows
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.io.IOException
import java.time.ZoneOffset
import java.util.concurrent.TimeUnit

/**
 * [AutoBackups]: what is saved, what is kept, and what is never deleted. The folder is a plain one here; that Android's own
 * folder access works the same is for a phone to show.
 */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [33])
class AutoBackupsTest {

    @get:Rule val tmp = TemporaryFolder()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val scope = CoroutineScope(Dispatchers.IO + Job())
    private lateinit var dir: File
    private lateinit var store: AutoBackupStore
    private lateinit var backups: AutoBackups
    private var clock = 1_798_300_000_000L

    /** A folder on this machine; [gone] is one that was deleted, or that Stash may not write to any more. */
    private class Folders(context: Context) : BackupFolders(context) {
        var gone = false
        var full = false

        override fun at(tree: Uri): BackupFolder? = if (gone) null else object : BackupFolder {
            private val dir = File(tree.path!!)
            override val name: String = dir.name
            override fun create(fileName: String): Uri? = if (full) null else Uri.fromFile(File(dir, fileName).apply { createNewFile() })
            override fun delete(file: Uri): Boolean = File(file.path!!).delete()
        }
    }

    private lateinit var folders: Folders

    @Before fun setUp() {
        WorkManagerTestInitHelper.initializeTestWorkManager(
            context,
            Configuration.Builder().setExecutor(SynchronousExecutor()).setTaskExecutor(SynchronousExecutor()).build(),
        )
        dir = tmp.newFolder("Backups")
        store = AutoBackupStore(PreferenceDataStoreFactory.create(scope = scope) { File(tmp.root, "auto_backup.preferences_pb") })
        folders = Folders(context)
        backups = AutoBackups(context, store, folders, mockk(relaxed = true)).apply {
            write = { File(it.path!!).writeText("a backup") }
            now = { clock }
        }
    }

    @After fun tearDown() {
        scope.cancel()
        WorkManagerTestInitHelper.closeWorkDatabase()
    }

    private fun names() = dir.list()!!.sorted()

    private fun job(): WorkInfo? = WorkManager.getInstance(context).getWorkInfosForUniqueWork(AutoBackups.UNIQUE_NAME).get().singleOrNull()

    @Test fun `they are off until turned on, and then need a folder`() = runBlocking<Unit> {
        assertThat(backups.state.first().every).isNull()
        assertThat(backups.save()).isEqualTo(AutoBackups.Outcome.OFF)
        assertThat(backups.turnOn(AutoBackupEvery.DAY)).isFalse()
        assertThat(backups.state.first().every).isNull()
        assertThat(job()).isNull()
        assertThat(names()).isEmpty()
    }

    @Test fun `picking a folder turns them on, and each one saved is dated`() = runBlocking<Unit> {
        backups.setFolder(Uri.fromFile(dir), AutoBackupEvery.WEEK)
        assertThat(job()!!.state).isEqualTo(WorkInfo.State.ENQUEUED)
        assertThat(job()!!.periodicityInfo!!.repeatIntervalMillis).isEqualTo(TimeUnit.DAYS.toMillis(7))

        assertThat(backups.save()).isEqualTo(AutoBackups.Outcome.SAVED)

        assertThat(names()).containsExactly(AutoBackups.fileName(clock))
        val state = backups.state.first()
        assertThat(state.every).isEqualTo(AutoBackupEvery.WEEK)
        assertThat(state.folderName).isEqualTo("Backups")
        assertThat(state.lastSavedAt).isEqualTo(clock)
        assertThat(state.problem).isNull()
    }

    @Test fun `only the newest stay, and no file Stash didn't save is touched`() = runBlocking<Unit> {
        val byHand = File(dir, "stash-backup.zip").apply { writeText("mine") }
        val otherPhone = File(dir, "stash-backup-2020-01-01-0000.zip").apply { writeText("another phone's") }
        backups.setFolder(Uri.fromFile(dir), AutoBackupEvery.DAY)
        val saved = (0 until AutoBackups.KEEP + 3).map { day ->
            clock += TimeUnit.DAYS.toMillis(1)
            assertThat(backups.save()).isEqualTo(AutoBackups.Outcome.SAVED)
            AutoBackups.fileName(clock)
        }

        assertThat(names()).containsExactlyElementsIn(saved.takeLast(AutoBackups.KEEP) + byHand.name + otherPhone.name)
        assertThat(store.files()).hasSize(AutoBackups.KEEP)
    }

    @Test fun `one that breaks off leaves no half file, says so, and the next one clears it`() = runBlocking<Unit> {
        backups.setFolder(Uri.fromFile(dir), AutoBackupEvery.DAY)
        assertThat(backups.save()).isEqualTo(AutoBackups.Outcome.SAVED)
        val good = names()
        val savedAt = clock

        clock += TimeUnit.DAYS.toMillis(1)
        val works = backups.write
        backups.write = { File(it.path!!).writeText("ha"); throw IOException("No space left on device") }
        assertThat(backups.save()).isEqualTo(AutoBackups.Outcome.NOT_SAVED)
        assertThat(names()).isEqualTo(good)
        assertThat(backups.state.first().problem).isEqualTo(AutoBackupProblem.NOT_SAVED)
        assertThat(backups.state.first().lastSavedAt).isEqualTo(savedAt)

        backups.write = works
        assertThat(backups.save()).isEqualTo(AutoBackups.Outcome.SAVED)
        assertThat(backups.state.first().problem).isNull()
        assertThat(names()).hasSize(2)
    }

    @Test fun `one that Android stops half-way leaves no half file either`() {
        runBlocking { backups.setFolder(Uri.fromFile(dir), AutoBackupEvery.DAY) }
        backups.write = { File(it.path!!).writeText("ha"); throw CancellationException("stopped") }
        assertThrows(CancellationException::class.java) { runBlocking { backups.save() } }
        assertThat(names()).isEmpty()
    }

    @Test fun `a folder that is gone is a problem of its own, and picking one again clears it`() = runBlocking<Unit> {
        backups.setFolder(Uri.fromFile(dir), AutoBackupEvery.DAY)
        folders.gone = true
        assertThat(backups.save()).isEqualTo(AutoBackups.Outcome.FOLDER_GONE)
        assertThat(backups.state.first().problem).isEqualTo(AutoBackupProblem.FOLDER)
        assertThat(backups.turnOn(AutoBackupEvery.WEEK)).isFalse()

        folders.gone = false
        backups.setFolder(Uri.fromFile(dir), AutoBackupEvery.DAY)
        assertThat(backups.state.first().problem).isNull()
    }

    @Test fun `a folder that takes no new file is not one that is gone`() = runBlocking<Unit> {
        backups.setFolder(Uri.fromFile(dir), AutoBackupEvery.DAY)
        folders.full = true
        assertThat(backups.save()).isEqualTo(AutoBackups.Outcome.NOT_SAVED)
    }

    @Test fun `another folder starts anew, and what is in the first stays there`() = runBlocking<Unit> {
        backups.setFolder(Uri.fromFile(dir), AutoBackupEvery.DAY)
        backups.save()
        val first = names()
        val second = tmp.newFolder("Elsewhere")

        backups.setFolder(Uri.fromFile(second), AutoBackupEvery.DAY)
        assertThat(backups.state.first().lastSavedAt).isNull()
        repeat(AutoBackups.KEEP + 1) {
            clock += TimeUnit.DAYS.toMillis(1)
            backups.save()
        }

        assertThat(names()).isEqualTo(first)
        assertThat(second.list()!!.toList()).hasSize(AutoBackups.KEEP)
    }

    @Test fun `turned off, nothing runs, the files stay, and turning them on again asks for no folder`() = runBlocking<Unit> {
        backups.setFolder(Uri.fromFile(dir), AutoBackupEvery.DAY)
        backups.save()
        backups.turnOff()

        assertThat(job()!!.state).isEqualTo(WorkInfo.State.CANCELLED)
        assertThat(backups.save()).isEqualTo(AutoBackups.Outcome.OFF)
        assertThat(names()).hasSize(1)

        assertThat(backups.turnOn(AutoBackupEvery.WEEK)).isTrue()
        assertThat(job()!!.state).isEqualTo(WorkInfo.State.ENQUEUED)
        assertThat(backups.state.first().every).isEqualTo(AutoBackupEvery.WEEK)
    }

    @Test fun `an app start schedules nothing while they are off, and leaves a running schedule alone`() = runBlocking<Unit> {
        backups.ensureScheduled()
        assertThat(job()).isNull()

        backups.setFolder(Uri.fromFile(dir), AutoBackupEvery.DAY)
        val id = job()!!.id
        backups.ensureScheduled()
        assertThat(job()!!.id).isEqualTo(id)
    }

    @Test fun `the file's name says when it was saved`() {
        assertThat(AutoBackups.fileName(1_798_254_720_000L, ZoneOffset.UTC)).isEqualTo("stash-backup-2026-12-26-0312.zip")
    }
}
