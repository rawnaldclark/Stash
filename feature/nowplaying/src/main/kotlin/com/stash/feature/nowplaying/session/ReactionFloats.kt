package com.stash.feature.nowplaying.session

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.size
import androidx.compose.material3.LocalTextStyle
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.stash.core.model.listen.ServerMessage
import com.stash.core.ui.components.personColor
import kotlinx.coroutines.flow.SharedFlow
import kotlin.math.ceil
import kotlin.math.roundToInt

/** A pixel position that moves (the room panel's top edge), read while drawing. Not a lambda: a `() -> Float` boxes each call. */
internal fun interface PxSource {
    fun px(): Float
}

/** A text face on its way up: [frames] as [faceFrames] gives them. [animated]: a big one, drawn larger, stepping between its frames. */
private data class Floater(val id: Long, val frames: List<String>, val from: String, val lane: Float, val animated: Boolean = false)

/** How many times a big face steps between its frames on the way up. */
private const val FACE_STEPS = 6

private const val MAX_FLOATERS = 10

/** How far a face rises, at most (the mockup's 230 of a 390 cover): [floatRise]. */
private val RiseMax = 230.dp

/** A face starts this far above the cover's bottom edge, and keeps this far from its sides. */
private val Lift = 20.dp
private val SideInset = 16.dp

/** A face's pill: at least this tall, this far around the face, ringed this thick. */
private val PillMin = 30.dp
private val PillSide = 10.dp
private val PillFoot = 5.dp
private val PillRing = 2.dp

private fun Density.pillWidth(face: Int): Int = face + 2 * PillSide.roundToPx()

private fun Density.pillHeight(face: Int): Int = maxOf(PillMin.roundToPx(), face + 2 * PillFoot.roundToPx())

private fun DrawScope.drawPill(face: TextLayoutResult, ring: Color) {
    val corner = size.minDimension / 2f
    drawRoundRect(Color(0xE60B0B12), cornerRadius = CornerRadius(corner))
    val stroke = ceil(PillRing.toPx())
    drawRoundRect(
        ring,
        topLeft = Offset(stroke / 2f, stroke / 2f),
        size = Size(size.width - stroke, size.height - stroke),
        cornerRadius = CornerRadius(corner - stroke / 2f),
        style = Stroke(stroke),
    )
    drawText(face, topLeft = Offset(PillSide.roundToPx().toFloat(), ((size.height - face.size.height) / 2f).roundToInt().toFloat()))
}

/**
 * The room's reactions, rising over the cover (the pull-up room): each face in a pill ringed in its sender's
 * colour, at most [ReactionGate]'s four a second and [MAX_FLOATERS] at once, spread across the cover by
 * [floatLane]. They rise from the cover's bottom edge, or from the room's top edge ([floor]) once the room is
 * pulled up over it, so they always show over what is left of the cover.
 *
 * Fills its parent, which must be the box [area] is measured in. [area]: the cover's bounds there; an empty one
 * (lyrics mode, or before the first layout) means the whole box. Each face moves in the draw phase: a frame of
 * the rise recomposes nothing, and allocates nothing. With animations off ([animate] false) a face shows in place
 * and fades without travelling.
 *
 * Decorative: a screen reader hears the feed's line instead. This box fills the player and the faces rise over its
 * buttons, so nothing in here may have semantics, or a finger exploring the screen finds nothing at all ([quietLayer]):
 * each pill is drawn by hand, its face included.
 */
@Composable
internal fun ReactionFloats(
    reactions: SharedFlow<ServerMessage.Reaction>,
    animate: Boolean,
    area: () -> Rect,
    floor: PxSource,
    modifier: Modifier = Modifier,
) {
    val floaters = remember { mutableStateListOf<Floater>() }
    LaunchedEffect(reactions) {
        val gate = ReactionGate()
        var next = 0L
        reactions.collect { r ->
            // One this app doesn't know (a newer app's face) shows as nothing; a friend's older app sends an emoji.
            val frames = faceFrames(r.emoji) ?: return@collect
            if (!gate.allow(System.currentTimeMillis())) return@collect
            if (floaters.size >= MAX_FLOATERS) floaters.removeAt(0)
            val id = next++
            floaters += Floater(id, frames, r.from, floatLane(id), animated = frames.size > 1)
        }
    }
    val density = LocalDensity.current
    val riseMax = with(density) { RiseMax.toPx() }
    val lift = with(density) { Lift.toPx() }
    val inset = with(density) { SideInset.toPx() }
    // This box's own size, for when there is no cover to rise over. A plain holder: nothing recomposes from it.
    val box = remember { FloatArray(2) }
    val measurer = rememberTextMeasurer()
    val style = LocalTextStyle.current.merge(TextStyle(color = Color(0xFFE8E8F0), fontSize = 13.sp, lineHeight = 16.sp))
    Box(modifier.onSizeChanged { box[0] = it.width.toFloat(); box[1] = it.height.toFloat() }) {
        floaters.forEach { f ->
            key(f.id) {
                val progress = remember { Animatable(0f) }
                LaunchedEffect(Unit) {
                    progress.animateTo(1f, tween(durationMillis = if (animate) 2_600 else 1_200, easing = LinearOutSlowInEasing))
                    floaters.remove(f)
                }
                // A big one steps between its frames; only a change of frame recomposes, not each frame of the rise.
                val frame by remember { derivedStateOf { if (f.animated && animate) (progress.value * FACE_STEPS).toInt() % f.frames.size else f.frames.lastIndex } }
                val face = remember(measurer, style, frame) { measurer.measure(f.frames[frame], style, softWrap = false, maxLines = 1) }
                val ring = personColor(f.from)
                Spacer(
                    Modifier
                        // Read in the draw phase: a frame of the rise, or of the room being pulled up, recomposes nothing.
                        .quietLayer {
                            val p = progress.value
                            val a = area()
                            val cover = a.width > 0f && a.height > 0f
                            val left = if (cover) a.left else 0f
                            val width = if (cover) a.width else box[0]
                            val bottom = minOf(if (cover) a.bottom else box[1], floor.px()) - lift
                            val rise = if (cover) floatRise(riseMax, a.height, above = bottom - size.height - a.top) else riseMax
                            val room = (width - 2f * inset - size.width).coerceAtLeast(0f)
                            translationX = left + inset + f.lane * room
                            translationY = bottom - size.height - if (animate) rise * p else 0f
                            // In over the first eighth, then fading out as it climbs.
                            alpha = if (p < 0.12f) p / 0.12f else 1f - (p - 0.12f) / 0.88f
                            val grow = if (f.animated) 1.3f else 1f
                            val s = (if (p < 0.12f) 0.6f + 0.4f * (p / 0.12f) else 1f) * grow
                            scaleX = s
                            scaleY = s
                            // A big one rocks a little as it climbs.
                            if (f.animated && animate) rotationZ = 5f * kotlin.math.sin(p * 4f * Math.PI.toFloat())
                        }
                        .size(with(density) { DpSize(pillWidth(face.size.width).toDp(), pillHeight(face.size.height).toDp()) })
                        .drawBehind { drawPill(face, ring) },
                )
            }
        }
    }
}
