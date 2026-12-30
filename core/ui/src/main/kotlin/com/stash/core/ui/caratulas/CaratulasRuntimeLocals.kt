package com.stash.core.ui.caratulas

import androidx.compose.runtime.compositionLocalOf

/**
 * The playing song's place in the playback queue, as the player itself sees it — provided once at
 * the app's root (feature:nowplaying's `CaratulasRuntimeProvider`, which mirrors
 * `PlayerRepository.playerState`), so every cover-transition surface reads it without each
 * caller having to thread its own queue position down: [CaratulasTransitionBox] compares it with
 * the last seen one, and a rise is a skip ahead while a fall is a skip back — the pairs play
 * their forward variant or their mirrored one accordingly. `null` (the default, and the
 * provider not up yet): the box's in-memory history infers the direction instead.
 */
val LocalCaratulasQueueIndex = compositionLocalOf<Int?> { null }

/**
 * A new song's front fades in over this many ms on the fullscreen art: the cover hand-over's own
 * FIXED duration (1.5 s) while it plays — never a function of the audio crossfade's seconds
 * (the decoupling, rama «Transiciones de carátulas 2») — so the fullscreen keeps the same beat
 * as the mini player and the big art instead of its own shorter, out-of-step one. Provided at
 * the app's root alongside [LocalCaratulasQueueIndex]; the default is the fullscreen art's
 * intrinsic 300 ms crossfade, which stands when the hand-over is off.
 */
val LocalCaratulasSongFadeMs = compositionLocalOf<Long> { 300L }
