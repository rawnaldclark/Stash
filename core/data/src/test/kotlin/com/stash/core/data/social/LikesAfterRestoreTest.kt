package com.stash.core.data.social

import android.content.Context
import android.net.Uri
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import androidx.datastore.preferences.preferencesDataStoreFile
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import com.stash.core.data.db.BackupImportScope
import com.stash.core.data.db.DatabaseBackupManager
import com.stash.core.data.db.LibrarySwaps
import com.stash.core.data.db.StashDatabase
import com.stash.core.data.db.dao.TrackDao
import com.stash.core.data.db.entity.TrackEntity
import com.stash.core.data.lastfm.LastFmApiClient
import com.stash.core.data.lastfm.LastFmSession
import com.stash.core.data.lastfm.LastFmSessionPreference
import com.stash.core.data.prefs.LikePreferences
import com.stash.core.data.social.spotify.SpotifyLibraryApiClient
import com.stash.core.data.social.stash.StashLikedPlaylistRepository
import com.stash.core.data.social.ytmusic.YtMusicLibraryApiClient
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Hearts on their way to Spotify, YouTube Music and Last.fm when a backup is restored: the real outbox, ownership record and
 * sender, over a real restore. The backup's library has other songs under the same row numbers, so nothing that waited goes out
 * for them, and a like the listener made on a service themselves is never taken away.
 */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [33])
class LikesAfterRestoreTest {

    @get:Rule val tmp = TemporaryFolder()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val libraryFile: File = context.getDatabasePath(StashDatabase.DATABASE_NAME)
    private val databases = mutableListOf<StashDatabase>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val spotify = mockk<SpotifyLibraryApiClient>(relaxed = true)
    private val ytMusic = mockk<YtMusicLibraryApiClient>(relaxed = true)
    private val lastFm = mockk<LastFmApiClient>(relaxed = true) {
        coEvery { setLoved(any(), any(), any(), any()) } returns Result.success(Unit)
    }

    private val all = setOf(Destination.SPOTIFY, Destination.YT_MUSIC, Destination.LAST_FM)

    /** The "Like on … too" switches that are on. */
    private var switches = all

    @Before fun setUp() {
        libraryFile.parentFile?.mkdirs()
    }

    @After fun tearDown() {
        scope.cancel()
        databases.forEach { it.close() }
        listOf("", "-journal", "-wal", "-shm", ".rollback").forEach { File(libraryFile.path + it).delete() }
    }

    private fun library(path: String = libraryFile.path): StashDatabase =
        Room.databaseBuilder(context, StashDatabase::class.java, path)
            .setJournalMode(RoomDatabase.JournalMode.TRUNCATE)
            .build()
            .also { databases += it }

    private fun song(title: String, n: Int) = TrackEntity(
        title = title, artist = "Artist", canonicalTitle = title.lowercase(), canonicalArtist = "artist",
        spotifyUri = "spotify:track:$n", youtubeId = "video$n", isStreamable = true,
    )

    private fun zipOf(vararg entries: Pair<String, ByteArray>): Uri {
        val zip = File(tmp.root, "backup.zip")
        ZipOutputStream(zip.outputStream()).use { out ->
            for ((name, bytes) in entries) {
                out.putNextEntry(ZipEntry(name))
                out.write(bytes)
                out.closeEntry()
            }
        }
        return Uri.fromFile(zip)
    }

    /** Another library's backup: [songs] are its rows 1, 2 and so on. */
    private suspend fun backupOf(vararg songs: TrackEntity): Uri {
        val file = File(tmp.root, "other.db")
        val other = library(file.path)
        songs.forEach { other.trackDao().insert(it) }
        val version = other.openHelper.readableDatabase.version
        other.close()
        return zipOf(
            "manifest.json" to """{"dbSchemaVersion":$version,"exportTimestamp":1}""".toByteArray(),
            "stash.db" to file.readBytes(),
        )
    }

