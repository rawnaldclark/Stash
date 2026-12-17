package com.stash.core.media.equalizer.dsp

import com.google.common.truth.Truth.assertThat
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.sin

/** The one limiter, behind Tuning, the equalizer and loudness ([LookAheadLimiter]), as rules. */
class LookAheadLimiterTest {

    private companion object {
        const val RATE = 44_100
        const val CEILING = LookAheadLimiter.CEILING
    }

    private fun limiter(rate: Int = RATE, channels: Int = 1) = LookAheadLimiter().apply { configure(rate, channels) }

    /** [x] through [limiter] in buffers of [buffer] frames, then its delay of silence: everything that went in comes out. */
    private fun run(limiter: LookAheadLimiter, x: FloatArray, channels: Int = 1, buffer: Int = 480): FloatArray {
        val all = x + FloatArray(limiter.delayFrames * channels)
        var at = 0
        while (at < all.size) {
            val n = minOf(buffer * channels, all.size - at)
            val block = all.copyOfRange(at, at + n)
            limiter.process(block, n / channels, channels)
            block.copyInto(all, at)
            at += n
        }
        return all
    }

    private fun db(ratio: Double) = 20 * log10(ratio)

    /** The highest point of the curve a DAC draws through [y]: sixteen points a sample, by sinc. */
    private fun truePeak(y: FloatArray, from: Int, to: Int): Double {
        var peak = 0.0
        for (i in from until to) {
            for (p in 0 until 16) {
                val t = i + p / 16.0
                var v = 0.0
                for (k in -24..24) {
                    val n = i + k
                    if (n < 0 || n >= y.size) continue
                    val d = t - n
                    val sinc = if (d == 0.0) 1.0 else sin(PI * d) / (PI * d)
                    v += y[n] * sinc * (0.5 + 0.5 * kotlin.math.cos(PI * d / 25.0))
                }
                if (abs(v) > peak) peak = abs(v)
            }
        }
        return peak
    }

    @Test fun `under the ceiling it is a delay and nothing else, bit for bit`() {
        val l = limiter()
        val x = FloatArray(RATE) { 0.88f * sin(2 * PI * 997.0 * it / RATE).toFloat() }
        val y = run(l, x)
        assertThat(l.delayFrames).isGreaterThan(0)
        for (i in x.indices) assertThat(y[i + l.delayFrames]).isEqualTo(x[i])
        for (i in 0 until l.delayFrames) assertThat(y[i]).isEqualTo(0f)
    }

    @Test fun `frames out are frames in, whatever the buffer size, and the delay is about the look-ahead`() {
        val x = FloatArray(RATE) { 1.6f * sin(2 * PI * 220.0 * it / RATE).toFloat() }
        val a = limiter().let { run(it, x, buffer = 1) }
        val b = limiter().let { run(it, x, buffer = 2_048) }
        assertThat(a.size).isEqualTo(b.size)
        for (i in a.indices) assertThat(a[i]).isEqualTo(b[i])
        val l = limiter()
        assertThat(l.delayFrames * 1000.0 / RATE).isWithin(1.0).of(LookAheadLimiter.LOOK_AHEAD_MS.toDouble())
        assertThat(limiter(rate = 192_000).delayFrames * 1000.0 / 192_000).isWithin(1.0).of(LookAheadLimiter.LOOK_AHEAD_MS.toDouble())
    }

    @Test fun `nothing comes out over the ceiling - a sudden +12 dB, with no warning`() {
        val l = limiter()
        // Quiet, then full scale times four from one sample to the next: the hardest thing to catch.
        val x = FloatArray(RATE) { if (it < RATE / 2) 0.1f * sin(2 * PI * 440.0 * it / RATE).toFloat() else 4f * sin(2 * PI * 440.0 * it / RATE).toFloat() }
        val y = run(l, x)
        for (v in y) assertThat(abs(v)).isAtMost(CEILING)
        // And it is not clipped to get there: the loud part is still a sine (its peaks are rounded, not flat).
        val loud = y.copyOfRange(RATE / 2 + RATE / 4, RATE)
        val flat = loud.count { abs(it) > CEILING * 0.999f }
        assertThat(flat.toDouble() / loud.size).isLessThan(0.10) // a clipped x4 sine would sit at the ceiling 84 % of the time
    }

