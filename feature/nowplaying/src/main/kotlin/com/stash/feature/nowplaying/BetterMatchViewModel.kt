package com.stash.feature.nowplaying

import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.stash.core.media.OtherVersionResult
import com.stash.core.media.PlayerRepository
import com.stash.core.media.preview.PreviewPlayer
import com.stash.core.media.preview.PreviewState
import com.stash.core.model.Track
import com.stash.data.download.matching.ManualMatch
import com.stash.data.download.matching.ManualMatchSearcher
import com.stash.data.download.matching.ManualSearch
import com.stash.data.download.matching.VersionsOf
import com.stash.data.download.preview.PreviewUrlExtractor
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import javax.inject.Inject
import kotlin.math.abs
import kotlin.math.roundToInt

/*
 * ⋮ › Find a better match: the versions of the playing song YouTube has, each with how its length compares with the
 * song's own, a preview, and a pick that plays it in the song's slot from where the song is
 * (PlayerRepository.playOtherVersion). Play-time only: the library keeps its match; Flag as Wrong Match and Failed
 * Matches remain the way to change that.
 */

/** Within this many seconds of the song's own length a version reads "Same length". */
internal const val SAME_LENGTH_SECONDS = 2

/** A version further than this from the song's length is never marked "Closest": closest of far-off ones isn't close. */
internal const val CLOSEST_MAX_SECONDS = 10

/** [BetterMatchViewModel.picking] while "Back to the original" is being played in (never a video id: those are 11 long). */
internal const val PICKING_ORIGINAL = "original"

/**
 * One version in the sheet.
 *
 * @property diffSeconds how much longer (+) or shorter (−) than the song it is, rounded; null when either length is
 *   unknown (a YouTube Music row can come without one).
 * @property closest the other version nearest the song's length ([versionRows] says when one is).
 */
data class VersionRow(
    val match: ManualMatch,
    val diffSeconds: Int?,
    val closest: Boolean = false,
) {
    val sameLength: Boolean get() = isSameLength(diffSeconds)
}

/**
 * The sheet's two lists: the version playing now when the search found it, and the others in search order.
 *
 * @property playingDiffSeconds how far from the song's length what plays now is: the found row's, else what the
 *   player says it lasts; null when unknown.
 */
data class VersionRows(val playing: VersionRow?, val others: List<VersionRow>, val playingDiffSeconds: Int? = null)

/** Whether a version [diffSeconds] off the song's length reads "Same length". */
internal fun isSameLength(diffSeconds: Int?): Boolean = diffSeconds != null && abs(diffSeconds) <= SAME_LENGTH_SECONDS

/** How many whole seconds a version of [durationSeconds] is longer (+) or shorter (−) than a song of [songMs]. */
internal fun lengthDiffSeconds(durationSeconds: Double, songMs: Long): Int? {
    if (durationSeconds <= 0.0 || songMs <= 0L) return null
    return (durationSeconds - songMs / 1_000.0).roundToInt()
}

/**
 * The search's [results] as the sheet lists them: the one whose video plays now ([playingVideoId]) on its own and
 * never among the others, the rest in the search's order (YouTube Music's songs first).
 *
 * Closest goes to the other version nearest the song's length ([songMs]), within [CLOSEST_MAX_SECONDS], ties to the
 * first listed; but to none while any version in the sheet reads "Same length", the one playing included (its
 * length the player's [playingMs] when the search didn't find it): that one is closer than any Closest.
 */
