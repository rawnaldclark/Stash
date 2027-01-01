package com.stash.core.ui.components.record

import androidx.compose.foundation.Canvas
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.dp
import kotlin.math.PI

/** Four grooves of a feel, straightened out: the picture on its tile. */
@Composable
fun GrooveMark(mood: String, modifier: Modifier = Modifier, color: Color = Color.White.copy(alpha = .88f)) {
    val waves = GrooveFeel.of(mood)
    Canvas(modifier) {
        val gap = size.height / 5.2f
        // A beat is high and narrow; the others are drawn at about their own height.
        val high = if (waves.any { it.beat }) .3f else .44f
        val slow = waves.isNotEmpty() && waves.all { it.around <= 2 }
        // A slow swell needs a whole turn to be seen; the quicker ones a stretch of it.
        val turn = if (slow) 2 * PI.toFloat() else 1.25f * PI.toFloat()
        val style = Stroke(1.6.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)
        repeat(4) { i ->
            val y = size.height / 2 + (i - 1.5f) * gap
            val path = Path()
            val steps = 96
            for (s in 0..steps) {
                val x = size.width * s / steps
                val at = turn * s / steps
                val q = y - bend(waves, at, i) * gap * high
                if (s == 0) path.moveTo(x, q) else path.lineTo(x, q)
            }
            drawPath(path, color, style = style)
        }
    }
}