    /** What sends the hearts, as the app puts it together, with every service signed in and none of them having the songs yet. */
    private fun sender(dao: TrackDao, outbox: LikeOutbox, ownership: LikeOwnership): LikeCoordinator {
        val stash = mockk<StashLikedPlaylistRepository>(relaxed = true)
        val prefs = mockk<LikePreferences> {
            coEvery { mirrorLikesSpotifyNow() } answers { Destination.SPOTIFY in switches }
            coEvery { mirrorLikesYtMusicNow() } answers { Destination.YT_MUSIC in switches }
            coEvery { mirrorLikesLastFmNow() } answers { Destination.LAST_FM in switches }
        }
        val lastFmSession = mockk<LastFmSessionPreference> {
            every { session } returns flowOf(LastFmSession(username = "u", sessionKey = "k"))
            every { firstArtistOnly } returns flowOf(false)
        }
        val notThere = mockk<LikedThereCheck> {
            coEvery { onSpotify(any()) } returns LikedThere.NO
            coEvery { onYouTubeMusic(any()) } returns LikedThere.NO
            coEvery { onLastFm(any(), any()) } returns LikedThere.NO
        }
        val dispatcher = LikeDestinationDispatcher(spotify, ytMusic, stash, dao, lastFm, lastFmSession, notThere, ownership)
        return LikeCoordinator(stash, prefs, dispatcher, dao, mockk(), outbox, FakeLikeMirrorScheduler(), scope, minGapMs = 0L)
    }

    private suspend fun LikeCoordinator.sendAll() = drainAll(LikeMirrorWorker.MAX_GROUPS_PER_RUN)

    private fun verifyNothingSent() {
        coVerify(exactly = 0) { spotify.saveTracks(any()) }
        coVerify(exactly = 0) { spotify.removeTracks(any()) }
        coVerify(exactly = 0) { ytMusic.likeVideo(any()) }
        coVerify(exactly = 0) { ytMusic.removeLike(any()) }
        coVerify(exactly = 0) { lastFm.setLoved(any(), any(), any(), any()) }
    }

    @Test fun `hearts that waited when a backup replaced the library go out for none of its songs`() = runBlocking<Unit> {
        val live = library()
        live.trackDao().insert(song("Teardrop", 1))
        live.trackDao().insert(song("Angel", 2))
        val now = System.currentTimeMillis()
        try {
            // Teardrop to like and Angel to un-like, while no service took them, on a phone that has mirrored likes for a while
            LikeOutbox(context).put(1L, liked = true, destinations = all, now = now)
            LikeOutbox(context).put(2L, liked = false, destinations = all, now = now)
            LikeOwnership(context).stampEpoch(1_000L)
            SpotifyLikedSongsFetch(context).fetched(complete = true, at = now)
            val backup = backupOf(
                song("Baby Shark", 91),
                song("Our wedding song", 92).copy(spotifySavedAt = now, ytMusicSavedAt = now, lastFmLovedAt = now),
            )
            DatabaseBackupManager(context, live).importDatabase(backup, BackupImportScope.LIBRARY_REPLACE).getOrThrow()

            // The app starts again
            val app = sender(library().trackDao(), LikeOutbox(context), LikeOwnership(context))
            assertThat(app.sendAll()).isEqualTo(LikeDrainReport(sent = 0, retryable = 0))
            for (service in all) assertThat(app.status(service).first()).isEqualTo(LikeMirrorStatus.UP_TO_DATE)
            assertThat(SpotifyLikedSongsFetch(context).completeAt()).isNull() // it was about the Liked Songs that are gone
            verifyNothingSent()

            // The backup says row 2 was liked there from Stash, but not whose like it is
            app.setLiked(2L, liked = false)
            app.sendAll()
            verifyNothingSent()

            // A heart from here on goes out for the song it was made on, and is Stash's to take back
            switches = setOf(Destination.SPOTIFY)
            app.setLiked(1L, liked = true)
            app.sendAll()
            coVerify(exactly = 1) { spotify.saveTracks(listOf("spotify:track:91")) }
            app.setLiked(1L, liked = false)
            app.sendAll()
            coVerify(exactly = 1) { spotify.removeTracks(listOf("spotify:track:91")) }
            coVerify(exactly = 1) { spotify.saveTracks(any()) }
            coVerify(exactly = 1) { spotify.removeTracks(any()) }
        } finally {
            context.likeMirrorDataStore.edit { it.clear() } // one per process, so it would outlive this test
        }
    }

