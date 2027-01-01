package com.stash.core.ui.components.record

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.Dp

/**
 * A mix's record as a picture, for a card on Home or in Library: its own rings, in the colors of its songs' [covers], bent the way it
 * feels ([moods], core:data's keys), with its first cover on the label. It stands still and costs one drawing, so a shelf of them
 * scrolls like any other cover.
 */
@Composable
fun MixPicture(covers: List<String>, moods: Collection<String>, size: Dp, modifier: Modifier = Modifier) {
    val some = remember(covers) { covers.distinct().take(COLORS) }
    val tones = rememberCoverTones(some)
    val grooves = remember(tones, some) {
        val colors = some.mapNotNull { tones[it] }
        if (colors.isEmpty()) List<Color?>(GROOVES) { null } else grooveBands(colors, GROOVES)
    }
    val feel = remember(moods) { GrooveFeel.of(moods) }
    MixRecord(grooves = grooves, feel = feel, size = size, modifier = modifier, art = some.firstOrNull(), animate = false)
}

private const val COLORS = 6

/** Enough to fill the picture; [MixRecord] draws as many of them as a record this small can show apart. */
private const val GROOVES = 36
