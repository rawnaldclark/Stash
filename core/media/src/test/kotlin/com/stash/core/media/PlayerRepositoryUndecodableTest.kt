package com.stash.core.media

import android.os.Bundle
import android.os.Looper
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.TrackGroup
import androidx.media3.common.Tracks
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.MediaController
import androidx.test.core.app.ApplicationProvider
import com.google.common.collect.ImmutableList
import com.google.common.truth.Truth.assertThat
import com.stash.core.data.prefs.AutoplayRadioPreference
import com.stash.core.data.repository.MusicRepository
import com.stash.core.data.sync.TrackIdentityEvents
import com.stash.core.media.diagnostics.PlaybackDiagnosticsLog
import com.stash.core.media.listen.ListenTogetherController
import com.stash.core.media.service.StashPlaybackService.Companion.EXTRA_TRACK_ID
import com.stash.core.media.streaming.StreamUrlCache
import com.stash.core.model.scannedTrackId
import io.mockk.clearMocks
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.launch
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf

/**
 * #1018: a song whose audio this phone can't decode (ALAC on a phone without an ALAC decoder) raises no
 * error in Media3, it "plays" in silence to its end (UndecodableAudioPlayerTest). The repository finds it
 * from the tracks and handles it as a file that failed to decode: skipped with a word, one notice per run,
 * and a run that goes on stops instead of racing through the queue. A decoder that refuses the format with
 * an error is said out loud the same way.
 *
 * The controller is a mock playing a queue of [items]; [seekToNextMediaItem] moves it on.
 */
@androidx.annotation.OptIn(UnstableApi::class)
@RunWith(RobolectricTestRunner::class)
class PlayerRepositoryUndecodableTest {
    private val musicRepository: MusicRepository = mockk { every { trackDeletions } returns MutableSharedFlow() }
    private val streamUrlCache: StreamUrlCache = mockk<StreamUrlCache>(relaxUnitFun = true).also { every { it.get(any()) } returns null }
    private val controller: MediaController = mockk(relaxed = true) { every { isConnected } returns true }
    private val trackIdentityEvents: TrackIdentityEvents = mockk { every { changes } returns MutableSharedFlow() }
    private val diagnostics = PlaybackDiagnosticsLog()

    private val messages = mutableListOf<String>()
    private var collector: Job? = null

    /** The queue the mock controller plays, the song it is on, and whether it should be playing. */
    private var items: List<MediaItem> = emptyList()
    private var index = 0
    private var playing = true

    /** What the player knows of each song's tracks, by media id. */
    private val tracksById = mutableMapOf<String, Tracks>()

    @After fun tearDown() {
        collector?.cancel()
    }

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    private fun audio(mime: String, support: Int): Tracks {
        val format = Format.Builder().setSampleMimeType(mime).setChannelCount(2).setSampleRate(44_100).build()
        val selected = support == C.FORMAT_HANDLED
        return Tracks(ImmutableList.of(Tracks.Group(TrackGroup(format), false, intArrayOf(support), booleanArrayOf(selected))))
    }

    /** ALAC on a phone with no ALAC decoder: unsupported, nothing selected. */
    private val alacNoDecoder = audio(MimeTypes.AUDIO_ALAC, C.FORMAT_UNSUPPORTED_SUBTYPE)
    private val aacPlays = audio(MimeTypes.AUDIO_AAC, C.FORMAT_HANDLED)

    /** An All Songs file (a scanned id, a content:// document) with [tracks]. */
    private fun scanned(row: Long, tracks: Tracks): MediaItem =
        item(scannedTrackId(row), "content://com.android.externalstorage.documents/document/primary%3AMusic%2FT$row.m4a", "T$row", tracks)

    private fun streamed(id: Long, tracks: Tracks): MediaItem = item(id, "stash-resolve://track/$id", "T$id", tracks)

    private fun item(id: Long, uri: String, title: String, tracks: Tracks): MediaItem {
        val built = MediaItem.Builder()
            .setMediaId(id.toString())
            .setUri(uri)
            .setMediaMetadata(
                MediaMetadata.Builder().setTitle(title).setArtist("A")
                    .setExtras(Bundle().apply { putLong(EXTRA_TRACK_ID, id) }).build(),
            )
            .build()
        tracksById[built.mediaId] = tracks
        return built
    }

