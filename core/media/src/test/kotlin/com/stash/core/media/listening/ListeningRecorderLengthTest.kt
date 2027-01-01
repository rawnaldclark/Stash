package com.stash.core.media.listening

import com.stash.core.data.db.dao.ListeningEventDao
import com.stash.core.data.repository.MusicRepository
import com.stash.core.media.PlayerRepository
import com.stash.core.model.PlaybackSource
import com.stash.core.model.PlayerState
import com.stash.core.model.Track
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Test

/** A song the library has no length for gets the one the player reads from its audio. */
@OptIn(ExperimentalCoroutinesApi::class)
class ListeningRecorderLengthTest {

    private val unknown = Track(id = 7L, title = "No length", artist = "X")
    private val known = Track(id = 8L, title = "Length", artist = "Y", durationMs = 180_000L)

    private val playerState = MutableStateFlow(PlayerState())
    private val player = mockk<PlayerRepository> {
        every { playerState } returns this@ListeningRecorderLengthTest.playerState
        every { currentPosition } returns emptyFlow()
        every { playbackSpeed } returns MutableStateFlow(1f)
        every { playedFrom(any()) } returns PlaybackSource.Unknown
    }
    private val music = mockk<MusicRepository>(relaxed = true) {
        coEvery { ensureTrackPersisted(any()) } coAnswers { firstArg<Track>().id }
    }

    private fun TestScope.start(historyPaused: Boolean = false) {
        ListeningRecorder(
            playerRepository = player,
            musicRepository = music,
            listeningEventDao = mockk<ListeningEventDao>(relaxed = true),
            trackSkipEventDao = mockk(relaxed = true),
            scrobbler = mockk(relaxed = true),
            listenSinks = mockk(relaxed = true),
            scope = backgroundScope,
            nowMs = { testScheduler.currentTime },
            historyPaused = MutableStateFlow(historyPaused),
        ).start()
        runCurrent()
    }

    private fun TestScope.show(track: Track, durationMs: Long, playing: Boolean = true) {
        playerState.value = PlayerState(isPlaying = playing, currentTrack = track, durationMs = durationMs)
        runCurrent()
    }

    @Test fun `a song without a length is saved with the player's, once`() = runTest {
        start()
        show(unknown, durationMs = 0L) // loading: the player doesn't know it yet
        coVerify(exactly = 0) { music.saveLengthIfMissing(any(), any()) }

        show(unknown, durationMs = 212_000L)
        show(unknown, durationMs = 212_000L, playing = false)
        show(unknown, durationMs = 212_000L)

        coVerify(exactly = 1) { music.saveLengthIfMissing(7L, 212_000L) }
    }

    @Test fun `a song with a length keeps it`() = runTest {
        start()
        show(known, durationMs = 181_500L)

        coVerify(exactly = 0) { music.saveLengthIfMissing(any(), any()) }
    }

    @Test fun `it is saved while listening history is paused too`() = runTest {
        start(historyPaused = true)
        show(unknown, durationMs = 212_000L)

        coVerify(exactly = 1) { music.saveLengthIfMissing(7L, 212_000L) }
    }

    @Test fun `a SoundCloud preview's 30 seconds are not the song's length`() = runTest {
        start()
        show(unknown.copy(soundCloudId = "12", soundCloudPreview = true), durationMs = 30_000L)

        coVerify(exactly = 0) { music.saveLengthIfMissing(any(), any()) }
    }

    @Test fun `a stream with no row is saved with its length when the listen is, never under its own id`() = runTest {
        val video = "dQw4w9WgXcQ"
        val stream = Track(id = video.hashCode().toLong(), title = "Stream", artist = "Z", youtubeId = video)
        start()
        show(stream, durationMs = 212_000L)
        advanceTimeBy(31_000L) // no length known when it started: a listen after 30 s
        runCurrent()

        coVerify(exactly = 0) { music.saveLengthIfMissing(any(), any()) }
        coVerify(exactly = 1) { music.ensureTrackPersisted(stream.copy(durationMs = 212_000L)) }
    }
}
