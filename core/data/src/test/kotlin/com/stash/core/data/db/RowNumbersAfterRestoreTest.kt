package com.stash.core.data.db

import android.content.Context
import android.net.Uri
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import com.stash.core.data.db.dao.PlaylistDao
import com.stash.core.data.db.entity.PlaylistEntity
import com.stash.core.data.db.entity.PlaylistTrackCrossRef
import com.stash.core.data.db.entity.TrackEntity
import com.stash.core.data.madeforyou.SavedPick
import com.stash.core.data.madeforyou.SavedPlaylist
import com.stash.core.data.madeforyou.SavedPlaylists
import com.stash.core.data.repository.MusicRepositoryImpl
import com.stash.core.data.sync.DownloadJobRegistry
import com.stash.core.data.sync.workers.ArtBackfillSchedule
import com.stash.core.data.sync.workers.artBackfillScheduleDataStore
import com.stash.core.data.weblibrary.WebLibraryPickerPrefs
import com.stash.core.data.weblibrary.WebLibraryPickerPrefs.Remembered
import com.stash.core.model.MusicSource
import io.mockk.every
import io.mockk.mockk
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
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
 * What the app keeps by row number outside the library's database, when a backup replaces that library: the real stores, over a
 * real restore. The backup has another playlist and another song under the same numbers. The app that restores runs on until it
 * starts again, and still writes what it was doing.
 */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [33])
class RowNumbersAfterRestoreTest {

    @get:Rule val tmp = TemporaryFolder()

    private val phone: Context = ApplicationProvider.getApplicationContext()
    private val libraryFile: File = phone.getDatabasePath(StashDatabase.DATABASE_NAME)
    private val libraries = mutableListOf<StashDatabase>()

    private val rainy = SavedPlaylist(1L, "Rainy Sunday", note = "Slow ones", picks = listOf(SavedPick("Teardrop", "Massive Attack", trackId = 1L)))

    @Before fun setUp() {
        libraryFile.parentFile?.mkdirs()
    }

    @After fun tearDown() {
        libraries.forEach { it.close() }
        listOf("", "-journal", "-wal", "-shm", ".rollback").forEach { File(libraryFile.path + it).delete() }
    }

    private fun library(file: File = libraryFile): StashDatabase =
        Room.databaseBuilder(phone, StashDatabase::class.java, file.path)
            .setJournalMode(RoomDatabase.JournalMode.TRUNCATE)
            .build()
            .also { libraries += it }

    /** Playlist 1 and song 1 of an empty library. */
    private suspend fun StashDatabase.playlistOne(name: String, song: String) = also {
        val songId = trackDao().insert(TrackEntity(title = song, artist = "Artist", canonicalTitle = song.lowercase(), canonicalArtist = "artist"))
        val id = playlistDao().insert(PlaylistEntity(name = name, source = MusicSource.BOTH, sourceId = "custom_$name", trackCount = 1))
        playlistDao().insertCrossRef(PlaylistTrackCrossRef(playlistId = id, trackId = songId, position = 0))
        assertThat(listOf(id, songId)).containsExactly(1L, 1L)
    }

    /** In [app], whose library is [live], a backup replaces the library: its playlist 1 is "Wedding", with one song. */
    private suspend fun restore(app: Context, live: StashDatabase = library()) {
        val file = File(tmp.root, "other.db").also { it.delete() }
        val other = library(file).playlistOne("Wedding", "Our wedding song")
        val version = other.openHelper.readableDatabase.version
        other.close()
        val zip = File(tmp.root, "backup.zip")
        ZipOutputStream(zip.outputStream()).use { out ->
            val manifest = """{"dbSchemaVersion":$version,"exportTimestamp":1}"""
            for ((name, bytes) in listOf("manifest.json" to manifest.toByteArray(), "stash.db" to file.readBytes())) {
                out.putNextEntry(ZipEntry(name))
                out.write(bytes)
                out.closeEntry()
            }
        }
        DatabaseBackupManager(app, live).importDatabase(Uri.fromFile(zip), BackupImportScope.LIBRARY_REPLACE).getOrThrow()
    }