    private fun build(queue: List<MediaItem>, playWhenReady: Boolean = true): PlayerRepositoryImpl {
        items = queue
        index = 0
        playing = playWhenReady
        val repo = PlayerRepositoryImpl(
            context = ApplicationProvider.getApplicationContext(),
            playbackStateStore = mockk(relaxed = true),
            musicRepository = musicRepository,
            streamingPreference = mockk(relaxed = true),
            streamResolver = mockk(),
            streamUrlCache = streamUrlCache,
            // Offline (a relaxed mock says not connected): nothing is retried as a stream.
            connectivity = mockk(relaxed = true),
            trackDao = mockk(relaxed = true),
            playbackResumer = mockk(relaxed = true),
            radioEngines = radioEngines(mockk()),
            trackIdentityEvents = trackIdentityEvents,
            playbackSessionBus = PlaybackSessionBus(),
            autoplayRadioPreference = AutoplayRadioPreference.Off,
            listenTogether = ListenTogetherController(ApplicationProvider.getApplicationContext()),
            diagnosticsLog = diagnostics,
        )
        repo.controllerDeferred = controller
        idle()
        // The session-bus collector's initial "not alive" releases the seam; re-seat it (see PlayerRepositoryIdleResumeTest).
        repo.controllerDeferred = controller
        every { controller.mediaItemCount } answers { items.size }
        every { controller.getMediaItemAt(any()) } answers { items[firstArg()] }
        every { controller.currentMediaItem } answers { items.getOrNull(index) }
        every { controller.currentMediaItemIndex } answers { index }
        every { controller.hasNextMediaItem() } answers { index < items.lastIndex }
        every { controller.seekToNextMediaItem() } answers { index++ }
        every { controller.playWhenReady } answers { playing }
        every { controller.pause() } answers { playing = false }
        every { controller.play() } answers { playing = true }
        every { controller.playbackState } returns Player.STATE_READY
        every { controller.currentTracks } answers { items.getOrNull(index)?.let { tracksById[it.mediaId] } ?: Tracks.EMPTY }
        clearMocks(controller, answers = false)
        collector = CoroutineScope(Dispatchers.Main).launch { repo.userMessages.collect { messages += it } }
        idle()
        return repo
    }

    /** What the player reports for the song it is on once its tracks are read, and its silent "start" when they can't play. */
    private fun PlayerRepositoryImpl.tracksReadAndStarted() {
        playerListener.onTracksChanged(controller.currentTracks)
        playerListener.onIsPlayingChanged(true)
        idle()
    }

    // ── songs Media3 would play in silence ──

    @Test fun `a playing All Songs file this phone can't decode is skipped with a word, not played in silence`() {
        val repo = build(listOf(scanned(1, alacNoDecoder), scanned(2, aacPlays)))

        repo.tracksReadAndStarted()

        verify(exactly = 1) { controller.seekToNextMediaItem() }
        verify(exactly = 1) { controller.play() }
        assertThat(messages).containsExactly("Stash can't play ALAC files on this phone yet, so it skipped “T1”.")
        val noted = diagnostics.recentErrors().first()
        assertThat(noted.code).isEqualTo("ERROR_CODE_DECODING_FORMAT_UNSUPPORTED")
        assertThat(noted.branch).isEqualTo("UNDECODABLE ALAC (stream instead, or skip)")
        assertThat(noted.trackId).isEqualTo(scannedTrackId(1))
    }

    @Test fun `audio that plays is left alone`() {
        val repo = build(listOf(scanned(1, aacPlays), scanned(2, aacPlays)))

        repo.tracksReadAndStarted()

        verify(exactly = 0) { controller.seekToNextMediaItem() }
        verify(exactly = 0) { controller.pause() }
        assertThat(messages).isEmpty()
    }

    @Test fun `a paused one waits, and is skipped when play is pressed`() {
        val repo = build(listOf(scanned(1, alacNoDecoder), scanned(2, aacPlays)), playWhenReady = false)

        repo.playerListener.onTracksChanged(controller.currentTracks)
        idle()
        verify(exactly = 0) { controller.seekToNextMediaItem() }
        assertThat(messages).isEmpty()

        playing = true
        repo.playerListener.onPlayWhenReadyChanged(true, Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST)
        idle()
        verify(exactly = 1) { controller.seekToNextMediaItem() }
        assertThat(messages).containsExactly("Stash can't play ALAC files on this phone yet, so it skipped “T1”.")
    }

    @Test fun `one update that reads the tracks and presses play checks the song once`() {
        val repo = build(listOf(scanned(1, alacNoDecoder), scanned(2, alacNoDecoder), scanned(3, aacPlays)))

        repo.playerListener.onTracksChanged(controller.currentTracks)
        repo.playerListener.onPlayWhenReadyChanged(true, Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST)
        repo.playerListener.onIsPlayingChanged(true)
        idle()

        // One skip, past T1 only: the second song is checked when its own tracks are read.
        verify(exactly = 1) { controller.seekToNextMediaItem() }
        assertThat(index).isEqualTo(1)
    }

