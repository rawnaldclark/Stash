package com.stash.core.media.actions

import com.stash.core.media.preview.PreviewPlayer
import com.stash.core.media.preview.PreviewState
import com.stash.core.model.Track
import com.stash.core.model.TrackItem
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Songs with no video id (a Tidal or Qobuz album page's) must never be found, queued or keyed by the empty id: every such
 * song would be the one row stored under an empty `youtube_id`.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class TrackActionsDelegateNoVideoIdTest {

    private val musicRepository: com.stash.core.data.repository.MusicRepository = mockk(relaxed = true)
    private val blocklistGuard: com.stash.core.data.blocklist.BlocklistGuard = mockk(relaxed = true)
    private val trackDao: com.stash.core.data.db.dao.TrackDao = mockk(relaxed = true)
    private val playerRepository: com.stash.core.media.PlayerRepository = mockk(relaxed = true)
    private val previewPlayer: PreviewPlayer = mockk(relaxed = true) {
        every { previewState } returns MutableStateFlow(PreviewState.Idle)
        every { playerErrors } returns MutableSharedFlow()
    }

    private fun delegate() = TrackActionsDelegate(
        previewPlayer = previewPlayer,
        searchPreviewMediaSource = mockk(relaxed = true),
        previewUrlExtractor = mockk(relaxed = true),
        previewUrlCache = mockk(relaxed = true),
        trackDao = trackDao,
        searchDownloadCoordinator = mockk(relaxed = true),
        playerRepository = playerRepository,
        streamingPreference = mockk(relaxed = true),
        musicRepository = musicRepository,
        blocklistGuard = blocklistGuard,
    )

    private fun song(n: Int) = TrackItem(
        videoId = "", title = "Song $n", artist = "Artist", durationSeconds = 200.0, thumbnailUrl = null,
        album = "The Album", explicit = false, isrc = "USAAA2400$n",
    )

    @Test
    fun `two songs with no video id are added to a playlist as two rows, never by the empty id`() = runTest {
        val d = delegate().apply { bindToScope(backgroundScope) }
        coEvery { blocklistGuard.isBlocked(any(), any(), any(), any()) } returns false
        coEvery { musicRepository.ensureTrackPersisted(match { it.title == "Song 1" }) } returns 11L
        coEvery { musicRepository.ensureTrackPersisted(match { it.title == "Song 2" }) } returns 12L

        d.addToPlaylist(song(1), 7L); runCurrent()
        d.addToPlaylist(song(2), 7L); runCurrent()

        coVerify(exactly = 1) { musicRepository.addTrackToPlaylist(11L, 7L) }
        coVerify(exactly = 1) { musicRepository.addTrackToPlaylist(12L, 7L) }
        coVerify(exactly = 0) { trackDao.findByYoutubeId(any()) }
        coVerify(exactly = 0) { trackDao.insert(any()) }
    }

    @Test
    fun `the persisted song keeps its ISRC and twin and has no youtube id`() = runTest {
        val d = delegate().apply { bindToScope(backgroundScope) }
        coEvery { blocklistGuard.isBlocked(any(), any(), any(), any()) } returns false
        val saved = slot<Track>()
        coEvery { musicRepository.ensureTrackPersisted(capture(saved)) } returns 11L

        d.addToPlaylist(song(1), 7L); runCurrent()

        assertNull(saved.captured.youtubeId)
        assertEquals("USAAA24001", saved.captured.isrc)
        assertEquals(false, saved.captured.explicit)
    }

    @Test
    fun `a blocked song with no video id is refused`() = runTest {
        val d = delegate().apply { bindToScope(backgroundScope) }
        coEvery { blocklistGuard.isBlocked(any(), any(), any(), any()) } returns true

        d.addToPlaylist(song(1), 7L); runCurrent()

        coVerify(exactly = 0) { musicRepository.ensureTrackPersisted(any()) }
        coVerify(exactly = 0) { musicRepository.addTrackToPlaylist(any(), any()) }
    }

    @Test
    fun `play next and add to queue queue the song's own persisted row`() = runTest {
        val d = delegate().apply { bindToScope(backgroundScope) }
        coEvery { musicRepository.ensureTrackPersisted(match { it.title == "Song 1" }) } returns 11L
        coEvery { musicRepository.ensureTrackPersisted(match { it.title == "Song 2" }) } returns 12L
        val next = slot<Track>()
        val tail = slot<Track>()
        coEvery { playerRepository.addNext(capture(next)) } returns true
        coEvery { playerRepository.addToQueue(capture(tail)) } returns true

        d.playNext(song(1)); runCurrent()
        d.addToQueue(song(2)); runCurrent()

        assertEquals(11L, next.captured.id)
        assertNull(next.captured.youtubeId)
        assertEquals(12L, tail.captured.id)
        assertEquals("USAAA24002", tail.captured.isrc)
    }

    @Test
    fun `a song with a video id is queued as before, by its synthetic id`() = runTest {
        val d = delegate().apply { bindToScope(backgroundScope) }
        val next = slot<Track>()
        coEvery { playerRepository.addNext(capture(next)) } returns true

        d.playNext(song(1).copy(videoId = "abc")); runCurrent()

        assertEquals("abc".hashCode().toLong(), next.captured.id)
        assertEquals("abc", next.captured.youtubeId)
        coVerify(exactly = 0) { musicRepository.ensureTrackPersisted(any()) }
    }

    @Test
    fun `download of a song with no video id is declined, not keyed by the empty id`() = runTest {
        val d = delegate().apply { bindToScope(backgroundScope) }
        d.downloadTrack(song(1)); runCurrent()
        assertEquals(emptySet<String>(), d.downloadingIds.value)
    }
}
