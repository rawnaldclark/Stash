package com.stash.feature.library.madeforyou

import android.content.Context
import android.content.ContextWrapper
import android.net.Uri
import androidx.lifecycle.SavedStateHandle
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import com.stash.core.data.db.BackupImportScope
import com.stash.core.data.db.DatabaseBackupManager
import com.stash.core.data.db.StashDatabase
import com.stash.core.data.db.entity.PlaylistEntity
import com.stash.core.data.db.entity.PlaylistTrackCrossRef
import com.stash.core.data.db.entity.TrackEntity
import com.stash.core.data.madeforyou.Answer
import com.stash.core.data.madeforyou.ListeningSummary
import com.stash.core.data.madeforyou.MadeForYou
import com.stash.core.data.madeforyou.MadeForYouClient
import com.stash.core.data.madeforyou.SavedPick
import com.stash.core.data.madeforyou.SavedPlaylist
import com.stash.core.data.madeforyou.SavedPlaylists
import com.stash.core.data.madeforyou.Version
import com.stash.core.data.prefs.StashBotPreference
import com.stash.core.data.repository.MusicRepositoryImpl
import com.stash.core.data.supporter.OpusPass
import com.stash.core.data.supporter.SupporterRepository
import com.stash.core.data.sync.DownloadJobRegistry
import com.stash.core.model.MusicSource
import io.mockk.coEvery
import io.mockk.mockk
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * A playlist made for the listener, and a backup that replaces the library: its page, what is kept of it and the library as the
 * app puts them together, over a real database and a real restore. The backup's playlist has the number of the old one, and the
 * account carries whatever is in it to the listener's other devices.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [33])
class MadeForYouAfterRestoreTest {

    @get:Rule val tmp = TemporaryFolder()

    private val phone: Context = ApplicationProvider.getApplicationContext()
    private val libraryFile: File = phone.getDatabasePath(StashDatabase.DATABASE_NAME)
    private val libraries = mutableListOf<StashDatabase>()

    /** The app started once more: a process has an application of its own, over the same files. */
    private class AppStart(phone: Context) : ContextWrapper(phone) {
        override fun getApplicationContext(): Context = this
    }

    @Before fun setUp() {
        Dispatchers.setMain(Dispatchers.Unconfined)
        libraryFile.parentFile?.mkdirs()
    }

    @After fun tearDown() {
        libraries.forEach { it.close() }
        listOf("", "-journal", "-wal", "-shm", ".rollback").forEach { File(libraryFile.path + it).delete() }
        Dispatchers.resetMain()
    }

    private fun library(file: File = libraryFile): StashDatabase =
        Room.databaseBuilder(phone, StashDatabase::class.java, file.path)
            .setJournalMode(RoomDatabase.JournalMode.TRUNCATE)
            .build()
            .also { libraries += it }

    /** Fills an empty library with [song] 1 to 6, and playlist 1, [name], made for the listener of those in [made]. */
    private suspend fun StashDatabase.fill(song: String, name: String, made: IntRange) = also {
        for (n in 1..6) {
            val title = "$song $n"
            trackDao().insert(TrackEntity(title = title, artist = "Artist", canonicalTitle = title.lowercase(), canonicalArtist = "artist", isStreamable = true))
        }
        val id = playlistDao().insert(PlaylistEntity(name = name, source = MusicSource.BOTH, sourceId = MadeForYou.SOURCE_PREFIX + name))
        made.forEachIndexed { at, n -> playlistDao().insertCrossRef(PlaylistTrackCrossRef(playlistId = id, trackId = n.toLong(), position = at)) }
        assertThat(id).isEqualTo(1L)
    }

    /** In [app], a backup replaces the library [live] with one that [fill] fills. */
    private suspend fun restore(app: Context, live: StashDatabase, fill: suspend (StashDatabase) -> Unit) {
        val file = File(tmp.root, "other.db")
        val other = library(file).also { fill(it) }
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

    /** The page of playlist 1 as Home opens it in [app], for someone who is no supporter and with no network. */
    private fun page(app: Context, library: StashDatabase): MadeForYouViewModel {
        val music = MusicRepositoryImpl(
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
        val client = mockk<MadeForYouClient> { coEvery { allowance() } returns Answer.Unreachable }
        return MadeForYouViewModel(
            made = MadeForYou(client, library.trackDao(), library.playlistDao(), mockk(relaxed = true), music),
            summary = ListeningSummary(library.listeningSummaryDao()),
            supporter = mockk<SupporterRepository> { coEvery { opusPass(any(), any()) } returns OpusPass.None },
            artistImages = library.artistImageDao(),
            music = music,
            savedPlaylists = SavedPlaylists(app, library.playlistDao()),
            player = mockk(relaxed = true),
            bot = StashBotPreference.Fixed(on = true),
            savedState = SavedStateHandle(mapOf("playlistId" to 1L)),
            context = app,
        )
    }

    private suspend fun MadeForYouViewModel.shown(): Version =
        withTimeout(60_000L) { state.first { it.stage == Stage.Result && it.version != null }.version!! }

    /** Takes [title] out on the page, and waits until that is saved. */
    private suspend fun MadeForYouViewModel.dropAndSave(title: String) {
        drop(shown().picks.single { it.title == title })
        withTimeout(60_000L) { state.first { it.saved && !it.saving } }
    }

    private suspend fun StashDatabase.madeOf(): List<String> = playlistDao().getPlaylistWithTracks(1L)!!.tracks.map { it.title }

    @Test fun `the restored playlist's page shows its own songs, and a change there keeps them`() = runBlocking<Unit> {
        val first = AppStart(phone)
        val live = library().fill("Rain", name = "Rainy Sunday", made = 4..6)
        // As it was kept when it was made: with the note, and by row
        val made = SavedPlaylist(1L, "Rainy Sunday", note = "Slow ones", picks = (4..6).map { SavedPick("Rain $it", "Artist", trackId = it.toLong()) })
        SavedPlaylists(first, live.playlistDao()).put(made)
        val before = page(first, live)
        assertThat(before.shown().note).isEqualTo("Slow ones")
        before.dropAndSave("Rain 4")
        assertThat(live.madeOf()).containsExactly("Rain 5", "Rain 6").inOrder()

        restore(first, live) { it.fill("Wedding", name = "Wedding", made = 1..3) }
        SavedPlaylists(first, live.playlistDao()).put(made) // a save on its way in the app that restored, which runs on until it starts again

        val restored = library()
        val page = page(AppStart(phone), restored)
        val wedding = page.shown()
        assertThat(wedding.name).isEqualTo("Wedding")
        assertThat(wedding.note).isEmpty()
        assertThat(wedding.picks.map { it.title }).containsExactly("Wedding 1", "Wedding 2", "Wedding 3").inOrder()

        page.dropAndSave("Wedding 1")
        assertThat(restored.madeOf()).containsExactly("Wedding 2", "Wedding 3").inOrder()
        assertThat(restored.playlistDao().getById(1L)!!.name).isEqualTo("Wedding")

        // What the page kept of it opens at the next start
        val again = page(AppStart(phone), restored).shown()
        assertThat(again.name).isEqualTo("Wedding")
        assertThat(again.picks.map { it.title }).containsExactly("Wedding 2", "Wedding 3").inOrder()
    }
}
