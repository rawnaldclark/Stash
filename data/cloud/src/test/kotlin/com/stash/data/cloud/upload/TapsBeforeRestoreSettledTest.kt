package com.stash.data.cloud.upload

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import com.stash.core.data.db.LibrarySwaps
import com.stash.core.data.db.StashDatabase
import com.stash.core.data.db.entity.CloudAccountEntity
import com.stash.core.data.db.entity.CloudUploadEntity
import com.stash.core.data.db.entity.CloudUploadOrigin
import com.stash.core.data.db.entity.CloudUploadState
import com.stash.core.data.db.entity.TrackEntity
import com.stash.core.model.MusicSource
import com.stash.data.cloud.CloudConfig
import com.stash.data.cloud.LibraryAtStart
import com.stash.data.cloud.noSignIns
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** A tap that comes before the start has settled a restore (its first try failed, or it is still at it): it settles it first. */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [33])
class TapsBeforeRestoreSettledTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val files = MemoryAudioFiles()
    private val libraries = mutableListOf<StashDatabase>()

    /** The app, with nothing begun by itself: [CloudUploads.start] is not called. */
    private inner class App(val db: StashDatabase) {
        val dao = db.cloudDao()
        val library = LibraryAtStart(context)
        val runner = CloudUploadsTest.FakeRunner()
        val settings = PrefsCloudUploadSettings(context, library)
        val restore = UploadsAfterRestore(dao, settings, library)
        val uploads = CloudUploads(dao, settings, runner, CloudConfig("", "", "com.stash.app", googleDriveEnabled = true), restore, files, noSignIns())
        suspend fun state(track: Long) = dao.getUpload(track)?.state
    }

    @After fun tearDown() = libraries.forEach { it.close() }

    private fun library() = Room.inMemoryDatabaseBuilder(context, StashDatabase::class.java).allowMainThreadQueries().build().also { libraries += it }

    private suspend fun StashDatabase.account(id: String) =
        cloudDao().insertAccount(CloudAccountEntity(provider = "gdrive", remoteId = id, displayName = id, connectedAt = 1))

    private suspend fun StashDatabase.download(title: String) = trackDao().insert(
        TrackEntity(title = title, artist = "A", isDownloaded = true, filePath = "/m/$title.opus", source = MusicSource.SPOTIFY, spotifyUri = "spotify:track:$title"),
    )

    private inner class Restored(val app: App, val me: Long, val other: Long, val theirs: Long, val waiting: Long, val plain: Long)

    /** Backup was on for "me"; the restored library has "me" too, another account, and the queue of its day on that one. */
    private suspend fun restored(): Restored {
        val old = library()
        App(old).uploads.setBackup(old.account("me"), on = true)
        val db = library()
        val me = db.account("me")
        val other = db.account("other")
        val theirs = db.download("queued on the day of the backup")
        db.cloudDao().putUpload(CloudUploadEntity(theirs, other, CloudUploadState.QUEUED.name, CloudUploadOrigin.MANUAL.name, queuedAt = 1, updatedAt = 1))
        val waiting = db.download("only counted")
        db.cloudDao().putUpload(CloudUploadEntity(waiting, other, CloudUploadState.EXISTING.name, CloudUploadOrigin.BACKUP.name, queuedAt = 1, updatedAt = 1))
        val plain = db.download("no row")
        LibrarySwaps.count(context).let { context.getSharedPreferences("library_swaps", Context.MODE_PRIVATE).edit().putLong("count", it + 1).commit() }
        return Restored(App(db), me, other, theirs, waiting, plain)
    }

    private suspend fun Restored.nextStart() = App(app.db).also { it.restore.settle() }

    @Test fun `backup switched on for another account`() = runTest {
        with(restored()) {
            app.uploads.setBackup(other, on = true)
            val next = nextStart()
            assertThat(next.settings.restoredAt.value).isNotNull()
            assertThat(next.state(theirs)).isEqualTo("EXISTING")
            assertThat(next.settings.backupAccountId.value).isEqualTo(other)
        }
    }

    @Test fun `backup switched off right away stays off`() = runTest {
        with(restored()) {
            app.uploads.setBackup(me, on = false)
            assertThat(nextStart().settings.backupAccountId.value).isNull()
        }
    }

    @Test fun `another account chosen for saves`() = runTest {
        with(restored()) {
            app.uploads.setSaveAccount(other)
            val next = nextStart()
            assertThat(next.settings.restoredAt.value).isNotNull()
            assertThat(next.state(theirs)).isEqualTo("EXISTING")
            assertThat(next.settings.saveAccountId.value).isEqualTo(other)
        }
    }

    @Test fun `what is asked for by Back up existing is still asked for at the next start`() = runTest {
        with(restored()) {
            assertThat(app.uploads.backUpExisting(other)).isEqualTo(2)
            assertThat(nextStart().state(waiting)).isEqualTo("QUEUED")
        }
    }

    @Test fun `try again starts nothing that wasn't asked for`() = runTest {
        with(restored()) {
            app.uploads.resume(me)
            assertThat(app.runner.kicks).isEqualTo(0)
        }
    }

    @Test fun `an account removed`() = runTest {
        with(restored()) {
            app.uploads.removingAccount(me) { app.dao.deleteAccountRow(me) }
            assertThat(app.runner.kicks).isEqualTo(0)
            val next = nextStart()
            assertThat(next.settings.backupAccountId.value).isNull()
            assertThat(next.state(theirs)).isEqualTo("EXISTING")
        }
    }

    @Test fun `downloads that stopped being cloud songs are counted`() = runTest {
        with(restored()) {
            app.uploads.countRemovedDownloads()
            assertThat(app.state(plain)).isEqualTo("EXISTING")
        }
    }
}
