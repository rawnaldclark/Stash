package com.stash.core.ui.components.motion

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.runtime.getValue
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.unit.dp
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.zIndex
import com.stash.core.ui.components.isTv
import com.stash.core.ui.components.tvReturnsHere
import com.stash.core.ui.components.tvRing
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.scale
import androidx.compose.ui.composed
import com.stash.core.ui.components.tvRingAround
import com.stash.core.ui.theme.StashMotion

/** How far each side of something moves out at most as it gets a TV's highlight. */
private val TvGrowth = 4.dp

/**
 * Scales content to StashMotion.PRESS_SCALE while pressed via [interactionSource]. On a TV it also has the remote's
 * highlight: a ring round it (a card's title starts at its very edge), [corner] being its own; or with [ringOnIt], its
 * shape, on its edge, for what has no room round it; or none at all with [ring] false, for what has one elsewhere.
 */
fun Modifier.pressScale(
    interactionSource: MutableInteractionSource,
    corner: Dp = 10.dp,
    ringOnIt: Shape? = null,
    ring: Boolean = true,
): Modifier = composed {
    val tv = isTv()
    val focused by interactionSource.collectIsFocusedAsState()
    val pressed by interactionSource.collectIsPressedAsState()
    val scale by animateFloatAsState(
        targetValue = if (pressed) StashMotion.PRESS_SCALE else if (tv && focused) 1.035f else 1f,
        animationSpec = tween(StashMotion.DUR_SHORT_MS, easing = StashMotion.EaseEnter),
        label = "pressScale",
    )
    if (!tv) return@composed this.scale(scale)
    this.tvReturnsHere()
        // Over what comes next to it, which is drawn later and would lie over the ring.
        .zIndex(if (focused && ring) 1f else 0f)
        // Something wide (the mini player's bar) would otherwise grow past its margins, and its ring's ends be cut off.
        .graphicsLayer {
            val grown = scale.coerceAtMost(1f + TvGrowth.toPx() * 2 / size.maxDimension.coerceAtLeast(1f))
            scaleX = grown
            scaleY = grown
        }
        .then(
            when {
                !focused || !ring -> Modifier
                ringOnIt != null -> Modifier.tvRing(ringOnIt, MaterialTheme.colorScheme.primary)
                else -> Modifier.tvRingAround(corner, MaterialTheme.colorScheme.primary)
            },
        )
}
