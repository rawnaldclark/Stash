package com.stash.core.ui.theme

import androidx.compose.foundation.IndicationNodeFactory
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.interaction.FocusInteraction
import androidx.compose.foundation.interaction.InteractionSource
import androidx.compose.foundation.interaction.PressInteraction
import androidx.compose.material3.LocalRippleConfiguration
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusEventModifierNode
import androidx.compose.ui.focus.FocusState
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.ContentDrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.node.DelegatableNode
import androidx.compose.ui.node.DrawModifierNode
import androidx.compose.ui.node.ModifierNodeElement
import androidx.compose.ui.node.TraversableNode
import androidx.compose.ui.node.findNearestAncestor
import androidx.compose.ui.node.invalidateDraw
import androidx.compose.ui.unit.dp
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.ui.node.CompositionLocalConsumerModifierNode
import androidx.compose.ui.node.currentValueOf
import com.stash.core.ui.components.isTv
import kotlinx.coroutines.launch

/**
 * A remote needs to show where it is, and Material's own focus is a 10 % tint, lost from across a room. On a TV this gives
 * [content] a stronger tint on Material's controls and a ring on everything else that can be clicked. MaterialTheme sets its
 * own again, so it goes inside each one; elsewhere it changes nothing.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TvHighlight(content: @Composable () -> Unit) {
    if (isTv()) {
        CompositionLocalProvider(
            LocalRippleConfiguration provides TvRippleConfiguration,
            LocalIndication provides TvIndication,
            LocalTvRingColor provides MaterialTheme.colorScheme.primary,
            content = content,
        )
    } else {
        content()
    }
}

/** The ring's thickness, and that of the line of the opposite tone inside it. */
internal val TvRingWidth = 3.dp
internal val TvRingInnerWidth = 2.dp

/** The line inside the ring: it shows on a chosen button filled with the ring's own colour too. */
internal fun tvRingInner(color: Color): Color =
    if (color.luminance() > 0.4f) Color.Black.copy(alpha = 0.6f) else Color.White.copy(alpha = 0.8f)

/** The theme's primary, read as the ring is drawn: an indication that carried it would be a new one, with no ring, at each song. */
private val LocalTvRingColor = compositionLocalOf { Color.White }

/** What a TV draws on a click that has no look of its own: the ring while it has the highlight, a tint while it's pressed. */
private data object TvIndication : IndicationNodeFactory {
    override fun create(interactionSource: InteractionSource): DelegatableNode = TvIndicationNode(interactionSource)
}

private class TvIndicationNode(private val interactions: InteractionSource) :
    Modifier.Node(), DrawModifierNode, CompositionLocalConsumerModifierNode {
    private var focused = 0
    private var pressed = 0

    override fun onAttach() {
        // A row used again further down the list starts without what it had.
        focused = 0
        pressed = 0
        coroutineScope.launch {
            interactions.interactions.collect {
                when (it) {
                    is FocusInteraction.Focus -> focused++
                    is FocusInteraction.Unfocus -> focused--
                    is PressInteraction.Press -> pressed++
                    is PressInteraction.Release, is PressInteraction.Cancel -> pressed--
                    else -> return@collect
                }
                invalidateDraw()
            }
        }
    }

    override fun ContentDrawScope.draw() {
        drawContent()
        if (pressed <= 0 && focused <= 0) return
        val color = currentValueOf(LocalTvRingColor)
        if (pressed > 0) drawRect(color.copy(alpha = 0.2f))
        // Its own ring is there already (tvFocusRing), in the control's shape.
        if (focused <= 0 || (findNearestAncestor(TvRingKey) as? TvRingedNode)?.focused == true) return
        // The shape isn't known here: a chip or button is round at its ends, a row or a card a little at its corners.
        val low = size.minDimension
        val corner = if (low <= 60.dp.toPx() && size.maxDimension <= low * 8) low / 2 else 12.dp.toPx()
        ring(color, inset = 0f, width = TvRingWidth.toPx(), corner)
        ring(tvRingInner(color), inset = TvRingWidth.toPx(), width = TvRingInnerWidth.toPx(), corner)
    }

    private fun ContentDrawScope.ring(color: Color, inset: Float, width: Float, corner: Float) {
        val edge = inset + width / 2
        if (size.minDimension <= edge * 2) return
        drawRoundRect(
            color,
            topLeft = Offset(edge, edge),
            size = Size(size.width - edge * 2, size.height - edge * 2),
            cornerRadius = CornerRadius((corner - edge).coerceAtLeast(0f)),
            style = Stroke(width),
        )
    }
}

private object TvRingKey

/** Marks a control that draws its own ring, so [TvIndication] doesn't draw a second one. Before the control's click. */
internal data object TvRinged : ModifierNodeElement<TvRingedNode>() {
    override fun create() = TvRingedNode()
    override fun update(node: TvRingedNode) = Unit
}

internal class TvRingedNode : Modifier.Node(), TraversableNode, FocusEventModifierNode {
    override val traverseKey: Any = TvRingKey
    var focused = false
        private set

    override fun onFocusEvent(focusState: FocusState) {
        focused = focusState.isFocused
    }
}
