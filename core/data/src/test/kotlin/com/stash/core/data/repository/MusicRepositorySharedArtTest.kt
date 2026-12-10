package com.stash.core.data.repository

import com.google.common.truth.Truth.assertThat
import com.stash.core.data.db.dao.OrphanSweep
import com.stash.core.data.db.dao.PlaylistDao
import com.stash.core.data.db.dao.SharedMixDao
import com.stash.core.data.db.dao.TrackDao
import com.stash.core.data.db.entity.TrackEntity
import com.stash.core.model.Track
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * #928: the songs of one album share one cover file kept on the phone (named by its content), so
 * deleting a song deleted the cover of every other song of its album, and they showed none
 * offline. A cover file now goes only with the last song that records it.
 *
 * [arts] stands in for the tracks table's album_art_path column.
 */
class MusicRepositorySharedArtTest {

    @get:Rule val tmp = TemporaryFolder()

    private val trackDao = mockk<TrackDao>(relaxed = true)
    private val playlistDao = mockk<PlaylistDao>(relaxed = true)
    private val sharedMixDao = mockk<SharedMixDao>(relaxed = true)
    private val arts = mutableMapOf<Long, String?>()
    private lateinit var cover: File

    @Before
    fun setUp() {
        cover = tmp.newFile("art_album.jpg").apply { writeText("cover") }
        coEvery { trackDao.countOtherTracksWithArtPath(any(), any()) } answers {
            val path = firstArg<String>()
            val trackId = secondArg<Long>()
            arts.count { (id, p) -> id != trackId && p == path }
        }
        coEvery { trackDao.getById(any()) } answers {
            val id = firstArg<Long>()
            if (id in arts) entity(id, arts[id]) else null
        }
        coEvery { trackDao.delete(any()) } answers { arts.remove(firstArg<TrackEntity>().id) }
        every { trackDao.getByPlaylist(any(), any()) } returns flowOf(emptyList())
        coEvery { sharedMixDao.forPlaylist(any()) } returns null
    }

    @Test
    fun `deleting a song keeps the cover another song of its album still shows`() = runTest {
        arts[1L] = cover.absolutePath
        arts[2L] = cover.absolutePath

        repo().deleteTrack(domain(1L))

        assertThat(cover.exists()).isTrue()
        assertThat(arts).containsExactly(2L, cover.absolutePath)
    }

    @Test
    fun `deleting the last song that shows a cover deletes it`() = runTest {
        arts[1L] = cover.absolutePath

        repo().deleteTrack(domain(1L))

        assertThat(cover.exists()).isFalse()
    }

    @Test
    fun `a cascade delete keeps the cover another song still shows`() = runTest {
        arts[1L] = cover.absolutePath
        arts[2L] = cover.absolutePath

        repo().removeTrackFromPlaylistAndMaybeDelete(1L, PLAYLIST, alsoBlacklist = false)

        assertThat(cover.exists()).isTrue()
    }

    @Test
    fun `the orphan sweep keeps the cover a song that is not an orphan still shows`() = runTest {
        arts[1L] = cover.absolutePath
        arts[2L] = cover.absolutePath
        coEvery { trackDao.deleteOrphanedDownloadedTracks() } answers {
            arts.remove(1L)
            OrphanSweep(deleted = listOf(entity(1L, cover.absolutePath)), undownloaded = emptyList())
        }

        repo().cleanOrphanedMixTracks()

        assertThat(cover.exists()).isTrue()
    }

    @Test
    fun `the orphan sweep deletes a cover no song is left on`() = runTest {
        arts[1L] = cover.absolutePath
        coEvery { trackDao.deleteOrphanedDownloadedTracks() } answers {
            arts.remove(1L)
            OrphanSweep(deleted = listOf(entity(1L, cover.absolutePath)), undownloaded = emptyList())
        }

        repo().cleanOrphanedMixTracks()

        assertThat(cover.exists()).isFalse()
    }

    private fun entity(id: Long, artPath: String?) = TrackEntity(
        id = id, title = "Song $id", artist = "Artist", durationMs = 1000L,
        canonicalTitle = "song $id", canonicalArtist = "artist",
        filePath = null, isDownloaded = false, albumArtPath = artPath,
    )

    private fun domain(id: Long) = Track(id = id, title = "Song $id", artist = "Artist", albumArtPath = arts[id])

    private fun repo() = MusicRepositoryImpl(
        context = mockk(relaxed = true),
        trackDao = trackDao,
        playlistDao = playlistDao,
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
        sharedMixDao = sharedMixDao,
        downloadJobs = com.stash.core.data.sync.DownloadJobRegistry(),
    )

    private companion object {
        const val PLAYLIST = 9L
    }
}
