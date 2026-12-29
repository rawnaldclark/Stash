package com.stash.feature.nowplaying

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.stash.core.data.prefs.CaratulasTransitionSync
import com.stash.core.media.PlayerRepository
import com.stash.core.ui.caratulas.LocalCaratulasQueueIndex
import com.stash.core.ui.caratulas.LocalCaratulasSongFadeMs
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn

/**
 * The app-root provider of the carátulas runtime: the playing song's queue place and the cover
 * hand-over's resolved duration, read ONCE here — from the player and the preference sync — and
 * handed to every cover-transition surface through two CompositionLocals
 * ([LocalCaratulasQueueIndex], [LocalCaratulasSongFadeMs]). No caller threads its own queue
 * position or its own timing down: the mini player, the big art and the fullscreen art all read
 * the same live values the same way, from wherever in the tree they sit.
 *
 * [queueIndex] mirrors `PlayerRepository.playerState`'s `currentIndex`: the box compares it with
 * the last seen one, and a rise is a skip ahead while a fall is a skip back — the pairs play
 * their forward variant or their mirrored one accordingly.
 */
@HiltViewModel
class CaratulasRuntimeViewModel @Inject constructor(
    playerRepository: PlayerRepository,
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
}

/** Wraps [content] with the two carátulas runtime locals, provided live from the one view model. */
@Composable
fun CaratulasRuntimeProvider(content: @Composable () -> Unit) {
    val viewModel: CaratulasRuntimeViewModel = hiltViewModel()
    val queueIndex by viewModel.queueIndex.collectAsStateWithLifecycle()
    val songFadeMs by viewModel.songFadeMs.collectAsStateWithLifecycle()
    CompositionLocalProvider(
        LocalCaratulasQueueIndex provides queueIndex,
        LocalCaratulasSongFadeMs provides songFadeMs,
    ) { content() }
}