    @Test fun `a run of them says so once, and a long queue stops after the limit instead of racing through it`() {
        val repo = build((1L..40L).map { scanned(it, alacNoDecoder) })

        // Each song's silent "start" comes with its tracks: it must not count as something that played.
        repeat(StreamErrorCascadeGuard.LOCAL_SKIP_LIMIT + 3) { repo.tracksReadAndStarted() }

        verify(exactly = StreamErrorCascadeGuard.LOCAL_SKIP_LIMIT - 1) { controller.seekToNextMediaItem() }
        verify(exactly = 1) { controller.pause() }
        assertThat(index).isEqualTo(StreamErrorCascadeGuard.LOCAL_SKIP_LIMIT - 1)
        assertThat(messages).containsExactly(
            "Stash can't play ALAC files on this phone yet, so it skipped “T1”.",
            "Stash can't play ALAC files on this phone yet. Paused after 10 songs in a row that couldn't play.",
        ).inOrder()
    }

    @Test fun `a queue where nothing can play stops at its end with one notice`() {
        val repo = build(listOf(scanned(1, alacNoDecoder), scanned(2, alacNoDecoder), scanned(3, alacNoDecoder)))

        repeat(3) { repo.tracksReadAndStarted() }

        verify(exactly = 2) { controller.seekToNextMediaItem() }
        verify(exactly = 1) { controller.pause() }
        assertThat(messages).containsExactly(
            "Stash can't play ALAC files on this phone yet, so it skipped “T1”.",
            "Stash can't play ALAC files on this phone yet. None of the songs in this queue can play right now.",
        ).inOrder()
    }

    @Test fun `a song that plays between two of them starts a new run, with its own notice`() {
        val repo = build(listOf(scanned(1, alacNoDecoder), scanned(2, aacPlays), scanned(3, alacNoDecoder), scanned(4, aacPlays)))

        repo.tracksReadAndStarted() // T1 skipped
        repo.tracksReadAndStarted() // T2 plays
        index = 2 // T2 ended: the player moved on by itself
        repo.tracksReadAndStarted() // T3 skipped

        verify(exactly = 2) { controller.seekToNextMediaItem() }
        assertThat(messages).containsExactly(
            "Stash can't play ALAC files on this phone yet, so it skipped “T1”.",
            "Stash can't play ALAC files on this phone yet, so it skipped “T3”.",
        ).inOrder()
    }

    @Test fun `a stream this phone can't decode is skipped too, not tried again`() {
        val repo = build(listOf(streamed(5, alacNoDecoder), streamed(6, aacPlays)))

        repo.tracksReadAndStarted()

        verify(exactly = 1) { controller.seekToNextMediaItem() }
        // Not the cascade's same-song retry (a seek back into it): the codec won't change on a second try.
        verify(exactly = 0) { controller.seekTo(any<Int>(), any<Long>()) }
        assertThat(messages).containsExactly("Stash can't play ALAC files on this phone yet, so it skipped “T5”.")
        assertThat(diagnostics.recentErrors().first().branch).isEqualTo("UNDECODABLE ALAC (skip)")
    }

    // ── a decoder that fails with an error ──

    @Test fun `a decoder that refuses the format says which, and skips`() {
        // The phone lists a decoder for it (the track was selected), which then refuses it.
        val repo = build(listOf(scanned(1, audio(MimeTypes.AUDIO_ALAC, C.FORMAT_HANDLED)), scanned(2, aacPlays)))

        repo.playerListener.onPlayerError(PlaybackException("refused", null, PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED))
        idle()

        verify(exactly = 1) { controller.seekToNextMediaItem() }
        assertThat(messages).containsExactly("Stash can't play ALAC files on this phone yet, so it skipped “T1”.")
    }

    @Test fun `a decode that fails partway is said without blaming the format`() {
        val repo = build(listOf(scanned(1, audio(MimeTypes.AUDIO_FLAC, C.FORMAT_HANDLED)), scanned(2, aacPlays)))

        repo.playerListener.onPlayerError(PlaybackException("bad frame", null, PlaybackException.ERROR_CODE_DECODING_FAILED))
        idle()

        verify(exactly = 1) { controller.seekToNextMediaItem() }
        assertThat(messages).containsExactly("Stash couldn't play “T1” on this phone, so it skipped it.")
    }

    @Test fun `a missing file is skipped as before, without a format notice`() {
        val repo = build(listOf(scanned(1, Tracks.EMPTY), scanned(2, aacPlays)))

        repo.playerListener.onPlayerError(PlaybackException("gone", null, PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND))
        idle()

        verify(exactly = 1) { controller.seekToNextMediaItem() }
        assertThat(messages).isEmpty()
    }
}
