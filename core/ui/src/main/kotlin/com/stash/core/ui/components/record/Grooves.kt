package com.stash.core.ui.components.record

import androidx.compose.runtime.Immutable
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.pow
import kotlin.math.sin

/**
 * One wave round a record: [around] bends in a turn, each [height] grooves high, [drift] radians further along from one
 * groove to the next (what makes a whole record swell or swirl instead of every groove bending alike). A [beat] is a short
 * rise and a long flat, a pulse; the others are plain sines.
 */
@Immutable
data class GrooveWave(val around: Int, val height: Float, val drift: Float, val beat: Boolean = false)

/**
 * How a feel bends the grooves of a mix's record. Keys are core:data's mood keys (`MoodTagMap`), which core:ui can't see; one it
 * doesn't know, or none, leaves the grooves round. Focus is round on purpose.
 */
object GrooveFeel {
    private val waves: Map<String, List<GrooveWave>> = mapOf(
        "focus" to emptyList(),
        "chill" to listOf(GrooveWave(3, 1.7f, .10f), GrooveWave(5, .55f, -.07f)),
        "energetic" to listOf(GrooveWave(26, .85f, .42f)),
        "party" to listOf(GrooveWave(9, 1.15f, .22f), GrooveWave(18, .4f, .1f)),
        "melancholy" to listOf(GrooveWave(1, 2.4f, .13f), GrooveWave(2, .8f, -.1f)),
        "romantic" to listOf(GrooveWave(2, 1.6f, .12f), GrooveWave(4, .75f, .05f)),
        "drive" to listOf(GrooveWave(7, .85f, .45f)),
        "workout" to listOf(GrooveWave(6, 3.4f, 0f, beat = true)),
        "sleep" to listOf(GrooveWave(2, .55f, .02f)),
    )

    /** The waves of the feel picked last ([moods] in the order they were picked). */
    fun of(moods: Collection<String>): List<GrooveWave> = moods.lastOrNull()?.let { waves[it] }.orEmpty()

    fun of(mood: String): List<GrooveWave> = waves[mood].orEmpty()
}

/** How far groove [index] is off its circle at [angle] (radians), in grooves. */
internal fun bend(waves: List<GrooveWave>, angle: Float, index: Int): Float {
    var sum = 0f
    for (w in waves) {
        val at = w.around * angle + index * w.drift
        sum += w.height * when {
            w.beat -> pulse(at)
            // A quick ripple comes and goes round the record, so it reads as music and not as a saw.
            w.around > 6 -> sin(at) * (.35f + .65f * abs(sin(1.5f * angle + index * .11f)))
            else -> sin(at)
        }
    }
    return sum
}

/** A narrow rise with a small dip after it, once a turn of [at]. */
private fun pulse(at: Float): Float {
    val s = sin(at)
    return if (s > 0) s.pow(7) else -.22f * abs(sin(at)).pow(7)
}

/** The outermost and innermost grooves stay nearly round, so a bent one never leaves the record or runs into the label. */
internal fun edge(index: Int, count: Float): Float = sin(PI.toFloat() * ((index + .6f) / count).coerceIn(0f, 1f)).coerceAtLeast(0f).pow(.55f)

/** Points a groove needs to look smooth: enough for its quickest wave, none for a round one (drawn as a circle). */
internal fun pointsFor(waves: List<GrooveWave>, radiusPx: Float): Int {
    if (waves.isEmpty()) return 0
    val quickest = waves.maxOf { if (it.beat) it.around * 3 else it.around }
    val wanted = (quickest * 12).coerceIn(64, 320)
    return wanted.coerceAtMost((radiusPx * 2).toInt().coerceAtLeast(48))
}

/**
 * The grooves a record of this size can show apart, when it is small: at most one every [minGapPx], picked evenly, so a
 * picture on Home keeps its bands of color instead of turning into a grey disc.
 */
internal fun <T> fitGrooves(grooves: List<T>, spanPx: Float, minGapPx: Float): List<T> {
    val room = (spanPx / minGapPx).toInt().coerceAtLeast(6)
    if (grooves.size <= room) return grooves
    return List(room) { grooves[(it * grooves.size) / room] }
}