    @Test fun `the gain is down before the peak arrives - a single hit is not clipped and what is before it is not stepped`() {
        val l = limiter()
        val x = FloatArray(RATE) { 0.5f }
        x[RATE / 2] = 1.927f // one sample 6 dB over the ceiling, on a steady level
        val y = run(l, x)
        val at = RATE / 2 + l.delayFrames
        assertThat(y[at]).isWithin(1e-3f).of(CEILING)
        // The steady level around it shows the gain: it glides down to the hit and back, never jumping.
        var steepest = 0f
        for (i in at - RATE / 10 until y.size - 1) {
            if (i == at || i + 1 == at) continue
            steepest = maxOf(steepest, abs(y[i + 1] - y[i]))
        }
        assertThat(steepest).isLessThan(0.5f * 0.5f / (l.delayFrames / 4)) // the whole 6 dB over a quarter of the look-ahead at the very steepest
        // And it was not yet reducing a look-ahead before the hit.
        assertThat(y[at - l.delayFrames - 8]).isEqualTo(0.5f)
    }

    @Test fun `one hit is one short dip - most of it is over in a tenth of a second, all of it in two`() {
        val l = limiter()
        val x = FloatArray(RATE * 3) { 0.5f }
        x[RATE / 2] = 1.927f
        val y = run(l, x)
        val at = RATE / 2 + l.delayFrames
        assertThat(db(y[at + RATE / 10] / 0.5)).isGreaterThan(-1.5) // of the 6 dB
        assertThat(db(y[at + RATE * 2] / 0.5)).isGreaterThan(-0.15)
    }

    @Test fun `hits that keep coming are turned down and left there - the gain between them barely moves`() {
        val l = limiter()
        // A steady level with a 4 dB-over hit every 60 ms, for two seconds.
        val x = FloatArray(RATE * 2) { 0.5f }
        var i = 0
        while (i < x.size) {
            x[i] = 1.53f
            i += RATE * 60 / 1000
        }
        val y = run(l, x)
        // In the last half second: the gain on the steady level, between the hits.
        val from = RATE * 3 / 2 + l.delayFrames
        var low = Float.MAX_VALUE
        var high = 0f
        for (k in from until RATE * 2) {
            if (x[k - l.delayFrames] != 0.5f) continue
            low = minOf(low, y[k] / 0.5f)
            high = maxOf(high, y[k] / 0.5f)
        }
        assertThat(db(high.toDouble())).isLessThan(-1.0) // it has settled under the hits
        assertThat(db(high.toDouble()) - db(low.toDouble())).isLessThan(3.0) // of 4 dB: most of each dip is gone
        for (v in y) assertThat(abs(v)).isAtMost(CEILING)
    }

    @Test fun `it looks between the samples - a tone whose samples miss its peaks is still held under the ceiling`() {
        val l = limiter()
        // A quarter of the sample rate, 45 degrees off: every sample is 0.707 of the wave's real height.
        val x = FloatArray(RATE) { 1.3f * sin(2 * PI * it / 4.0 + PI / 4).toFloat() }
        assertThat(x.maxOf { abs(it) }).isLessThan(CEILING) // by its samples alone there is nothing to limit
        val y = run(l, x)
        val settled = truePeak(y, RATE / 2, RATE / 2 + 2_000)
        assertThat(db(settled / CEILING)).isLessThan(0.5)
        assertThat(db(truePeak(x, RATE / 2, RATE / 2 + 2_000) / CEILING)).isGreaterThan(2.0) // what went in
    }