internal fun versionRows(
    results: List<ManualMatch>,
    songMs: Long,
    playingVideoId: String?,
    playingMs: Long = 0L,
): VersionRows {
    val playing = playingVideoId?.let { id -> results.firstOrNull { it.candidate.videoId == id } }
        ?.let { VersionRow(it, lengthDiffSeconds(it.candidate.durationSeconds, songMs)) }
    val others = results.filter { it.candidate.videoId != playingVideoId }
        .map { VersionRow(it, lengthDiffSeconds(it.candidate.durationSeconds, songMs)) }
    val playingDiff = if (playing != null) playing.diffSeconds else lengthDiffSeconds(playingMs / 1_000.0, songMs)
    val anySameLength = isSameLength(playingDiff) || others.any { it.sameLength }
    val closest = if (anySameLength) {
        null
    } else {
        others.withIndex()
            .filter { (_, row) -> row.diffSeconds != null && abs(row.diffSeconds) <= CLOSEST_MAX_SECONDS }
            .minByOrNull { (_, row) -> abs(row.diffSeconds!!) }
            ?.index
    }
    return VersionRows(
        playing = playing,
        others = others.mapIndexed { i, row -> if (i == closest) row.copy(closest = true) else row },
        playingDiffSeconds = playingDiff,
    )
}

/** The song playing, as the sheet needs it. */
data class BetterMatchSong(
    val track: Track,
    /** The song's own length (from where it came from), 0 when unknown. */
    val songMs: Long,
    /** The length of what plays now, as the player knows it; 0 until it does. */
    val playingMs: Long,
    /** The YouTube video playing now, when what plays is a YouTube stream; null for any other source. */
    val playingVideoId: String?,
)

/** What a pick, an undo or a preview came to, for the screen to say. */
sealed interface BetterMatchEvent {
    /** The picked version plays now from [positionMs]; [isSong] says whether it is a release's song or a video. */
    data class Swapped(val positionMs: Long, val isSong: Boolean) : BetterMatchEvent
    data object Undone : BetterMatchEvent
    data object UndoFailed : BetterMatchEvent
    /** "Back to the original": the song's slot plays what it held before the first pick. */
    data object Restored : BetterMatchEvent
    data object RestoreFailed : BetterMatchEvent
    /** Nothing changed ([OtherVersionResult] says why). */
    data class NotSwapped(val result: OtherVersionResult) : BetterMatchEvent
    data object PreviewFailed : BetterMatchEvent
}