    private fun repository(app: Context, library: StashDatabase) = MusicRepositoryImpl(
        context = app,
        trackDao = library.trackDao(),
        playlistDao = library.playlistDao(),
        syncHistoryDao = mockk(relaxed = true),
        downloadQueueDao = mockk(relaxed = true),
        discoveryQueueDao = mockk(relaxed = true),
        blocklistGuard = mockk(relaxed = true),
        trackMatcher = mockk(relaxed = true),
        stashMixRecipeDao = mockk(relaxed = true),
        downloadNetworkPreference = mockk(relaxed = true),
        streamingPreference = mockk(relaxed = true),
        libraryScopePreference = mockk(relaxed = true),
        localFileOps = mockk(relaxed = true),
        syncPreferencesManager = mockk(relaxed = true),
        singleTrackDownloadEnqueuer = mockk(relaxed = true),
        lastFmRecommendationSource = mockk(relaxed = true),
        sharedMixDao = library.sharedMixDao(),
        downloadJobs = DownloadJobRegistry(),
    )

    /** What Stash Bot keeps of its playlists, as [app] opens it. */
    private fun pagesOf(app: Context) = SavedPlaylists(app, mockk<PlaylistDao> { every { observeIds() } returns flowOf(listOf(1L, 2L)) })

    @Test fun `a restored playlist never opens as the one made for the listener before it`() = runBlocking<Unit> {
        val first = AppStart(phone)
        pagesOf(first).put(rainy)
        assertThat(pagesOf(AppStart(phone)).get(1L)).isEqualTo(rainy)

        restore(first)
        assertThat(pagesOf(first).get(1L)).isEqualTo(rainy) // the app that restored is still about its own
        pagesOf(first).put(rainy.copy(playlistId = 2L))

        val pages = pagesOf(AppStart(phone))
        assertThat(pages.get(1L)).isNull()
        assertThat(pages.get(2L)).isNull()
        assertThat(pages.recentSongs()).isEmpty()
        assertThat(pages.recentNotes()).isEmpty()

        // The restored library's own from here on, and the old ones are gone from the phone
        val wedding = SavedPlaylist(1L, "Wedding", note = "The first dance")
        pages.put(wedding)
        assertThat(pagesOf(AppStart(phone)).get(1L)).isEqualTo(wedding)
        assertThat(pagesOf(AppStart(phone)).get(2L)).isNull()
        assertThat(File(phone.filesDir, "made_for_you").exists()).isFalse()
    }

    @Test fun `a playlist delete that a restore cut short deletes nothing of the restored library`() = runBlocking<Unit> {
        val first = AppStart(phone)
        val live = library().playlistOne("Old", "Teardrop")
        repository(first, live).recordDeleteStarted(1L, alsoBlacklist = false)
        restore(first, live)
        repository(first, live).recordDeleteStarted(1L, alsoBlacklist = true) // a journal opened only now, by the app that restored

        val restored = library()
        val app = repository(AppStart(phone), restored)
        assertThat(app.finishInterruptedPlaylistDeletes()).isEqualTo(0)
        assertThat(restored.playlistDao().getPlaylistWithTracks(1L)!!.tracks.map { it.title }).containsExactly("Our wedding song")
        assertThat(phone.getSharedPreferences("playlist_deletes", Context.MODE_PRIVATE).all).isEmpty()

        // A delete of its own that is cut short is finished by the next start, as ever
        app.recordDeleteStarted(1L, alsoBlacklist = false)
        assertThat(repository(AppStart(phone), restored).finishInterruptedPlaylistDeletes()).isEqualTo(1)
        assertThat(restored.playlistDao().getById(1L)).isNull()
    }

