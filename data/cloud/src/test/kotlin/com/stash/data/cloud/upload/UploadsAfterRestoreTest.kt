package com.stash.data.cloud.upload

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import com.stash.core.auth.model.ServiceToken
import com.stash.core.data.db.LibrarySwaps
import com.stash.core.data.db.StashDatabase
import com.stash.core.data.db.dao.CloudDao
import com.stash.core.data.db.entity.CloudAccountEntity
import com.stash.core.data.db.entity.CloudItemEntity
import com.stash.core.data.db.entity.CloudUploadEntity
import com.stash.core.data.db.entity.CloudUploadOrigin
import com.stash.core.data.db.entity.CloudUploadState
import com.stash.core.data.db.entity.TrackEntity
import com.stash.core.model.CloudProvider
import com.stash.core.model.MusicSource
import com.stash.data.cloud.CloudConfig
import com.stash.data.cloud.LibraryAtStart
import com.stash.data.cloud.auth.CloudTokenManager
import com.stash.data.cloud.auth.TokenResult
import com.stash.data.cloud.noSignIns
import com.stash.data.cloud.provider.gdrive.GoogleDriveProvider
import com.stash.data.cloud.provider.gdrive.MemoryTokenStore
import com.stash.data.cloud.provider.gdrive.driveFolderRow
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * A phone that saves to Google Drive and gets a backup restored over its library. The settings and the sign-ins stay on the
 * phone; the accounts, the songs and the upload queue are the backup's. The real settings, DAO, token manager and
 * [CloudUploads], and new ones for every start of the app, as on a phone.
 */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [33])
class UploadsAfterRestoreTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val prefs = context.getSharedPreferences("cloud_gdrive_uploads", Context.MODE_PRIVATE)
    private val libraries = mutableListOf<StashDatabase>()
    private var running: App? = null

    /** The music folder and the sign-ins: a restore leaves them alone. */
    private val files = MemoryAudioFiles()
    private val signIns = MemoryTokenStore()

    /** The app from one start to the next, with [db] as its library. */
    private inner class App(val db: StashDatabase, val dao: CloudDao = db.cloudDao(), val library: LibraryAtStart = LibraryAtStart(context)) {
        val runner = CloudUploadsTest.FakeRunner()
        val settings = PrefsCloudUploadSettings(context, library)
        val restore = UploadsAfterRestore(dao, settings, library)
        val tokens = CloudTokenManager(signIns, emptyMap(), dao, library)
        val uploads = CloudUploads(dao, settings, runner, CloudConfig("", "", "com.stash.app", googleDriveEnabled = true), restore, files, { tokens })

        suspend fun signedIn(account: Long) = tokens.hasToken(CloudProvider.GOOGLE_DRIVE, account)

        suspend fun state(track: Long) = dao.getUpload(track)?.state

        suspend fun queued() = dao.countQueuedUploads(emptyList())

        /**
         * A song the user downloads now, once the watcher has looked at it: by then it has looked at everything else too. With
         * backup off nothing looks, so that only waits as long as a look would have taken. Nobody is this quick right after a
         * restore, so it waits until the start has settled that.
         */
        suspend fun downloadsNow(title: String, backupOn: Boolean = true): Long = withContext(Dispatchers.Default) {
            withTimeout(CloudUploadsTest.WATCHER_LIMIT_MS) { while (settings.kept().library != library.count) delay(20) }
            val track = db.download(title)
            if (backupOn) withTimeout(CloudUploadsTest.WATCHER_LIMIT_MS) { while (dao.getUpload(track) == null) delay(20) }
            else delay(CloudUploadsTest.WATCHER_PASS_MS)
            track
        }
    }

    @After fun tearDown() {
        running?.uploads?.stopWatching()
        libraries.forEach { it.close() }
    }

    private fun library(): StashDatabase =
        Room.inMemoryDatabaseBuilder(context, StashDatabase::class.java).allowMainThreadQueries().build().also { libraries += it }

    private suspend fun StashDatabase.account(remoteId: String, provider: String = "gdrive"): Long = cloudDao().insertAccount(
        CloudAccountEntity(provider = provider, remoteId = remoteId, displayName = remoteId, connectedAt = libraries.indexOf(this).toLong()),
    )

    /** A download, its file written [at] this time. */
    private suspend fun StashDatabase.download(title: String, at: Long = System.currentTimeMillis()): Long {
        files.written["/m/$title.opus"] = at
        return trackDao().insert(
            TrackEntity(title = title, artist = "A", isDownloaded = true, filePath = "/m/$title.opus", source = MusicSource.SPOTIFY, spotifyUri = "spotify:track:$title"),
        )
    }

    private suspend fun StashDatabase.upload(
        track: Long, account: Long, state: CloudUploadState, origin: CloudUploadOrigin = CloudUploadOrigin.BACKUP, session: String? = null,
        attempts: Int = 0,
    ) = cloudDao().putUpload(
        CloudUploadEntity(
            trackId = track, accountId = account, state = state.name, origin = origin.name, queuedAt = 1, updatedAt = 1, attempts = attempts,
            sessionUri = session, sessionSize = session?.let { 10L }, sessionMd5 = session?.let { "md5" }, bytesSent = if (session != null) 5 else 0,
        ),
    )

    /** The app starts with [db] as its library, after the one that was running is gone. */
    private fun start(db: StashDatabase, dao: CloudDao = db.cloudDao(), library: LibraryAtStart = LibraryAtStart(context)): App {
        running?.uploads?.stopWatching()
        return App(db, dao, library).also {
            running = it
            it.uploads.start()
        }
    }

    /** What a restore does while the app runs: its library is closed, and it is noted that another one is in its place. */
    private fun swapLibraryOf(app: App) {
        app.db.close()
        val swaps = LibrarySwaps.count(context)
        context.getSharedPreferences("library_swaps", Context.MODE_PRIVATE).edit().putLong("count", swaps + 1).commit()
        assertThat(LibrarySwaps.count(context)).isEqualTo(swaps + 1)
    }

    /** A phone with "Back up my downloads" on for [remoteId], and a song that went to its Drive. */
    private suspend fun backingUpTo(remoteId: String): App {
        val db = library()
        val account = db.account(remoteId)
        val app = start(db)
        app.tokens.saveNew(CloudProvider.GOOGLE_DRIVE, account, remoteId, TokenResult("token", "$remoteId@example.com", 3600))
        app.uploads.setBackup(account, on = true)
        app.settings.put(account, "Stash", "stash-folder")
        app.settings.setDriveFull(account, true)
        return app
    }

    @Test fun `the phone's own older backup - still signed in and backing up, and the old downloads are only counted`() = runTest {
        val before = backingUpTo("me")
        // From before backup was switched on: the account is there, and no download has an upload row.
        val backup = library()
        val me = backup.account("me")
        val old = List(3) { backup.download("old$it") }

        swapLibraryOf(before)
        val app = start(backup)
        val fresh = app.downloadsNow("fresh")

        assertThat(app.state(fresh)).isEqualTo(CloudUploadState.QUEUED.name)
        for (track in old) assertThat(app.state(track)).isEqualTo(CloudUploadState.EXISTING.name)
        assertThat(app.queued()).isEqualTo(1)
        assertThat(app.signedIn(me)).isTrue()
        val card = app.uploads.status(me).first()
        assertThat(card.backupOn).isTrue()
        assertThat(card.existing).isEqualTo(3)
        assertThat(app.uploads.saveAccountId()).isEqualTo(me)
        // They go when the listener asks for it.
        assertThat(app.uploads.backUpExisting(me)).isEqualTo(3)
        assertThat(app.queued()).isEqualTo(4)
    }

    @Test fun `another phone's library with another account under the same number - signed out and backup is off`() = runTest {
        val before = backingUpTo("me")
        val backup = library()
        val other = backup.account("someone else")
        assertThat(other).isEqualTo(before.settings.backupAccountId.value)
        val theirs = List(3) { backup.download("theirs$it") }

        swapLibraryOf(before)
        val app = start(backup)
        val fresh = app.downloadsNow("fresh", backupOn = false)

        assertThat(app.settings.backupAccountId.value).isNull()
        assertThat(app.signedIn(other)).isFalse()
        assertThat(app.uploads.isBackupAccount(other)).isFalse()
        assertThat(app.uploads.status(other).first().backupOn).isFalse()
        for (track in theirs + fresh) assertThat(app.state(track)).isNull()
        assertThat(app.runner.kicks).isEqualTo(0)
        // A song the listener saves by hand still goes: that is asked for here.
        app.uploads.save(listOf(theirs[0]))
        assertThat(app.queued()).isEqualTo(1)
    }

    @Test fun `the account isn't in the restored library - backup is off and stays off`() = runTest {
        val before = backingUpTo("me")
        val backup = library()
        val old = backup.download("old")

        swapLibraryOf(before)
        val app = start(backup)
        app.restore.settle()

        assertThat(app.settings.backupAccountId.value).isNull()
        assertThat(app.uploads.saveAccountId()).isNull()
        // Connected again, with the number it had before: it is the listener's to switch on.
        val me = backup.account("me")
        val fresh = app.downloadsNow("fresh", backupOn = false)
        assertThat(app.uploads.status(me).first().backupOn).isFalse()
        assertThat(listOf(app.state(old), app.state(fresh))).containsExactly(null, null)
        assertThat(app.runner.kicks).isEqualTo(0)
    }

    @Test fun `the account has another number there - backup and saves go with it`() = runTest {
        val before = backingUpTo("me")
        val backup = library()
        val other = backup.account("someone else")
        val me = backup.account("me")
        val old = backup.download("old")

        swapLibraryOf(before)
        val app = start(backup)
        val fresh = app.downloadsNow("fresh")
        app.uploads.save(listOf(old))

        assertThat(app.uploads.saveAccountId()).isEqualTo(me)
        assertThat(app.uploads.status(me).first().backupOn).isTrue()
        assertThat(app.uploads.status(other).first().backupOn).isFalse()
        for (track in listOf(old, fresh)) assertThat(app.dao.getUpload(track)!!.accountId).isEqualTo(me)
        // Its sign-in is still under the old number, so it asks for a Reconnect, and nobody else has it.
        assertThat(listOf(app.signedIn(me), app.signedIn(other))).containsExactly(false, false)
        // At the start after that nothing is settled again: what was asked for since still waits to go.
        val again = start(backup)
        again.restore.settle()
        assertThat(again.settings.backupAccountId.value).isEqualTo(me)
        assertThat(again.queued()).isEqualTo(2)
    }

    @Test fun `a full Drive and the remembered folders are the old library's`() = runTest {
        val before = backingUpTo("me")
        val account = before.settings.backupAccountId.value!!
        val backup = library()
        assertThat(backup.account("me")).isEqualTo(account)

        swapLibraryOf(before)
        val app = start(backup)
        app.restore.settle()

        assertThat(app.settings.fullAccounts.value).isEmpty()
        assertThat(app.settings.get(account, "Stash")).isNull()
        assertThat(prefs.all.keys.none { it.startsWith("drive_full:") || it.startsWith("folder:") }).isTrue()
        // What is noted from here on stays.
        app.settings.setDriveFull(account, true)
        app.settings.put(account, "Stash", "new-folder")
        val again = start(backup)
        again.restore.settle()
        assertThat(again.settings.fullAccounts.value).containsExactly(account)
        assertThat(again.settings.get(account, "Stash")).isEqualTo("new-folder")
    }

    @Test fun `what was queued on the day of the backup waits to be asked for`() = runTest {
        val before = backingUpTo("me")
        val backup = library()
        val me = backup.account("me")
        val byHand = backup.download("by hand").also { backup.upload(it, me, CloudUploadState.QUEUED, CloudUploadOrigin.MANUAL) }
        val halfSent = backup.download("half sent").also { backup.upload(it, me, CloudUploadState.QUEUED, session = "https://session/1", attempts = 2) }
        val failed = backup.download("failed").also { backup.upload(it, me, CloudUploadState.FAILED, session = "https://session/2") }
        val saved = backup.download("saved").also { backup.upload(it, me, CloudUploadState.DONE) }

        swapLibraryOf(before)
        val app = start(backup)
        app.restore.settle()

        assertThat(app.queued()).isEqualTo(0)
        assertThat(app.state(byHand)).isEqualTo(CloudUploadState.EXISTING.name)
        assertThat(app.state(halfSent)).isEqualTo(CloudUploadState.EXISTING.name)
        assertThat(app.state(failed)).isEqualTo(CloudUploadState.FAILED.name)
        assertThat(app.state(saved)).isEqualTo(CloudUploadState.DONE.name)
        // A session needs no sign-in: carried on, it could end in another phone's Drive.
        for (track in listOf(halfSent, failed)) app.dao.getUpload(track)!!.let {
            assertThat(it.sessionUri).isNull()
            assertThat(it.bytesSent).isEqualTo(0)
        }
        // Asked for again it has all its tries.
        assertThat(app.dao.getUpload(halfSent)!!.attempts).isEqualTo(0)
        assertThat(app.runner.kicks).isEqualTo(0)
    }

    @Test fun `the queue of the backup's day waits also when nothing was chosen on this phone`() = runTest {
        val before = start(library())
        // Its own start is over before anyone restores, as on a phone: that is when it writes down which library it began with.
        before.restore.settle()
        val backup = library()
        val theirs = backup.account("someone else")
        val queued = backup.download("queued").also { backup.upload(it, theirs, CloudUploadState.QUEUED, CloudUploadOrigin.MANUAL) }

        swapLibraryOf(before)
        val app = start(backup)
        app.restore.settle()

        assertThat(app.state(queued)).isEqualTo(CloudUploadState.EXISTING.name)
        assertThat(app.runner.kicks).isEqualTo(0)
        // Saving it by hand again is asking for it here, and the next start leaves that alone.
        app.uploads.save(listOf(queued))
        // Once or twice: the start's own look at the queue can come only now, find the song and ask for the same run.
        assertThat(app.runner.kicks).isAtLeast(1)
        val again = start(backup)
        again.restore.settle()
        assertThat(again.state(queued)).isEqualTo(CloudUploadState.QUEUED.name)
    }

    @Test fun `downloads that aren't on this phone are no new downloads when they come again`() = runTest {
        val before = backingUpTo("me")
        val backup = library()
        val me = backup.account("me")
        backup.download("here")
        val gone = backup.download("gone")
        // The app's own look for missing files can come first: the song is then no download any more.
        backup.trackDao().resetMissingFile(gone, "/m/gone.opus", now = 5)

        swapLibraryOf(before)
        val app = start(backup)
        app.restore.settle()
        // The card offers what is here, and a tap leaves the other one waiting instead of giving it up.
        assertThat(app.uploads.status(me).first().existing).isEqualTo(1)
        assertThat(app.uploads.backUpExisting(me)).isEqualTo(1)
        // "Download N again" writes a new file.
        files.written["/m/again.opus"] = System.currentTimeMillis()
        val track = backup.trackDao().getById(gone)!!
        backup.trackDao().update(track.copy(isDownloaded = true, filePath = "/m/again.opus", downloadMissingAt = null))
        app.downloadsNow("fresh")

        assertThat(app.state(gone)).isEqualTo(CloudUploadState.EXISTING.name)
        assertThat(app.uploads.status(me).first().existing).isEqualTo(1)
        assertThat(app.queued()).isEqualTo(2)
    }

    @Test fun `songs a sync finds again after a restore are only counted, new ones are sent`() = runTest {
        val before = backingUpTo("me")
        val lastWeek = System.currentTimeMillis() - 7 * 24 * 60 * 60_000L
        val backup = library()
        val me = backup.account("me")

        swapLibraryOf(before)
        val app = start(backup)
        app.restore.settle()
        // Downloaded since the backup was made: their files are in the folder, and a sync puts them in the library again.
        val foundAgain = backup.download("found again", at = lastWeek)
        val noTelling = backup.download("no telling").also { files.written.clear() }
        files.written["/m/found again.opus"] = lastWeek
        val fresh = app.downloadsNow("fresh")

        assertThat(app.state(fresh)).isEqualTo(CloudUploadState.QUEUED.name)
        assertThat(app.state(foundAgain)).isEqualTo(CloudUploadState.EXISTING.name)
        assertThat(app.state(noTelling)).isEqualTo(CloudUploadState.EXISTING.name)
        assertThat(app.queued()).isEqualTo(1)
        assertThat(app.uploads.status(me).first().existing).isEqualTo(2)
        // The same at every start from then on.
        val again = start(backup)
        val later = backup.download("found later", at = lastWeek)
        again.downloadsNow("fresh too")
        assertThat(again.state(later)).isEqualTo(CloudUploadState.EXISTING.name)
        assertThat(again.queued()).isEqualTo(2)
    }

    @Test fun `without a restore a song's file can be of any age`() = runTest {
        val app = backingUpTo("me")

        val old = app.db.download("old file", at = 1)
        app.downloadsNow("fresh")

        assertThat(app.state(old)).isEqualTo(CloudUploadState.QUEUED.name)
    }

    /** What 0.9.128 leaves on a phone that backs up to account number [account]: nothing says which account that is. */
    private fun leftBy0_9_128(account: Long) {
        signIns.map[CloudTokenManager.keyFor(CloudProvider.GOOGLE_DRIVE, account)] = ServiceToken("token", "me@example.com", Long.MAX_VALUE / 2)
        prefs.edit().putLong("backup_account", account).putLong("save_account", account)
            .putBoolean("drive_full:9", true).putString("folder:$account:Stash", "stash-folder").commit()
    }

    @Test fun `without a restore nothing changes, also right after the update`() = runTest {
        val db = library()
        val me = db.account("me")
        leftBy0_9_128(me)
        val byHand = db.download("by hand").also { db.upload(it, me, CloudUploadState.QUEUED, CloudUploadOrigin.MANUAL) }
        val halfSent = db.download("half sent").also { db.upload(it, me, CloudUploadState.QUEUED, session = "https://session/1") }
        val existing = db.download("existing").also { db.upload(it, me, CloudUploadState.EXISTING) }
        val deleted = db.download("deleted").also { db.upload(it, me, CloudUploadState.EXISTING) }
        db.trackDao().resetMissingFile(deleted, "/m/deleted.opus", now = 5)
        // Downloaded while the old version was closing: new, and not queued yet.
        val late = db.download("late")

        // The update, and the next two starts.
        repeat(3) { n ->
            val app = start(db)
            app.downloadsNow("fresh$n")

            assertThat(app.signedIn(me)).isTrue()
            assertThat(app.settings.backupAccountId.value).isEqualTo(me)
            assertThat(app.settings.saveAccountId.value).isEqualTo(me)
            assertThat(app.settings.fullAccounts.value).containsExactly(9L)
            assertThat(app.settings.get(me, "Stash")).isEqualTo("stash-folder")
            assertThat(app.settings.restoredAt.value).isNull()
            for (track in listOf(byHand, halfSent, late)) assertThat(app.state(track)).isEqualTo(CloudUploadState.QUEUED.name)
            for (track in listOf(existing, deleted)) assertThat(app.state(track)).isEqualTo(CloudUploadState.EXISTING.name)
            assertThat(app.uploads.status(me).first().existing).isEqualTo(2)
            assertThat(app.dao.getUpload(halfSent)!!.sessionUri).isEqualTo("https://session/1")
            assertThat(app.dao.getUpload(halfSent)!!.bytesSent).isEqualTo(5)
            assertThat(app.queued()).isEqualTo(4 + n)
            // The queue goes on at once, and again for the new download.
            withContext(Dispatchers.Default) { withTimeout(CloudUploadsTest.WATCHER_LIMIT_MS) { while (app.runner.kicks < 2) delay(20) } }
        }
        // And now it is written down which account that is, with the sign-in too.
        assertThat(running!!.settings.kept().backup).isEqualTo(KeptAccount(me, "me"))
        assertThat(signIns.owners).containsExactly(CloudTokenManager.keyFor(CloudProvider.GOOGLE_DRIVE, me), "me")
        assertThat(running!!.uploads.backUpExisting(me)).isEqualTo(2)
    }

    @Test fun `the start of the app waits for none of this`() = runTest {
        val db = library()
        val me = db.account("me")
        leftBy0_9_128(me)
        val asked = Collections.synchronizedList(mutableListOf<Thread>())
        val gate = CountDownLatch(1)
        val library = LibraryAtStart(
            swaps = { 0L },
            firstCount = {
                asked += Thread.currentThread()
                gate.await(30, TimeUnit.SECONDS)
                it
            },
        )

        // Made and started while what it needs can't be read yet, as on a slow phone.
        val app = start(db, library = library)
        gate.countDown()
        app.restore.settle()

        assertThat(app.settings.backupAccountId.value).isEqualTo(me)
        assertThat(asked).hasSize(1)
        assertThat(asked).doesNotContain(Thread.currentThread())
    }

    @Test fun `a restore made before the update is taken as it is, the next one is not`() = runTest {
        context.getSharedPreferences("library_swaps", Context.MODE_PRIVATE).edit().putLong("count", 1).commit()
        val db = library()
        val me = db.account("me")
        leftBy0_9_128(me)
        val queued = db.download("queued").also { db.upload(it, me, CloudUploadState.QUEUED) }

        val updated = start(db)
        updated.restore.settle()

        assertThat(updated.signedIn(me)).isTrue()
        assertThat(updated.settings.backupAccountId.value).isEqualTo(me)
        assertThat(updated.state(queued)).isEqualTo(CloudUploadState.QUEUED.name)

        val backup = library()
        assertThat(backup.account("someone else")).isEqualTo(me)
        swapLibraryOf(updated)
        val app = start(backup)
        app.restore.settle()

        assertThat(app.settings.backupAccountId.value).isNull()
    }

    @Test fun `what an older version chose goes on after the phone's own older backup too`() = runTest {
        val db = library()
        val me = db.account("me")
        leftBy0_9_128(me)
        val updated = start(db)
        updated.restore.settle()
        withContext(Dispatchers.Default) { withTimeout(CloudUploadsTest.WATCHER_LIMIT_MS) { while (signIns.owners.isEmpty()) delay(20) } }
        val backup = library()
        assertThat(backup.account("me")).isEqualTo(me)
        val old = backup.download("old")

        swapLibraryOf(updated)
        val app = start(backup)
        val fresh = app.downloadsNow("fresh")

        assertThat(app.signedIn(me)).isTrue()
        assertThat(app.settings.saveAccountId.value).isEqualTo(me)
        assertThat(app.uploads.status(me).first().backupOn).isTrue()
        assertThat(app.state(old)).isEqualTo(CloudUploadState.EXISTING.name)
        assertThat(app.state(fresh)).isEqualTo(CloudUploadState.QUEUED.name)
    }

    @Test fun `a choice nobody can place after a restore is off`() = runTest {
        // The first start after the update never got as far as writing down which account it was: its database failed.
        val db = library()
        leftBy0_9_128(db.account("me"))
        val updated = App(db, HiccupDao(db.cloudDao(), lookingUp = 1))
        assertThat(runCatching { updated.restore.settle() }.isFailure).isTrue()
        val backup = library()
        val me = backup.account("me")

        swapLibraryOf(updated)
        val app = start(backup)
        app.restore.settle()

        assertThat(app.signedIn(me)).isFalse()
        assertThat(app.settings.backupAccountId.value).isNull()
        assertThat(app.settings.saveAccountId.value).isNull()
    }

    @Test fun `a second backup restored before the first was settled`() = runTest {
        val before = backingUpTo("me")
        val first = library()
        val theirs = first.account("someone else")
        assertThat(theirs).isEqualTo(before.settings.backupAccountId.value)
        first.download("theirs").also { first.upload(it, theirs, CloudUploadState.QUEUED) }
        val second = library()
        second.account("someone else")
        val me = second.account("me")
        val queued = second.download("queued").also { second.upload(it, me, CloudUploadState.QUEUED) }

        swapLibraryOf(before)
        // The app with the first one ends before it has looked at anything.
        val between = App(first)
        assertThat(between.settings.backupAccountId.value).isNull()
        swapLibraryOf(between)
        val app = start(second)
        val fresh = app.downloadsNow("fresh")

        assertThat(app.settings.backupAccountId.value).isEqualTo(me)
        assertThat(app.state(queued)).isEqualTo(CloudUploadState.EXISTING.name)
        assertThat(app.state(fresh)).isEqualTo(CloudUploadState.QUEUED.name)
        assertThat(app.dao.getUpload(fresh)!!.accountId).isEqualTo(me)
        assertThat(app.queued()).isEqualTo(1)
    }

    @Test fun `the app that is still running after the swap sends no other song, and nothing it writes counts`() = runTest {
        val before = backingUpTo("me")
        val me = before.settings.backupAccountId.value!!
        before.uploads.resume(me)
        before.uploads.save(listOf(before.db.download("one"), before.db.download("two")))
        val sending = CompletableDeferred<Unit>()
        val sent = CompletableDeferred<Unit>()
        val songs = mutableListOf<Long>()
        val run = CloudUploadRun(
            before.dao, before.settings,
            upload = { row, _ ->
                songs += row.trackId
                sending.complete(Unit)
                sent.await()
                UploadResult.Saved("file", reused = false)
            },
        )
        val backup = library()
        assertThat(backup.account("someone else")).isEqualTo(me)
        val theirs = List(2) { backup.download("theirs$it") }

        // The backup comes in while the first song is on its way.
        val pass = async(Dispatchers.Default) { runCatching { run.run() } }
        sending.await()
        swapLibraryOf(before)
        sent.complete(Unit)
        val end = pass.await()
        // Its Drive is said to be full, a folder is remembered, and a tap on the switch comes through late.
        before.settings.setDriveFull(me, true)
        before.settings.put(me, "Stash", "old-folder")
        before.settings.setBackupAccount(CloudAccountEntity(id = me, provider = "gdrive", remoteId = "me", displayName = "me", connectedAt = 0))

        assertThat(end.exceptionOrNull()).isInstanceOf(CancellationException::class.java)
        assertThat(songs).hasSize(1)

        val app = start(backup)
        app.downloadsNow("fresh", backupOn = false)
        assertThat(app.settings.backupAccountId.value).isNull()
        assertThat(app.settings.fullAccounts.value).isEmpty()
        assertThat(app.settings.get(me, "Stash")).isNull()
        for (track in theirs) assertThat(app.state(track)).isNull()
        assertThat(app.runner.kicks).isEqualTo(0)
    }

    /** A database that fails this often as an account is looked up, and as the queue of the backup's day is taken back. */
    private class HiccupDao(private val dao: CloudDao, var lookingUp: Int = 0, var takingBack: Int = 0) : CloudDao by dao {
        override suspend fun getAccount(id: Long): CloudAccountEntity? {
            if (lookingUp-- > 0) error("database hiccup")
            return dao.getAccount(id)
        }

        override suspend fun unqueueAllUploads(now: Long): Int {
            if (takingBack-- > 0) error("database hiccup")
            return dao.unqueueAllUploads(now)
        }
    }

    @Test fun `nothing is queued or sent until the restore is settled`() = runTest {
        val before = backingUpTo("me")
        val backup = library()
        val me = backup.account("me")
        val old = backup.download("old")
        val queued = backup.download("queued").also { backup.upload(it, me, CloudUploadState.QUEUED) }
        swapLibraryOf(before)
        val library = LibraryAtStart(context)
        val settings = PrefsCloudUploadSettings(context, library)
        val dao = HiccupDao(backup.cloudDao(), takingBack = 1)
        val runner = CloudUploadsTest.FakeRunner()
        val uploads = CloudUploads(
            dao, settings, runner, CloudConfig("", "", "com.stash.app", googleDriveEnabled = true), UploadsAfterRestore(dao, settings, library), files,
            noSignIns(),
        )

        // Not settled: the choices read as nothing chosen, and a save says it failed rather than queueing beside the old queue.
        assertThat(settings.backupAccountId.value).isNull()
        assertThat(runCatching { uploads.save(listOf(old)) }.isFailure).isTrue()
        assertThat(runner.kicks).isEqualTo(0)

        uploads.save(listOf(old))

        assertThat(settings.backupAccountId.value).isEqualTo(me)
        assertThat(dao.getUpload(old)!!.state).isEqualTo(CloudUploadState.QUEUED.name)
        assertThat(dao.getUpload(queued)!!.state).isEqualTo(CloudUploadState.EXISTING.name)
    }

    @Test fun `a restore that wasn't counted shows by the account`() = runTest {
        val before = backingUpTo("me")
        val backup = library()
        assertThat(backup.account("someone else")).isEqualTo(before.settings.backupAccountId.value)
        val queued = backup.download("queued").also { backup.upload(it, 1, CloudUploadState.QUEUED) }

        val app = start(backup)
        app.restore.settle()

        assertThat(app.settings.backupAccountId.value).isNull()
        assertThat(app.state(queued)).isEqualTo(CloudUploadState.EXISTING.name)
    }

    @Test fun `a song the restored library already has in a Drive is counted as backed up there`() = runTest {
        val before = backingUpTo("me")
        val backup = library()
        val me = backup.account("me")
        val linked = backup.download("linked").also { track ->
            val folder = backup.cloudDao().driveFolderRow(me, GoogleDriveProvider.UPLOADS_ITEM_ID, 1)
            backup.cloudDao().insertItem(
                CloudItemEntity(
                    trackId = track, accountId = me, folderId = folder.id, itemId = "file", name = "f.opus", relativePath = "",
                    parentItemId = null, cTag = "1", eTag = null, size = 1, mimeType = null, seenGeneration = 1, scannedAt = 1,
                ),
            )
        }

        swapLibraryOf(before)
        val app = start(backup)
        app.restore.settle()

        assertThat(app.state(linked)).isEqualTo(CloudUploadState.DONE.name)
        assertThat(app.uploads.status(me).first().saved).isEqualTo(1)
    }

    @Test fun `the count and the first count are read from the phone`() {
        val swaps = context.getSharedPreferences("library_swaps", Context.MODE_PRIVATE)
        swaps.edit().putLong("count", 2).commit()
        val first = LibraryAtStart(context)
        assertThat(listOf(first.count, first.first)).containsExactly(2L, 2L)
        assertThat(first.sameSinceUpdate()).isTrue()
        val notAskedYet = LibraryAtStart(context)

        swaps.edit().putLong("count", 3).commit()

        // The running app keeps the library it started with, and knows it is no longer there.
        for (running in listOf(first, notAskedYet)) {
            assertThat(running.count).isEqualTo(2)
            assertThat(running.sameSinceUpdate()).isFalse()
        }
        val next = LibraryAtStart(context)
        assertThat(listOf(next.count, next.first)).containsExactly(3L, 2L).inOrder()
        assertThat(next.sameSinceUpdate()).isFalse()
        runBlocking { assertThat(PrefsCloudUploadSettings(context, next).kept().library).isEqualTo(2) }
    }
}
