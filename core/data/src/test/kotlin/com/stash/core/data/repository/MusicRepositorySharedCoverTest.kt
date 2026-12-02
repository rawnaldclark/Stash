package com.stash.core.data.repository

import com.google.common.truth.Truth.assertThat
import com.stash.core.data.db.dao.OrphanSweep
import com.stash.core.data.db.dao.PlaylistDao
import com.stash.core.data.db.dao.SharedMixDao
import com.stash.core.data.db.dao.TrackDao
import com.stash.core.data.db.entity.TrackEntity
import com.stash.core.model.MusicSource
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
 * The downloaded-art cover store (#928, `DownloadedCoverStore`) names cover
 * files by their content (SHA-1), so every track on one album records the
 * same `filesDir/downloaded_art/cover_<sha1>.jpg` in `album_art_path` — the
 * same sharing audio files already had, when imports could name a file like a
 * downloaded song did ([MusicRepositorySharedFileTest]). Deleting one song of
 * the album must not delete the cover file the album's other songs still
 * show: offline, their rows would go blank again — the exact bug #928 fixes.
 * A cover now goes only with the last row that records it, mirroring the
 * audio-file rule everywhere a track is deleted or its files are swept.
 *
 * [arts] stands in for the tracks table's album_art_path column, so the count
 * of other rows on a path follows the rows these calls clear and delete.
 */
class MusicRepositorySharedCoverTest {

    @get:Rule val tmp = TemporaryFolder()

    private val trackDao = mockk<TrackDao>(relaxed = true)
    private val playlistDao = mockk<PlaylistDao>(relaxed = true)
    private val sharedMixDao = mockk<SharedMixDao>(relaxed = true)
    private val arts = mutableMapOf<Long, String?>()
    private lateinit var cover: File

    @Before
    fun setUp() {
        cover = tmp.newFile("cover_6f1a2b3c.jpg").apply { writeText("cover-bytes") }
        coEvery { trackDao.countOtherTracksWithAlbumArtPath(any(), any()) } answers {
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

    // ── deleteTrack ─────────────────────────────────────────────────────

    @Test
    fun `deleting a song keeps a cover another song still shows`() = runTest {
        arts[1L] = cover.absolutePath
        arts[2L] = cover.absolutePath

        repo().deleteTrack(domain(1L))

        assertThat(cover.exists()).isTrue()
        assertThat(arts).containsExactly(2L, cover.absolutePath)
    }

    @Test
    fun `deleting the only song on a cover deletes the cover`() = runTest {
        arts[1L] = cover.absolutePath

        repo().deleteTrack(domain(1L))

        assertThat(cover.exists()).isFalse()
        assertThat(arts).isEmpty()
    }

    // ── removeTrackFromPlaylistAndMaybeDelete ───────────────────────────

    @Test
    fun `a cascade delete keeps a cover another song still shows`() = runTest {
        arts[1L] = cover.absolutePath
        arts[2L] = cover.absolutePath

        val summary = repo().removeTrackFromPlaylistAndMaybeDelete(1L, PLAYLIST, alsoBlacklist = false)

        assertThat(summary.deleted).isEqualTo(1)
        assertThat(cover.exists()).isTrue()
        assertThat(arts).containsExactly(2L, cover.absolutePath)
    }

    @Test
    fun `a cascade delete of the only song on a cover deletes the cover`() = runTest {
        arts[1L] = cover.absolutePath

        repo().removeTrackFromPlaylistAndMaybeDelete(1L, PLAYLIST, alsoBlacklist = false)

        assertThat(cover.exists()).isFalse()
    }

    // ── cleanOrphanedMixTracks ──────────────────────────────────────────

    @Test
    fun `the orphan sweep keeps a cover another song still shows`() = runTest {
        arts[1L] = cover.absolutePath
        arts[2L] = cover.absolutePath
        coEvery { trackDao.deleteOrphanedDownloadedTracks() } answers {
            arts.remove(1L)
            OrphanSweep(deleted = listOf(entity(1L, cover.absolutePath)), undownloaded = emptyList())
        }

        repo().cleanOrphanedMixTracks()

        assertThat(cover.exists()).isTrue()
        assertThat(arts).containsExactly(2L, cover.absolutePath)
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

    // ── Helpers ─────────────────────────────────────────────────────────

    private fun entity(id: Long, albumArtPath: String?) = TrackEntity(
        id = id, title = "Killing Me Softly With His Song", artist = "Roberta Flack", durationMs = 1000L,
        source = if (id == 1L) MusicSource.LOCAL else MusicSource.SPOTIFY,
        canonicalTitle = "killing me softly with his song", canonicalArtist = "roberta flack",
        albumArtPath = albumArtPath, isDownloaded = true,
    )

    private fun domain(id: Long) = Track(
        id = id, title = "Killing Me Softly With His Song", artist = "Roberta Flack",
        albumArtPath = arts[id],
        isDownloaded = true,
    )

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