    @Test fun `Send to browser starts with every playlist of the restored library ticked`() = runBlocking<Unit> {
        val first = AppStart(phone)
        WebLibraryPickerPrefs(first).save(Remembered(likes = false, unticked = setOf(1L)))
        assertThat(WebLibraryPickerPrefs(AppStart(phone)).load()).isEqualTo(Remembered(likes = false, unticked = setOf(1L)))

        restore(first)
        WebLibraryPickerPrefs(first).save(Remembered(likes = false, unticked = setOf(1L, 2L)))

        val picker = WebLibraryPickerPrefs(AppStart(phone))
        assertThat(picker.load()).isEqualTo(Remembered(likes = false)) // the choices that aren't about rows stay
        picker.save(Remembered(unticked = setOf(3L)))
        assertThat(WebLibraryPickerPrefs(AppStart(phone)).load()).isEqualTo(Remembered(unticked = setOf(3L)))
        assertThat(phone.getSharedPreferences("web_library_picker", Context.MODE_PRIVATE).all).doesNotContainKey("unticked_playlists")
    }

    @Test fun `a restored library's songs count as new for their covers`() = runBlocking<Unit> {
        val first = AppStart(phone)
        try {
            ArtBackfillSchedule(first).recordRun(startedAtMs = 1_000L, newestCandidateId = 900L)
            assertThat(ArtBackfillSchedule(AppStart(phone)).read()).isEqualTo(ArtBackfillSchedule.State(1_000L, 900L))

            restore(first)
            ArtBackfillSchedule(first).recordRun(startedAtMs = 2_000L, newestCandidateId = 901L)

            val schedule = ArtBackfillSchedule(AppStart(phone))
            assertThat(schedule.read()).isEqualTo(ArtBackfillSchedule.State(0L, 0L))
            schedule.recordRun(startedAtMs = 3_000L, newestCandidateId = 5L)
            assertThat(ArtBackfillSchedule(AppStart(phone)).read()).isEqualTo(ArtBackfillSchedule.State(3_000L, 5L))
        } finally {
            phone.artBackfillScheduleDataStore.edit { it.clear() } // one per process, so it would outlive this test
        }
    }

    @Test fun `the update loses nothing on a phone that had restored before, and the next restore lets go of it`() = runBlocking<Unit> {
        // As 0.9.128 left it, which counted its restores and named nothing by them
        restoredBeforeTheUpdate(phone, times = 1)
        SavedPlaylists(File(phone.filesDir, "made_for_you"), flowOf(listOf(1L))).put(rainy)
        phone.getSharedPreferences("web_library_picker", Context.MODE_PRIVATE).edit().putString("unticked_playlists", "1,3").commit()
        phone.getSharedPreferences("playlist_deletes", Context.MODE_PRIVATE).edit().putBoolean("1", false).commit()
        try {
            phone.artBackfillScheduleDataStore.edit {
                it.clear()
                it[longPreferencesKey("last_run_at")] = 1_000L
                it[longPreferencesKey("watermark_id")] = 900L
            }

            val updated = AppStart(phone)
            val live = library().playlistOne("Deleted when the app died", "Teardrop")
            assertThat(pagesOf(updated).get(1L)).isEqualTo(rainy)
            assertThat(WebLibraryPickerPrefs(updated).load().unticked).containsExactly(1L, 3L)
            assertThat(ArtBackfillSchedule(updated).read()).isEqualTo(ArtBackfillSchedule.State(1_000L, 900L))
            assertThat(repository(updated, live).finishInterruptedPlaylistDeletes()).isEqualTo(1)

            restore(updated, live)
            val next = AppStart(phone)
            assertThat(pagesOf(next).get(1L)).isNull()
            assertThat(WebLibraryPickerPrefs(next).load().unticked).isEmpty()
            assertThat(ArtBackfillSchedule(next).read()).isEqualTo(ArtBackfillSchedule.State(0L, 0L))
        } finally {
            phone.artBackfillScheduleDataStore.edit { it.clear() }
        }
    }
}
