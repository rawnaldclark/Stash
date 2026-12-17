package com.stash.core.ui.components

import androidx.compose.runtime.compositionLocalOf

/**
 * Opens the Sound sheet (the equalizer) over whatever is on screen: from Now Playing and from Settings › Audio &
 * Quality › Equalizer, the same sheet. The app provides it once, with the sheet's host; null where it isn't.
 */
val LocalOpenSound = compositionLocalOf<(() -> Unit)?> { null }
