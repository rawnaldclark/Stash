package com.stash.feature.nowplaying

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.stash.core.data.prefs.CaratulasTransitionState
import com.stash.core.data.prefs.CaratulasTransitionSync
import com.stash.core.data.prefs.caratulasHandoverStartRemainingMs
import com.stash.core.media.PlayerRepository
import com.stash.core.model.PlayerState
import com.stash.core.model.RepeatMode
import com.stash.core.model.Track
import com.stash.core.ui.caratulas.LocalCaratulasQueueIndex
import com.stash.core.ui.caratulas.LocalCaratulasSongFadeMs
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn

/**
 * The app-root provider of the carátulas runtime: the playing song's queue place, the cover
 * hand-over's resolved duration, and the EARLY hand-over of an audio crossfade, read ONCE here —
 * from the player and the preference sync — and handed to every cover-transition surface through
 * the CompositionLocals ([LocalCaratulasQueueIndex], [LocalCaratulasSongFadeMs],
 * [LocalCaratulasHandover]). No caller threads its own queue position or its own timing down: the
 * mini player, the big art and the fullscreen art all read the same live values the same way,
 * from wherever in the tree they sit.
 *
 * [queueIndex] mirrors `PlayerRepository.playerState`'s `currentIndex`: the box compares it with
 * the last seen one, and a rise is a skip ahead while a fall is a skip back — the pairs play
 * their forward variant or their mirrored one accordingly.
 */
@HiltViewModel
class CaratulasRuntimeViewModel @Inject constructor(
    private val playerRepository: PlayerRepository,
    caratulasSync: CaratulasTransitionSync,
) : ViewModel() {

    /** The playing song's place in the playback queue, as the player itself sees it. */
    val queueIndex: StateFlow<Int?> = playerRepository.playerState
        .map { state -> state.currentIndex.takeIf { it >= 0 } }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    /**
     * A new song's front fades in over this many ms on the fullscreen art: the hand-over's own
     * resolved duration while it plays (two thirds of the crossfade's, the 2 s default without
     * it), so the fullscreen keeps the same beat as the mini player and the big art; the
     * fullscreen art's own intrinsic 300 ms crossfade (FullArt's `SONG_FADE_MS`) stands when
     * the hand-over is off.
     */
    val songFadeMs: StateFlow<Long> = caratulasSync.state
        .map { sync -> if (sync.inAppActive) sync.durationMs else 300L }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), 300L)

    /**
     * The EARLY cover hand-over (the crossfade sync, punto 1). While the audio crossfade's blend
     * runs, the arriving song is offered here BEFORE the player's metadata swaps — the metadata
     * only lands on the surfaces at the blend's END, which fired every transition late, after
     * the outgoing song's time had already run out. The offer opens when the wall-clock
     * remaining reaches [caratulasHandoverStartRemainingMs], so the animation starts inside the
     * outgoing track's last seconds and its midpoint lands on the blend's own midpoint: the
     * visual crossing rides the middle of the mix window, covering the outgoing's end and the
     * incoming's start symmetrically.
     *
     * Once fired, the offer LATCHES for the blend — held while the same song is still current —
     * so the metadata's late arrival (the same cover, one key) restarts nothing, and the offer
     * clears the moment the surfaces catch up or the song moves on: a manual Next/Prev, a seek
     * out of the window, crossfade turning off or the in-app switch flipping all end it, and a
     * paused player never fires one. Rapid song changes stay handled by the box's own debounce.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    val handover: StateFlow<CaratulasHandover?> = caratulasSync.state
        .flatMapLatest { sync ->
            // A preference change re-runs the decision from scratch: the latch belongs to one
            // blend, under the switches that were live when it fired.
            latched = null
            if (!sync.inAppActive || !sync.crossfadeOn) {
                flowOf(null)
            } else {
                combine(
                    playerRepository.playerState,
                    playerRepository.currentPosition,
                    playerRepository.playbackSpeed,
                ) { state, positionMs, speed ->
                    resolveHandover(sync, state, positionMs, speed)
                }
            }
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    /** The latched offer of the blend in flight, held until the metadata catches up. */
    private var latched: CaratulasHandover? = null

    /** One decision of the early hand-over, from the player's live state. Main thread. */
    private fun resolveHandover(
        sync: CaratulasTransitionState,
        state: PlayerState,
        positionMs: Long,
        speed: Float,
    ): CaratulasHandover? {
        val current = state.currentTrack
        val latch = latched
        if (latch != null) {
            // The blend is over when the surfaces caught up (the metadata shows the arriving
            // song), and cancelled when the queue moved anywhere else: either way the offer
            // ends and the surfaces fall back to the metadata's own target.
            val caughtUp = current?.id == latch.nextTrack.id
            if (caughtUp || current == null || current.id != latch.fromTrackId) {
                latched = null
                return null
            }
            return latch
        }
        // A fresh fire: only a real blend — playing, a known length, a next song, not a
        // repeat-one loop (the service never fades into the same track).
        if (current == null) return null
        if (!state.isPlaying) return null
        if (state.repeatMode == RepeatMode.ONE) return null
        if (state.durationMs <= 0L) return null
        val next = state.queue.getOrNull(state.currentIndex + 1) ?: return null
        if (next.id == current.id) return null
        // Crossfade is wall-clock time: the fade's window is measured against the listener's
        // clock, so the remaining time is taken at the playback speed too.
        val safeSpeed = if (speed > 0f) speed else 1f
        val remainingMs = ((state.durationMs - positionMs.coerceIn(0L, state.durationMs)) / safeSpeed).toLong()
        if (remainingMs <= 0L) return null
        val threshold = caratulasHandoverStartRemainingMs(sync.crossfadeOn, sync.crossfadeMs, sync.durationMs)
        if (threshold <= 0L || remainingMs > threshold) return null
        return CaratulasHandover(fromTrackId = current.id, nextTrack = next).also { latched = it }
    }
}

/**
 * One fired early hand-over: the blend's outgoing song (the latch's owner — the offer dies the
 * moment this song stops being the current one), and the arriving song whose cover the surfaces
 * offer before the metadata swaps. Each surface derives its own cover key from [nextTrack], so
 * the early hand-over shows EXACTLY what the metadata will show — the swap finds the same key
 * and restarts nothing.
 */
data class CaratulasHandover(
    val fromTrackId: Long,
    val nextTrack: Track,
)

/**
 * The song an audio crossfade is blending in right now, provided at the app's root alongside
 * [LocalCaratulasQueueIndex] — null when no blend runs (crossfade off, no resolved next song,
 * the transitions paused, or the metadata already caught up). Surfaces feed it to their
 * [com.stash.core.ui.caratulas.CaratulasTransitionBox] as the early target.
 */
val LocalCaratulasHandover = compositionLocalOf<Track?> { null }

/** Wraps [content] with the carátulas runtime locals, provided live from the one view model. */
@Composable
fun CaratulasRuntimeProvider(content: @Composable () -> Unit) {
    val viewModel: CaratulasRuntimeViewModel = hiltViewModel()
    val queueIndex by viewModel.queueIndex.collectAsStateWithLifecycle()
    val songFadeMs by viewModel.songFadeMs.collectAsStateWithLifecycle()
    val handover by viewModel.handover.collectAsStateWithLifecycle()
    CompositionLocalProvider(
        LocalCaratulasQueueIndex provides queueIndex,
        LocalCaratulasSongFadeMs provides songFadeMs,
        LocalCaratulasHandover provides handover?.nextTrack,
    ) { content() }
}