    @Test fun `a restore that lands while a heart is being sent stops it, before the backup's song goes out`() = runBlocking<Unit> {
        val live = library()
        live.trackDao().insert(song("Teardrop", 1))
        val backup = backupOf(song("Baby Shark", 91))
        val store = PreferenceDataStoreFactory.create(scope = scope) { File(tmp.root, "like_mirror.preferences_pb") }
        val outbox = LikeOutbox(DataStoreLikeOutboxStorage(store) { LibrarySwaps.count(context) })
        val ownership = LikeOwnership(store, { LibrarySwaps.count(context) })
        outbox.put(1L, liked = true, destinations = all, now = 1L)

        lateinit var restored: StashDatabase
        val dao = mockk<TrackDao> {
            coEvery { getById(1L) } coAnswers {
                DatabaseBackupManager(context, live).importDatabase(backup, BackupImportScope.LIBRARY_REPLACE).getOrThrow()
                restored = library()
                restored.trackDao().getById(1L)
            }
        }
        val report = sender(dao, outbox, ownership).sendAll()

        assertThat(restored.trackDao().getById(1L)!!.title).isEqualTo("Baby Shark")
        verifyNothingSent()
        assertThat(report).isEqualTo(LikeDrainReport(sent = 0, retryable = 0))
    }

    @Test fun `a restore of the settings alone keeps this phone's hearts and brings none of the backup's`() = runBlocking<Unit> {
        // A backup made by 0.9.128 on another phone, with the hearts that waited there
        val theirs = File(tmp.root, "theirs.preferences_pb")
        PreferenceDataStoreFactory.create(scope = scope) { theirs }.edit {
            it[stringPreferencesKey("outbox_v1")] =
                """{"nextSeq":2,"ops":[{"seq":1,"trackId":1,"destination":"SPOTIFY","liked":false,"queuedAt":1}]}"""
            it[stringSetPreferencesKey("liked_by_service_v1")] = setOf("SPOTIFY:2")
            it[longPreferencesKey("stamp_epoch_v1")] = 1L
        }
        val backup = zipOf(
            "manifest.json" to """{"dbSchemaVersion":1,"exportTimestamp":1,"scope":"SETTINGS_ONLY"}""".toByteArray(),
            "datastore/theme_preferences.preferences_pb" to "theme".toByteArray(),
            "datastore/like_mirror.preferences_pb" to theirs.readBytes(),
        )
        fun start() = CoroutineScope(SupervisorJob() + Dispatchers.IO).let { app ->
            app to PreferenceDataStoreFactory.create(scope = app) { context.preferencesDataStoreFile("like_mirror") }
        }

        val (before, mine) = start()
        LikeOutbox(DataStoreLikeOutboxStorage(mine) { LibrarySwaps.count(context) }).put(5L, true, setOf(Destination.LAST_FM), 1L)
        LikeOwnership(mine, { LibrarySwaps.count(context) }).run {
            stampEpoch(1_000L)
            markLikedByService(Destination.SPOTIFY, 6L)
        }
        DatabaseBackupManager(context, library()).importDatabase(backup, BackupImportScope.SETTINGS_REPLACE).getOrThrow()
        before.coroutineContext[Job]!!.cancelAndJoin() // the app starts again

        val (after, kept) = start()
        val ops = LikeOutbox(DataStoreLikeOutboxStorage(kept) { LibrarySwaps.count(context) }).current()
        assertThat(ops.map { it.trackId to it.destination }).containsExactly(5L to Destination.LAST_FM)
        val ownership = LikeOwnership(kept, { LibrarySwaps.count(context) })
        assertThat(ownership.epoch()).isEqualTo(1_000L)
        assertThat(ownership.isLikedByService(Destination.SPOTIFY, 6L)).isTrue()
        assertThat(ownership.isLikedByService(Destination.SPOTIFY, 2L)).isFalse()
        after.coroutineContext[Job]!!.cancelAndJoin()
    }
}
