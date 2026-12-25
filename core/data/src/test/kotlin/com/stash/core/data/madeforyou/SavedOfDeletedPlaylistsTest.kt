package com.stash.core.data.madeforyou

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import com.stash.core.data.db.StashDatabase
import com.stash.core.data.db.entity.PlaylistEntity
import com.stash.core.data.mapper.toDomain
import com.stash.core.data.repository.MusicRepositoryImpl
import com.stash.core.data.social.stash.StashLikedPlaylistRepository
import com.stash.core.data.sync.DownloadJobRegistry
import com.stash.core.data.weblink.handoff.HandoffSongMatcher
import com.stash.core.data.weblink.mirror.RoomMirrorLibrary
import com.stash.core.model.MusicSource
import io.mockk.mockk
import java.io.File
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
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
 * What is kept of a playlist Stash Bot made goes with the playlist, whichever way it is deleted, over a real library: its songs and
 * its note are sent with the next request, and nobody expects that of a playlist they deleted.
 */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [33])
class SavedOfDeletedPlaylistsTest {

    @get:Rule val tmp = TemporaryFolder()

    private val phone: Context = ApplicationProvider.getApplicationContext()
    private lateinit var library: StashDatabase
    private lateinit var music: MusicRepositoryImpl
    private lateinit var kept: SavedPlaylists
    private val dir by lazy { File(tmp.root, "made") }

    @Before fun setUp() {
        library = Room.inMemoryDatabaseBuilder(phone, StashDatabase::class.java).allowMainThreadQueries().build()
        music = MusicRepositoryImpl(
            context = phone,
            trackDao = library.trackDao(), playlistDao = library.playlistDao(),
            syncHistoryDao = mockk(relaxed = true), downloadQueueDao = mockk(relaxed = true), discoveryQueueDao = mockk(relaxed = true),
            blocklistGuard = mockk(relaxed = true), trackMatcher = mockk(relaxed = true), stashMixRecipeDao = mockk(relaxed = true),
            downloadNetworkPreference = mockk(relaxed = true), streamingPreference = mockk(relaxed = true), libraryScopePreference = mockk(relaxed = true),
            localFileOps = mockk(relaxed = true), syncPreferencesManager = mockk(relaxed = true), singleTrackDownloadEnqueuer = mockk(relaxed = true),
            lastFmRecommendationSource = mockk(relaxed = true), sharedMixDao = library.sharedMixDao(), downloadJobs = DownloadJobRegistry(),
        )
        kept = SavedPlaylists(dir, library.playlistDao().observeIds())
    }

    @After fun tearDown() = library.close()

    /** A playlist made and kept as the app does it; its number. */
    private suspend fun make(name: String): Long {
        val id = library.playlistDao().insert(PlaylistEntity(name = name, source = MusicSource.BOTH, sourceId = MadeForYou.SOURCE_PREFIX + name))
        kept.put(SavedPlaylist(id, name, note = "On $name", picks = listOf(SavedPick("Song of $name", "Artist"))))
        return id
    }

    private fun files(): List<String> = dir.list().orEmpty().sorted()

    @Test fun `a request is sent nothing of a playlist deleted before, whichever way it went`() = runBlocking<Unit> {
        val stays = make("Stays")
        val removed = make("Removed")
        val deleted = make("Deleted")
        val elsewhere = make("Elsewhere")
        val hidden = make("Hidden")
        assertThat(kept.recentNotes()).hasSize(5)

        music.removePlaylist(library.playlistDao().getById(removed)!!.toDomain()) // Home, its own page, and Library's Remove
        music.deletePlaylistWithCascade(deleted, alsoBlacklist = false) // Library's Delete
        RoomMirrorLibrary(library, HandoffSongMatcher(library.trackDao(), music, library), StashLikedPlaylistRepository(library.playlistDao(), library.trackDao(), music))
            .deletePlaylist(elsewhere) // on another device
        library.playlistDao().setActiveById(hidden, false) // hidden is not deleted

        assertThat(kept.recentNotes()).containsExactly("Stays: On Stays", "Hidden: On Hidden")
        assertThat(kept.recentSongs().map { it.title }).containsExactly("Song of Stays", "Song of Hidden")
        assertThat(files()).containsExactly("$stays.json", "$hidden.json")
        // Everything it kept is gone, so there is nothing to read of it either.
        assertThat(kept.get(removed)).isNull()
        assertThat(kept.get(stays)?.note).isEqualTo("On Stays")
    }

    @Test fun `while the app runs a file goes as its playlist does, and one left from before goes at the start`() = runBlocking<Unit> {
        val before = make("Before")
        val now = make("Now")
        File(dir, "$before.tmp").writeText("a save cut short")
        library.playlistDao().deleteById(before)
        assertThat(files()).hasSize(3)

        val app = launch { kept.followLibrary() }
        until { files() == listOf("$now.json") }
        val later = make("Later")
        library.playlistDao().deleteById(now)
        until { files() == listOf("$later.json") }
        app.cancel()
    }

    @Test fun `when the library can't be read nothing is sent and nothing is deleted`() = runBlocking<Unit> {
        val id = make("Low Lamps")
        val closed = SavedPlaylists(dir, flow { error("closed") })
        assertThat(closed.forgetDeleted()).isNull()
        assertThat(closed.recentNotes()).isEmpty()
        assertThat(closed.recentSongs()).isEmpty()
        assertThat(files()).containsExactly("$id.json")
        assertThat(kept.recentNotes()).containsExactly("Low Lamps: On Low Lamps")
    }

    private suspend fun until(condition: () -> Boolean) = withTimeout(60_000L) { while (!condition()) delay(20) }
}
