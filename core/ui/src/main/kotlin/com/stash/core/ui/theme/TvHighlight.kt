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
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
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
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.runtime.State
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.node.requireLayoutCoordinates
import androidx.compose.ui.geometry.translate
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

/** How far a ring on something's own edge reaches past it. */
private val TvRingOver = 1.dp

/** How far a ring round something reaches: its own thickness and a little air. */
internal val TvRingRoom = 7.dp

/** How far in from a row's edge its ring runs, and its corner: a card cuts the corners of its first and last row round. */
internal val TvRowInset = 3.dp
private val TvRowCorner = 14.dp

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
        // The shape isn't known here. What's low and short is a button or a chip and what's small and square is a round one;
        // the rest is a row or a card.
        val low = size.minDimension
        val long = size.maxDimension
        val round = (low <= 50.dp.toPx() && long <= low * 8) || (low <= 72.dp.toPx() && long <= low * 1.1f)
        if (round) drawTvRing(color, corner = low / 2) else drawTvRowRing(color)
    }
}

/** The ring of a row, or of anything whose shape isn't known: a little in from its edge, clear of a card's round corners. */
internal fun DrawScope.drawTvRowRing(color: Color) =
    drawTvRing(color, corner = TvRowCorner.toPx(), beside = -TvRowInset.toPx(), above = -TvRowInset.toPx())

/** The ring and the line inside it, on the edge of what's drawn or [beside] and [above] it (and below), out of its way; less than 0 is in from it. */
internal fun DrawScope.drawTvRing(color: Color, corner: Float, beside: Float = 0f, above: Float = 0f): Unit =
    drawTvRing(color, RoundRect(Rect(-beside, -above, size.width + beside, size.height + above), CornerRadius(corner)), over = 0f)

/** The ring and the line inside it, in [shape]. It starts [over] outside that edge, so no line of a fill or a border shows along it. */
internal fun DrawScope.drawTvRing(color: Color, shape: RoundRect, over: Float = TvRingOver.toPx()) {
    fun line(color: Color, inset: Float, width: Float) {
        val by = inset + width / 2
        if (shape.width <= by * 2 || shape.height <= by * 2) return
        fun CornerRadius.within() = CornerRadius((x - by).coerceAtLeast(0f), (y - by).coerceAtLeast(0f))
        val path = Path()
        path.addRoundRect(
            RoundRect(
                Rect(shape.left + by, shape.top + by, shape.right - by, shape.bottom - by),
                topLeft = shape.topLeftCornerRadius.within(),
                topRight = shape.topRightCornerRadius.within(),
                bottomRight = shape.bottomRightCornerRadius.within(),
                bottomLeft = shape.bottomLeftCornerRadius.within(),
            ),
        )
        drawPath(path, color, style = Stroke(width))
    }
    val ring = TvRingWidth.toPx()
    // The inner line starts under the ring, so nothing shows between the two.
    line(tvRingInner(color), inset = ring / 2, width = ring / 2 + TvRingInnerWidth.toPx())
    line(color, inset = -over, width = ring + over)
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

/** The ring of a button whose click ([seen], while it has the highlight) is smaller than its modifier: tvSeenRing. */
internal data class TvSeenRing(val seen: State<LayoutCoordinates?>, val shape: Shape, val color: Color) :
    ModifierNodeElement<TvSeenRingNode>() {
    override fun create() = TvSeenRingNode(seen, shape, color)
    override fun update(node: TvSeenRingNode) {
        node.seen = seen
        node.shape = shape
        node.color = color
        node.invalidateDraw()
    }
}

internal class TvSeenRingNode(var seen: State<LayoutCoordinates?>, var shape: Shape, var color: Color) :
    Modifier.Node(), DrawModifierNode, FocusEventModifierNode {
    private var focused = false

    override fun onFocusEvent(focusState: FocusState) {
        if (focused == focusState.hasFocus) return
        focused = focusState.hasFocus
        invalidateDraw()
    }

    override fun ContentDrawScope.draw() {
        drawContent()
        val button = seen.value?.takeIf { focused && it.isAttached } ?: return
        if ((findNearestAncestor(TvRingKey) as? TvRingedNode)?.focused == true) return
        val at = requireLayoutCoordinates().localBoundingBoxOf(button, clipBounds = false)
        val edge = shape.createOutline(at.size, layoutDirection, this)
        drawTvRing(color, ((edge as? Outline.Rounded)?.roundRect ?: RoundRect(edge.bounds)).translate(at.topLeft))
    }
}
