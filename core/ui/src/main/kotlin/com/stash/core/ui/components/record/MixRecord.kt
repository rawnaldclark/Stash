package com.stash.core.ui.components.record

import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameMillis
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import com.stash.core.ui.ambient.rememberLoopsStill
import com.stash.core.ui.ambient.rememberReducedMotion
import com.stash.core.ui.components.rememberPageActive
import kotlin.math.PI
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.sin

/**
 * A mix as a record: one groove per song, from the rim in. A colored groove is a song the mix has, in its cover's color; a null one
 * is a song it still has to find, a thin dark line. The feel bends them ([GrooveFeel]).
 *
 * It is cut, not faded: a groove that gets a song, or another one, is drawn once round from the top. A longer mix packs the grooves
 * tighter and they slide there. Turning costs one layer's rotation, not a new drawing; it stops under Remove animations, with the
 * battery saver on and while the page isn't in front.
 *
 * @param label The label's share of the record. Holds [art], and [content] on top of it, which doesn't turn.
 * @param animate False draws it finished, with no clock at all: the still pictures on Home and in Library.
 * @param together How far apart (ms) neighbouring grooves start when many change at once. One that changes alone starts at once.
 */
@Composable
fun MixRecord(
    grooves: List<Color?>,
    feel: List<GrooveWave>,
    size: Dp,
    modifier: Modifier = Modifier,
    label: Float = LABEL,
    art: String? = null,
    turning: Boolean = false,
    animate: Boolean = true,
    turnSeconds: Int = 18,
    together: Int = 26,
    cutMs: Int = 950,
    content: @Composable BoxScope.() -> Unit = {},
) {
    val reduced = rememberReducedMotion()
    val cut = remember { RecordCut() }
    var clock by remember { mutableLongStateOf(0L) }
    if (!animate || reduced) {
        // Set while composing, so the first frame is the finished record.
        remember(grooves, feel) { cut.settle(grooves, feel); clock++ }
    } else {
        LaunchedEffect(grooves, feel) {
            cut.set(grooves, feel, withFrameMillis { it }, together, cutMs)
            do withFrameMillis { clock = it } while (clock < cut.until)
        }
    }

    val still = rememberLoopsStill()
    val front = rememberPageActive()
    val spinning = turning && animate && !still && front
    // It runs up and runs down like a deck, instead of stopping dead.
    val speed by animateFloatAsState(if (spinning) 1f else 0f, tween(if (reduced) 0 else 1_300, easing = FastOutSlowInEasing), label = "deck")
    val pace = rememberUpdatedState(speed)
    val period = rememberUpdatedState(turnSeconds)
    var spin by remember { mutableFloatStateOf(0f) }
    val moving = spinning || speed > 0f
    LaunchedEffect(moving) {
        if (!moving || reduced) return@LaunchedEffect
        var last = withFrameMillis { it }
        while (true) withFrameMillis { now ->
            spin = (spin + (now - last).coerceAtMost(50) * .36f * pace.value / period.value) % 360f
            last = now
        }
    }

    Box(modifier.requiredSize(size), contentAlignment = Alignment.Center) {
        Box(
            Modifier.fillMaxSize().graphicsLayer {
                rotationZ = spin
                // Drawn once and turned as a picture. A still one needs no picture of itself.
                compositingStrategy = if (animate) CompositingStrategy.Offscreen else CompositingStrategy.Auto
            },
            contentAlignment = Alignment.Center,
        ) {
            Canvas(Modifier.fillMaxSize()) { with(cut) { cutAll(clock, label) } }
            if (art != null) {
                AsyncImage(
                    model = art, contentDescription = null, contentScale = ContentScale.Crop,
                    modifier = Modifier.requiredSize(size * label).clip(CircleShape),
                )
                Canvas(Modifier.requiredSize(size * label)) {
                    drawCircle(RIM, style = Stroke(1.dp.toPx()))
                    drawCircle(HOLE, radius = this.size.minDimension * .036f)
                }
            }
        }
        // The light stays where it is while the record turns under it.
        Canvas(Modifier.fillMaxSize()) { light(label) }
        content()
    }
}

