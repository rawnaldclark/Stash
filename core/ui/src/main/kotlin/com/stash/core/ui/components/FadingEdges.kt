package com.stash.core.ui.components

import androidx.compose.foundation.ScrollState
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.unit.dp

/** How far in from an edge [fadingEdges] fades what goes on past it. */
val EDGE_FADE = 24.dp

/**
 * Fades a scrolling middle's content out over [EDGE_FADE] at each edge that has more to scroll to. The fade grows over the
 * first [EDGE_FADE] of scrolling, so a screen at rest shows everything at full strength. One offscreen layer, masked DstIn:
 * what's behind it is never touched. Goes before `verticalScroll` in the chain.
 */
fun Modifier.fadingEdges(scroll: ScrollState): Modifier = this
    .graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }
    .drawWithContent {
        drawContent()
        val fade = EDGE_FADE.toPx()
        val above = (scroll.value / fade).coerceIn(0f, 1f)
        val below = ((scroll.maxValue - scroll.value) / fade).coerceIn(0f, 1f)
        if (above > 0f) {
            drawRect(
                Brush.verticalGradient(0f to Color.Black.copy(alpha = 1f - above), 1f to Color.Black, startY = 0f, endY = fade),
                size = Size(size.width, fade),
                blendMode = BlendMode.DstIn,
            )
        }
        if (below > 0f) {
            drawRect(
                Brush.verticalGradient(0f to Color.Black, 1f to Color.Black.copy(alpha = 1f - below), startY = size.height - fade, endY = size.height),
                topLeft = Offset(0f, size.height - fade),
                size = Size(size.width, fade),
                blendMode = BlendMode.DstIn,
            )
        }
    }
