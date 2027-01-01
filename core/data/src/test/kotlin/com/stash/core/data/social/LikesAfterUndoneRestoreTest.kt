package com.stash.core.data.social

import android.content.Context
import android.net.Uri
import androidx.datastore.preferences.core.edit
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import com.stash.core.data.db.BackupImportScope
import com.stash.core.data.db.DatabaseBackupManager
import com.stash.core.data.db.LibraryGate
import com.stash.core.data.db.LibrarySwaps
import com.stash.core.data.db.RestoreUndoneException
import com.stash.core.data.db.StashDatabase
import com.stash.core.data.db.entity.TrackEntity
import com.stash.core.data.di.DatabaseModule
import com.stash.core.data.prefs.LikePreferences
import com.stash.core.data.social.stash.StashLikedPlaylistRepository
import io.mockk.coEvery
import io.mockk.mockk
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** A heart that is being looked up for Spotify while a restore begins, and that restore is undone: it still goes out later. */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [33])
class LikesAfterUndoneRestoreTest {
    @get:Rule val tmp = TemporaryFolder()
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @After fun tearDown() {
        scope.cancel()
        runBlocking { context.likeMirrorDataStore.edit { it.clear() } }
    }

    private fun song(title: String, uri: String?) = TrackEntity(
        title = title, artist = "A", canonicalTitle = title.lowercase(), canonicalArtist = "a", spotifyUri = uri, isStreamable = true,
    )

    private suspend fun backup(blocked: String): Uri {
        val file = File(tmp.root, "other.db")
        val other = Room.databaseBuilder(context, StashDatabase::class.java, file.path).setJournalMode(RoomDatabase.JournalMode.TRUNCATE).build()
        other.trackDao().insert(song("Baby Shark", "spotify:track:91"))
        val version = other.openHelper.readableDatabase.version
        other.close()
        val zip = File(tmp.root, "backup.zip")
        ZipOutputStream(zip.outputStream()).use { out ->
            for ((name, bytes) in listOf(
                "manifest.json" to """{"dbSchemaVersion":$version,"exportTimestamp":1}""".toByteArray(),
                "stash.db" to file.readBytes(), "datastore/$blocked" to "theirs".toByteArray(),
            )) { out.putNextEntry(ZipEntry(name)); out.write(bytes); out.closeEntry() }
        }
        return Uri.fromFile(zip)
    }

    @Test fun `a heart on its way when a restore that is undone begins still waits to be sent`() = runBlocking<Unit> {
        File(context.filesDir, "datastore/zz.preferences_pb/x").mkdirs() // the restore fails there, after the library is closed
        val gate = LibraryGate()
        val live = DatabaseModule.provideDatabase(context, gate)
        live.trackDao().insert(song("Teardrop", null))
        val outbox = LikeOutbox(context)
        outbox.put(1L, liked = true, destinations = setOf(Destination.SPOTIFY), now = 1L)
        val sent = AtomicInteger()
        val prefs = mockk<LikePreferences> {
            coEvery { mirrorLikesSpotifyNow() } returns true
            coEvery { mirrorLikesYtMusicNow() } returns false
            coEvery { mirrorLikesLastFmNow() } returns false
        }
        val dispatcher = mockk<LikeDestinationDispatcher> { coEvery { like(any(), any()) } answers { sent.incrementAndGet(); mapOf(Destination.SPOTIFY to Result.success(Unit)) } }
        // Spotify's search answers while the restore waits for the last reads: it has half a second for that at least
        val resolver = mockk<CrossPlatformLikeResolver> {
            coEvery { ensureSpotifyUri(any()) } coAnswers { while (LibrarySwaps.count(context) == 0L) delay(1); "spotify:track:1" }
        }
        val sender = LikeCoordinator(mockk<StashLikedPlaylistRepository>(relaxed = true), prefs, dispatcher, live.trackDao(), resolver, outbox, FakeLikeMirrorScheduler(), FakeLikeAccounts(), scope, minGapMs = 0L)
        val sending = scope.async { runCatching { sender.drainAll(LikeMirrorWorker.MAX_GROUPS_PER_RUN) } }
        delay(200)

        val ended = DatabaseBackupManager(context, live, gate).importDatabase(backup("zz.preferences_pb"), BackupImportScope.EVERYTHING_REPLACE).exceptionOrNull()

        sending.await()
        assertThat(ended).isInstanceOf(RestoreUndoneException::class.java)
        assertThat(LibrarySwaps.count(context)).isEqualTo(0L)
        assertThat(sent.get()).isEqualTo(0)
        assertThat(LikeOutbox(context).current().map { it.trackId }).containsExactly(1L)
    }
}
