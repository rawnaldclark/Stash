package com.stash.core.media.listening

import com.stash.core.data.db.dao.ListeningEventDao
import com.stash.core.data.db.entity.ListeningEventEntity
import com.stash.core.data.repository.MusicRepository
import com.stash.core.media.PlayerRepository
import com.stash.core.media.StreamRoutingResult
import com.stash.core.media.StreamingHaltedEvent
import com.stash.core.model.PlaybackSource
import com.stash.core.model.PlayerState
import com.stash.core.model.PlaylistType
import com.stash.core.model.Track
import com.stash.core.model.TrackItem
import io.mockk.coEvery
import io.mockk.mockk
import io.mockk.slot
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.time.ZoneOffset

/**
 * v83: each listen keeps what it was played from (Home's "Your listening" shows an album or a playlist as one
 * card), read from the player as the song starts.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ListeningRecorderPlayedFromTest {

    private class FakePlayerRepository(initial: PlayerState) : PlayerRepository {
        private val stateFlow = MutableStateFlow(initial)
        private val positionFlow = MutableStateFlow(0L)
        private val speedFlow = MutableStateFlow(1f)

        /** What [playedFrom] answers. */
        var from: (Long) -> PlaybackSource = { PlaybackSource.Unknown }

        override fun playedFrom(trackId: Long): PlaybackSource = from(trackId)

        override val playerState: StateFlow<PlayerState> get() = stateFlow
        override val currentPosition: Flow<Long> get() = positionFlow
        override val streamingHaltedEvents: SharedFlow<StreamingHaltedEvent> =
            MutableSharedFlow<StreamingHaltedEvent>().asSharedFlow()
        override val userMessages: SharedFlow<String> = MutableSharedFlow<String>().asSharedFlow()

        fun setState(state: PlayerState) { stateFlow.value = state }

        override suspend fun play() = Unit
        override suspend fun pause() = Unit
        override suspend fun skipNext() = Unit
        override suspend fun skipPrevious() = Unit
        override suspend fun seekTo(positionMs: Long) = Unit
        override suspend fun setQueue(tracks: List<Track>, startIndex: Int, source: PlaybackSource) = Unit
        override fun resumeLastQueue() = Unit
        override suspend fun shuffleLibrary(): Boolean = false
        override suspend fun startRadio(seed: com.stash.core.data.radio.RadioSeed, keepCurrent: Boolean) =
            com.stash.core.model.RadioStartResult.NoStation
        override fun stopRadio() = Unit
        override val radioSeedLabel: StateFlow<String?> = MutableStateFlow(null)
        override suspend fun addNext(track: Track) = false
        override suspend fun addToQueue(track: Track) = false
        override suspend fun addToQueue(tracks: List<Track>) = false
        override suspend fun toggleShuffle() = Unit
        override suspend fun cycleRepeatMode() = Unit
        override suspend fun removeFromQueue(index: Int) = Unit
        override suspend fun insertInQueue(index: Int, track: Track) = false
        override suspend fun moveInQueue(from: Int, to: Int) = Unit
        override suspend fun skipToQueueIndex(index: Int) = Unit
        override suspend fun playTrack(track: Track) = StreamRoutingResult.NotAvailable
        override suspend fun playFromStream(item: TrackItem) = StreamRoutingResult.NotAvailable
        override fun setVolume(volume: Float) = Unit
        override val playbackSpeed: StateFlow<Float> get() = speedFlow
        override fun setPlaybackSpeed(speed: Float) { speedFlow.value = speed }
    }

    /** 180 s: the listen counts after 90 s of playing. */
    private val trackA = Track(id = 1L, title = "A", artist = "X", album = "", durationMs = 180_000)

    private fun passthroughMusicRepository(): MusicRepository =
        mockk<MusicRepository>().also { repository ->
            coEvery { repository.ensureTrackPersisted(any()) } coAnswers { firstArg<Track>().id }
        }

    private fun TestScope.recorder(
        player: FakePlayerRepository,
        dao: ListeningEventDao,
        playlistType: suspend (Long) -> PlaylistType? = { null },
    ) = ListeningRecorder(
        playerRepository = player,
        musicRepository = passthroughMusicRepository(),
        listeningEventDao = dao,
        trackSkipEventDao = mockk(relaxed = true),
        scrobbler = mockk(relaxed = true),
        listenSinks = mockk(relaxed = true),
        scope = backgroundScope,
        nowMs = { testScheduler.currentTime },
        zone = { ZoneOffset.UTC },
        playlistType = playlistType,
    )

    /** The listen [player] records for [trackA] after 100 s of playing. */
    private fun TestScope.recordedListen(
        player: FakePlayerRepository,
        playlistType: suspend (Long) -> PlaylistType? = { null },
        meanwhile: () -> Unit = {},
    ): ListeningEventEntity {
        val dao = mockk<ListeningEventDao>(relaxed = true)
        val listen = slot<ListeningEventEntity>()
        coEvery { dao.recordCompletedListen(capture(listen)) } returns 55L
        recorder(player, dao, playlistType).start()
        runCurrent()
        advanceTimeBy(30_000); runCurrent()
        meanwhile()
        advanceTimeBy(70_000); runCurrent()
        return listen.captured
    }

    @Test fun `a song heard from a mix keeps the mix, by id and name`() = runTest {
        val player = FakePlayerRepository(PlayerState(isPlaying = true, currentTrack = trackA))
        player.from = { PlaybackSource.Playlist(9, "Daily Discover") }
        val listen = recordedListen(player, playlistType = { if (it == 9L) PlaylistType.STASH_MIX else null })
        assertEquals("mix", listen.playedFromKind)
        assertEquals("9", listen.playedFromId)
        assertEquals("Daily Discover", listen.playedFromName)
        assertNull(listen.playedFromArtist)
    }

    @Test fun `a song heard from an album keeps the album`() = runTest {
        val player = FakePlayerRepository(PlayerState(isPlaying = true, currentTrack = trackA))
        player.from = { PlaybackSource.Album("Dummy", "Portishead", "YOUTUBE:MPREb_x") }
        val listen = recordedListen(player)
        assertEquals(listOf("album", "YOUTUBE:MPREb_x", "Dummy", "Portishead"),
            listOf(listen.playedFromKind, listen.playedFromId, listen.playedFromName, listen.playedFromArtist))
    }

    @Test fun `what it was played from is read as the song starts, not when the listen counts`() = runTest {
        val player = FakePlayerRepository(PlayerState(isPlaying = true, currentTrack = trackA))
        player.from = { PlaybackSource.Playlist(9, "Road trip") }
        // An autoplay radio takes over the queue while the last song plays.
        val listen = recordedListen(player, meanwhile = { player.from = { PlaybackSource.Radio("A") } })
        assertEquals("playlist", listen.playedFromKind)
        assertEquals("9", listen.playedFromId)
    }

    @Test fun `a song the player can't place is kept as none, and a failed type read keeps a playlist`() = runTest {
        val unknown = FakePlayerRepository(PlayerState(isPlaying = true, currentTrack = trackA))
        assertEquals("none", recordedListen(unknown).playedFromKind)

        val playlist = FakePlayerRepository(PlayerState(isPlaying = true, currentTrack = trackA))
        playlist.from = { PlaybackSource.Playlist(9, "Road trip") }
        val listen = recordedListen(playlist, playlistType = { throw IllegalStateException("db closed") })
        assertEquals("playlist", listen.playedFromKind)
    }
}