/** The label's share of a record with a cover on it. Stash Bot's is wider: its face has to fit. */
const val LABEL = .3f
const val BOT_LABEL = .385f

private val VINYL = arrayOf(.3f to Color(0xFF0A0A0E), .7f to Color(0xFF131318), 1f to Color(0xFF0C0C10))
private val PAPER = Color(0xFF17171D)
private val HOLE = Color(0xFF0A0A0E)
private val RIM = Color.White.copy(alpha = .16f)
private val EMPTY = Color.White.copy(alpha = .13f)
private const val OUTER = .955f
private const val INNER = .045f
private const val WAVE_MS = 1_500L
private const val COUNT_MS = 700L
private const val TOP = -PI.toFloat() / 2
private const val TURN = 2 * PI.toFloat()

private fun ease(t: Float) = if (t < .5f) 4 * t * t * t else 1 - (-2 * t + 2).pow(3) / 2

/** A record being cut: what each groove was, what it becomes and since when. Plain fields, read while drawing. */
private class RecordCut {
    private class Groove(var from: Color?, var to: Color?, var at: Long, var ms: Int) {
        fun done(now: Long) = if (ms <= 0) 1f else ((now - at).toFloat() / ms).coerceIn(0f, 1f)
    }

    private class Wave(val shape: GrooveWave, val from: Float, val to: Float)

    private var grooves: List<Groove> = emptyList()
    private var waves: List<Wave> = emptyList()
    private var feel: List<GrooveWave>? = null
    private var waveAt = 0L
    private var countFrom = 0f
    private var countAt = 0L

    /** When everything will have reached its place (frame time, ms). */
    var until = 0L
        private set

    // Settled grooves keep their line until the record's size, feel or number of grooves changes.
    private val lines = HashMap<Int, Path>()
    private var linesFor: List<Any>? = null

    fun settle(colors: List<Color?>, shape: List<GrooveWave>) {
        grooves = colors.map { Groove(it, it, 0, 0) }
        waves = shape.map { Wave(it, it.height, it.height) }
        feel = shape
        countFrom = colors.size.toFloat()
        countAt = 0
        until = 0
    }

    fun set(colors: List<Color?>, shape: List<GrooveWave>, now: Long, together: Int, ms: Int) {
        if (colors.size != grooves.size) {
            countFrom = if (grooves.isEmpty()) colors.size.toFloat() else shown(now)
            countAt = now
        }
        var nth = 0
        grooves = colors.mapIndexed { i, color ->
            val old = grooves.getOrNull(i)
            if (old != null && old.to == color) return@mapIndexed old
            val was = old?.let { if (it.done(now) >= .5f) it.to else it.from }
            Groove(was, color, now + together * nth++, ms)
        }
        if (shape != feel) {
            // The new feel rises while the old one lies down, from wherever it was.
            val heights = waves.associate { it.shape to height(it, now) }
            val first = feel == null
            waves = shape.map { Wave(it, if (first) it.height else heights[it] ?: 0f, it.height) } +
                heights.filterKeys { it !in shape }.map { (wave, h) -> Wave(wave, h, 0f) }
            feel = shape
            waveAt = now
        }
        until = maxOf(grooves.maxOfOrNull { it.at + it.ms } ?: 0L, waveAt + WAVE_MS, countAt + COUNT_MS)
    }

    private fun shown(now: Long) = countFrom + (grooves.size - countFrom) * ease(((now - countAt).toFloat() / COUNT_MS).coerceIn(0f, 1f))

    private fun height(w: Wave, now: Long) =
        if (w.from == w.to) w.to else w.from + (w.to - w.from) * ease(((now - waveAt).toFloat() / WAVE_MS).coerceIn(0f, 1f))

