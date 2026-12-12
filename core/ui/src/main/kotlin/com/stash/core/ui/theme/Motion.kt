package com.stash.core.ui.theme

import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.Easing

/** Premium Crisp motion tokens (spec §3.5). Named so screens never use ad-hoc values. */
object StashMotion {
    const val DUR_SHORT_MS = 180
    const val DUR_MED_MS = 260
    // Screen-level transitions: the one place their lengths live. Under the system's "Remove animations"
    // (animator scale 0) Compose runs all of these instantly.
    /** Bottom-tab switch: a quick crossfade, no slide. */
    const val TAB_SWITCH_MS = 120
    /** A page pushed or popped inside a tab (also what Back and predictive Back play). */
    const val PUSH_POP_MS = 200
    /** The nav bar's pill / icon / label move. */
    const val NAV_ITEM_MS = 180
    /** Now Playing opening or closing from the mini player (still physical, just quicker). */
    const val PLAYER_SHEET_MS = 300
    /** Any other whole-screen swap (a flow's step, a page's stage). */
    const val SCREEN_SWAP_MS = 220
    const val PRESS_SCALE = 0.97f
    const val SECTION_STAGGER_MS = 40
    // Material standard curves.
    val EaseEnter: Easing = CubicBezierEasing(0.0f, 0.0f, 0.2f, 1.0f)  // FastOutSlowIn (decelerate)
    val EaseStandard: Easing = CubicBezierEasing(0.4f, 0.0f, 0.2f, 1.0f) // desktop --ease-standard (FastOutSlowIn)
    val EaseExit: Easing = CubicBezierEasing(0.4f, 0.0f, 1.0f, 1.0f)   // FastOutLinearIn (accelerate)
}