@HiltViewModel
class BetterMatchViewModel @Inject constructor(
    private val player: PlayerRepository,
    private val searcher: ManualMatchSearcher,
    private val previewPlayer: PreviewPlayer,
    private val previewUrlExtractor: PreviewUrlExtractor,
) : ViewModel() {

    /**
     * The song (track id) whose slot plays a version picked here, and that version's video, as the player said when
     * the sheet opened ([PlayerRepository.otherVersionPlaying]): a picked version keeps the song's own video id.
     */
    private val otherVersion = MutableStateFlow<Pair<Long, String>?>(null)

    /** The song playing, or null when nothing does. Only what the sheet reads: position ticks don't re-emit it. */
    val song: StateFlow<BetterMatchSong?> = combine(player.playerState, otherVersion) { state, picked ->
        state.currentTrack?.let { track ->
            BetterMatchSong(
                track = track,
                songMs = track.durationMs,
                playingMs = state.durationMs,
                playingVideoId = picked?.takeIf { it.first == track.id }?.second
                    ?: track.youtubeId?.takeIf { track.streamOrigin == YOUTUBE_ORIGIN },
            )
        }
    }
        .distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    private val _search = MutableStateFlow<ManualSearch?>(null)

    /** The open search: its words, rows and progress. Null before the sheet first opens. */
    val search: StateFlow<ManualSearch?> = _search.asStateFlow()

    private val previewLoading = MutableStateFlow<String?>(null)
    private val _picking = MutableStateFlow<String?>(null)

    /**
     * The version whose pick is being played in ([PICKING_ORIGINAL] for "Back to the original"): its row shows a
     * spinner, and no other pick starts.
     */
    val picking: StateFlow<String?> = _picking.asStateFlow()

    /** The song plays a version picked here, so the sheet offers "Back to the original" at its top. */
    val canRestoreOriginal: StateFlow<Boolean> = otherVersion
        .map { it != null }
        .stateIn(viewModelScope, SharingStarted.Eagerly, false)

    /** The version previewing now, as the preview player says. */
    val previewing: StateFlow<String?> = previewPlayer.previewState
        .map { state -> (state as? PreviewState.Playing)?.videoId?.takeIf { it == activePreviewId } }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    /** The version whose preview is loading. */
    val previewLoadingId: StateFlow<String?> = previewLoading.asStateFlow()

    private val _events = MutableSharedFlow<BetterMatchEvent>(extraBufferCapacity = 4)
    val events: SharedFlow<BetterMatchEvent> = _events.asSharedFlow()

    private var searchJob: Job? = null
    private var previewJob: Job? = null
    private var activePreviewId: String? = null
    private var activePreviewRequest: Long? = null
    private var activePreviewAttempt: Long? = null
    private var previewRetried = false

    /** The song was playing when a preview paused it: closing the sheet, stopping the preview or a pick plays it on. */
    private var pausedSongForPreview = false

    init {
        viewModelScope.launch {
            previewPlayer.playerErrors.collect { e -> onPreviewError(e.videoId, e.attemptId) }
        }
    }

    /**
     * The sheet opened for [track]: searches its artist and title for its versions (the artist's other songs left
     * out), unless that search is already open, and asks whether a version picked here plays now.
     */
    fun open(track: Track) {
        viewModelScope.launch {
            otherVersion.value = player.otherVersionPlaying(track.id)?.let { videoId -> track.id to videoId }
        }
        val open = _search.value
        if (open != null && open.trackId == track.id && !open.failed) return
        search(track.id, searcher.queryFor(track.artist, track.title), VersionsOf(track.artist, track.title))
    }

    /** The search box's words, searched on the keyboard's Search key: everything they find shows. */
    fun searchFor(words: String) {
        val trackId = _search.value?.trackId ?: song.value?.track?.id ?: return
        search(trackId, words, versionsOf = null)
    }

    private fun search(trackId: Long, words: String, versionsOf: VersionsOf?) {
        searchJob?.cancel()
        searchJob = viewModelScope.launch {
            searcher.search(trackId, words, versionsOf).collect { _search.value = it }
        }
    }

    /**
     * Previews [videoId] on the preview player. The song playing pauses for it (the preview takes the audio focus,
     * as Search's preview does) and plays on when the preview is stopped, a version is picked or the sheet closes.
     */
    fun preview(videoId: String) {
        if (activePreviewId == videoId && (previewLoading.value == videoId || previewing.value == videoId)) return
        cancelPreview()
        val main = player.playerState.value
        if (main.isPlaying || main.playWhenReady) {
            pausedSongForPreview = true
            viewModelScope.launch { player.pause() }
        }
        val request = previewPlayer.claimRequest()
        activePreviewId = videoId
        activePreviewRequest = request
        previewRetried = false
        previewLoading.value = videoId
        previewJob = viewModelScope.launch {
            try {
                val url = previewUrlExtractor.extractStreamUrl(videoId, allowYtDlp = true)
                if (activePreviewId != videoId) return@launch
                val attempt = previewPlayer.playUrlIfClaimed(request, videoId, url) { activePreviewAttempt = it }
                if (attempt == null) forgetPreview()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "preview of $videoId failed: ${e.message}")
                failPreview(videoId)
            } finally {
                if (previewLoading.value == videoId && activePreviewId == videoId) previewLoading.value = null
            }
        }
    }

    /** The preview's stop button: the preview stops and the song plays on if it was playing. */
    fun stopPreview() {
        cancelPreview()
        resumeSong()
    }

    /**
     * One yt-dlp retry for a preview that failed to play, as Failed Matches' finder does (it retries load errors
     * only; this module doesn't see the player's error codes, and a second link for one preview costs little).
     */
    private fun onPreviewError(videoId: String, attemptId: Long) {
        if (videoId != activePreviewId || attemptId != activePreviewAttempt) return
        val request = activePreviewRequest ?: return
        if (previewRetried || !previewPlayer.isRequestCurrent(request)) {
            failPreview(videoId)
            return
        }
        previewRetried = true
        activePreviewAttempt = null
        previewLoading.value = videoId
        previewJob = viewModelScope.launch {
            try {
                val url = previewUrlExtractor.extractViaYtDlpForRetry(videoId)
                if (activePreviewId != videoId) return@launch
                if (previewPlayer.playUrlIfClaimed(request, videoId, url) { activePreviewAttempt = it } == null) forgetPreview()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "preview retry of $videoId failed: ${e.message}")
                failPreview(videoId)
            } finally {
                if (previewLoading.value == videoId && activePreviewId == videoId) previewLoading.value = null
            }
        }
    }

    private fun failPreview(videoId: String) {
        if (activePreviewId != videoId) return
        cancelPreview()
        _events.tryEmit(BetterMatchEvent.PreviewFailed)
    }

    /** Stops this sheet's preview, if any; the song stays as it is. */
    private fun cancelPreview() {
        previewJob?.cancel()
        previewJob = null
        previewPlayer.cancelRequest(activePreviewRequest)
        previewPlayer.stopIfCurrent(activePreviewAttempt)
        forgetPreview()
    }

    private fun forgetPreview() {
        activePreviewId = null
        activePreviewRequest = null
        activePreviewAttempt = null
        previewRetried = false
        previewLoading.value = null
    }

    private fun resumeSong() {
        if (!pausedSongForPreview) return
        pausedSongForPreview = false
        viewModelScope.launch { player.play() }
    }

    /**
     * Plays [match] in the song's slot, from where the song is. The sheet stays open, its row spinning, until the
     * stream is found; [events] then says what happened.
     */
    fun pick(match: ManualMatch) {
        val trackId = song.value?.track?.id ?: _search.value?.trackId ?: return
        if (_picking.value != null) return
        _picking.value = match.candidate.videoId
        cancelPreview()
        viewModelScope.launch {
            try {
                val result = player.playOtherVersion(
                    videoId = match.candidate.videoId,
                    trackId = trackId,
                    versionDurationMs = (match.candidate.durationSeconds * 1_000).toLong(),
                )
                if (result is OtherVersionResult.Playing) {
                    resumeSong()
                    _events.emit(BetterMatchEvent.Swapped(result.positionMs, match.isSong))
                } else {
                    _events.emit(BetterMatchEvent.NotSwapped(result))
                }
            } finally {
                _picking.value = null
            }
        }
    }

    /** The snackbar's Undo: the version the pick replaced goes back where it was. */
    fun undo() {
        viewModelScope.launch {
            _events.emit(if (player.undoOtherVersion()) BetterMatchEvent.Undone else BetterMatchEvent.UndoFailed)
        }
    }

    /**
     * "Back to the original": the song's slot plays what it held before the first version was picked for it (the
     * Tidal FLAC, say), going on from where the song is, however many picks or undos came since.
     */
    fun restoreOriginal() {
        val trackId = song.value?.track?.id ?: return
        if (_picking.value != null) return
        _picking.value = PICKING_ORIGINAL
        cancelPreview()
        viewModelScope.launch {
            try {
                val restored = player.restoreOriginalVersion(trackId)
                if (restored) {
                    otherVersion.value = null
                    resumeSong()
                }
                _events.emit(if (restored) BetterMatchEvent.Restored else BetterMatchEvent.RestoreFailed)
            } finally {
                _picking.value = null
            }
        }
    }

    /** The sheet closed: its preview stops, the song plays on if a preview paused it, and the next open searches anew. */
    fun close() {
        cancelPreview()
        resumeSong()
        searchJob?.cancel()
        searchJob = null
        _search.update { null }
        otherVersion.value = null
    }

    override fun onCleared() {
        cancelPreview()
        super.onCleared()
    }

    private companion object {
        const val TAG = "BetterMatch"

        /** The stream origin of a YouTube stream (YouTubeStreamResolver.ORIGIN). */
        const val YOUTUBE_ORIGIN = "youtube"
    }
}