    @Test fun `stereo is turned down together - the louder channel sets the gain of both`() {
        val l = limiter(channels = 2)
        val x = FloatArray(RATE * 2)
        for (f in 0 until RATE) {
            x[2 * f] = 1.6f * sin(2 * PI * 300.0 * f / RATE).toFloat()
            x[2 * f + 1] = 0.2f
        }
        val y = run(l, x, channels = 2)
        val f = RATE / 2 + l.delayFrames
        assertThat(y[2 * f + 1]).isLessThan(0.2f * 0.7f) // the quiet side went down with the loud one (4 dB and more)
        for (v in y) assertThat(abs(v)).isAtMost(CEILING)
    }

    @Test fun `a reset empties it`() {
        val l = limiter()
        run(l, FloatArray(RATE) { 2f })
        l.reset()
        val y = FloatArray(l.delayFrames + 10) { 0.25f }
        l.process(y, y.size, 1)
        for (i in 0 until l.delayFrames) assertThat(y[i]).isEqualTo(0f)
        for (i in l.delayFrames until y.size) assertThat(y[i]).isEqualTo(0.25f)
    }

    @Test fun `something that is not a number goes in as silence`() {
        val l = limiter()
        val x = FloatArray(2_000) { 0.3f }
        x[1_000] = Float.NaN
        x[1_001] = Float.POSITIVE_INFINITY
        val y = run(l, x)
        for (v in y) assertThat(v.isFinite()).isTrue()
        assertThat(y[1_000 + l.delayFrames]).isEqualTo(0f)
    }

    @Test fun `told not to limit, it is a delay even over the ceiling - bit for bit`() {
        val l = limiter()
        val x = FloatArray(RATE) { 1.7f * sin(2 * PI * 220.0 * it / RATE).toFloat() }
        val y = x + FloatArray(l.delayFrames)
        l.process(y, y.size, 1, limit = false)
        for (i in x.indices) assertThat(y[i + l.delayFrames]).isEqualTo(x[i])
    }

    @Test fun `switched off in the middle of loud music - what went in while limiting is limited to its last frame, then it lets go and is a delay`() {
        val l = limiter()
        val x = FloatArray(RATE * 2) { 1.7f * sin(2 * PI * 220.0 * it / RATE).toFloat() }
        val switch = RATE / 2
        val y = x.copyOf()
        l.process(y, switch, 1, limit = true)
        l.process(y, x.size - switch, 1, from = switch, limit = false)
        // Every frame that went in while it was limiting comes out under the ceiling, the very last one too.
        for (i in l.delayFrames until switch + l.delayFrames) assertThat(abs(y[i])).isAtMost(CEILING)
        // Then the gain comes back, gliding (no step of more than a few hundredths of a dB a frame), in under a second...
        var steepest = 0.0
        for (i in switch + l.delayFrames + 1 until x.size) {
            if (abs(x[i - l.delayFrames]) < 0.5f || abs(x[i - 1 - l.delayFrames]) < 0.5f) continue
            steepest = maxOf(steepest, abs(db(abs(y[i] / x[i - l.delayFrames]).toDouble()) - db(abs(y[i - 1] / x[i - 1 - l.delayFrames]).toDouble())))
        }
        assertThat(steepest).isLessThan(0.1)
        // What went in not to be limited is turned down while the gain comes back, never clipped to the ceiling.
        assertThat(y.copyOfRange(switch + l.delayFrames, switch + RATE).maxOf { abs(it) }).isGreaterThan(CEILING)
        // ...and once it is back the frames are untouched.
        val back = switch + RATE
        for (i in back until x.size) assertThat(y[i]).isEqualTo(x[i - l.delayFrames])
    }

    @Test fun `hours of loud music leave no drift - quiet afterwards is exactly as it went in`() {
        val l = limiter()
        val loud = FloatArray(RATE) { 3f * sin(2 * PI * 97.0 * it / RATE).toFloat() }
        repeat(30) { l.process(loud.copyOf(), loud.size, 1) }
        val quiet = FloatArray(RATE * 14) { 0.4f }
        l.process(quiet, quiet.size, 1)
        for (i in RATE * 13 until quiet.size) assertThat(quiet[i]).isEqualTo(0.4f)
    }
}