    fun DrawScope.cutAll(now: Long, label: Float) {
        val r = size.minDimension / 2
        val ink = r * label
        drawCircle(Brush.radialGradient(*VINYL, center = center, radius = r), radius = r * .985f)
        drawCircle(RIM.copy(alpha = .14f), radius = r * .98f, style = Stroke(1f))
        drawCircle(PAPER, radius = ink)
        drawCircle(RIM, radius = ink, style = Stroke(1f))
        val inner = ink + r * INNER
        val outer = r * OUTER
        if (grooves.isEmpty()) return

        val count = shown(now)
        val bending = waves.map { it.shape.copy(height = height(it, now)) }.filter { it.height > 0f }
        // Fewer grooves than songs where they'd run together: the small pictures on Home and in Library.
        val cuts = fitGrooves(grooves, outer - inner, 1.9.dp.toPx())
        val n = if (cuts.size == grooves.size) count else cuts.size.toFloat()
        val gap = (outer - inner) / n
        val points = pointsFor(bending, r)
        val lit = Stroke(max(1.dp.toPx(), gap * .56f), cap = StrokeCap.Round, join = StrokeJoin.Round)
        val empty = Stroke(.8.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)
        val shape = listOf(size, n, bending, label)
        if (shape != linesFor) { lines.clear(); linesFor = shape }

        fun radius(i: Int) = outer - gap * (i + .5f)
        fun line(i: Int, start: Float, turn: Float): Path {
            val steps = max(2, ceil(points * turn / TURN).toInt())
            val high = gap * edge(i, n)
            return Path().apply {
                for (j in 0..steps) {
                    val t = start + turn * j / steps
                    val q = radius(i) + bend(bending, t, i) * high
                    val x = center.x + q * cos(t)
                    val y = center.y + q * sin(t)
                    if (j == 0) moveTo(x, y) else lineTo(x, y)
                }
                if (turn == TURN) close()
            }
        }
        fun whole(i: Int, color: Color?) {
            val style = if (color == null) empty else lit
            if (points == 0) drawCircle(color ?: EMPTY, radius(i), style = style)
            else drawPath(lines.getOrPut(i) { line(i, 0f, TURN) }, color ?: EMPTY, style = style)
        }
        cuts.forEachIndexed { i, groove ->
            val t = groove.done(now)
            if (t >= 1f) { whole(i, groove.to); return@forEachIndexed }
            whole(i, groove.from)
            if (t <= 0f) return@forEachIndexed
            val start = TOP + i * .05f
            val turn = TURN * ease(t)
            val color = groove.to ?: EMPTY
            if (points == 0) {
                val q = radius(i)
                drawArc(color, start * DEGREES, turn * DEGREES, false, center - Offset(q, q), Size(q * 2, q * 2), style = if (groove.to == null) empty else lit)
            } else {
                drawPath(line(i, start, turn), color, style = if (groove.to == null) empty else lit)
            }
            if (groove.to != null) {
                // Where it is being cut: a point of light at the head of the line.
                val at = start + turn
                val q = radius(i) + bend(bending, at, i) * gap * edge(i, n)
                val glow = lerp(groove.to!!, Color.White, .8f)
                drawCircle(glow, max(1.4.dp.toPx(), gap * .42f), center + Offset(q * cos(at), q * sin(at)))
            }
        }
    }
}

private const val DEGREES = 180f / PI.toFloat()

/** Two soft beams across the vinyl, the way a record catches a lamp. */
private fun DrawScope.light(label: Float) {
    val r = size.minDimension / 2
    fun w(a: Float) = Color.White.copy(alpha = a)
    val beams = Brush.sweepGradient(
        0f to w(0f), .06f to w(.02f), .11f to w(.2f), .16f to w(.02f), .25f to w(0f),
        .5f to w(0f), .56f to w(.02f), .61f to w(.15f), .66f to w(.02f), .75f to w(0f), 1f to w(0f),
        center = center,
    )
    val inner = r * label
    val outer = r * .985f
    rotate(-143f) { drawCircle(beams, radius = (inner + outer) / 2, style = Stroke(outer - inner)) }
}
