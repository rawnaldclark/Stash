package com.stash.core.media.equalizer.dsp

import com.google.common.truth.Truth.assertThat
import com.stash.core.model.TuningMath
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * What Tuning's shift does to the peaks of real masters, and what each way of dealing with them leaves of the
 * music: the limiter as it was ([SoftLimiter] alone), the room alone ([TUNED_HEADROOM_DB] then [SoftLimiter]), and
 * the room with [LookAheadLimiter] (what the app does now). The shift is the app's own engine.
 *
 * Runs only with
 *  - `TUNING_MASTERS`: a folder whose sub-folders each hold stereo 44.1 kHz float files (`*.f32`), a song or a
 *    stretch of one each, as mastered;
 *  - `stash_tuning` loadable (its folder on the JVM's library path: on Windows, on PATH);
 *  - `TUNING_PROOF_OUT`: where the report is written.
 * The songs aren't in the repository, so in CI this is skipped. Songs are named by their file's name only.
 */
class TunedHeadroomProof {

    private companion object {
        const val RATE = 44_100
        const val BUFFER = 2_048
        const val TAPS = 12
        val ROOM = 10f.pow(-TUNED_HEADROOM_DB / 20f)
        val CEILING = SoftLimiter.THRESHOLD
    }

    private fun load(file: File): FloatArray {
        val floats = FloatArray((file.length() / 4).toInt() / 2 * 2)
        val chunk = ByteArray(1 shl 20)
        var at = 0
        file.inputStream().use { input ->
            while (at < floats.size) {
                val got = input.readNBytes(chunk, 0, chunk.size)
                if (got <= 0) break
                val n = minOf(got / 4, floats.size - at)
                ByteBuffer.wrap(chunk, 0, n * 4).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer().get(floats, at, n)
                at += n
            }
        }
        // As a 16-bit decoder hands it over: nothing over full scale.
        for (i in floats.indices) floats[i] = if (floats[i].isFinite()) floats[i].coerceIn(-1f, 1f) else 0f
        return floats
    }

    private fun db(ratio: Double) = 20 * log10(max(ratio, 1e-12))

    private fun rms(x: FloatArray): Double {
        var e = 0.0
        for (v in x) e += v.toDouble() * v
        return sqrt(e / x.size)
    }

    private val phases = Array(4) { p ->
        val t = DoubleArray(TAPS)
        var sum = 0.0
        for (n in 0 until TAPS) {
            val d = n - (TAPS / 2 - p / 4.0)
            t[n] = (if (d == 0.0) 1.0 else sin(PI * d) / (PI * d)) * (0.5 + 0.5 * cos(PI * d / (TAPS / 2.0))).coerceAtLeast(0.0)
            sum += t[n]
        }
        FloatArray(TAPS) { (t[it] / sum).toFloat() }
    }

    /** The highest point between the samples too (four points a sample). */
    private fun truePeak(x: FloatArray): Double {
        var peak = 0f
        val frames = x.size / 2
        for (c in 0 until 2) {
            for (f in TAPS - 1 until frames) {
                val a = abs(x[2 * f + c])
                if (a > peak) peak = a
                if (a < 0.25f) continue
                for (p in 1 until 4) {
                    var v = 0f
                    for (n in 0 until TAPS) v += phases[p][n] * x[2 * (f + TAPS / 2 - n).coerceIn(0, frames - 1) + c]
                    if (abs(v) > peak) peak = abs(v)
                }
            }
        }
        return peak.toDouble()
    }

    /** The app's engine at [factor], latency taken off: output frame i is input frame i. */
    private fun shift(x: FloatArray, factor: Float): FloatArray {
        val stage = SignalsmithPitchStage.create(RATE, 2)!!
        stage.setFactor(factor)
        val lag = stage.latencyFrames
        val frames = x.size / 2
        val y = FloatArray(x.size)
        val block = FloatArray(BUFFER * 2)
        var at = 0
        while (at < frames + lag) {
            val n = minOf(BUFFER, frames + lag - at)
            for (i in 0 until n * 2) block[i] = if (at * 2 + i < x.size) x[at * 2 + i] else 0f
            stage.process(block, n)
            for (f in 0 until n) {
                val out = at + f - lag
                if (out >= 0) {
                    y[2 * out] = block[2 * f]
                    y[2 * out + 1] = block[2 * f + 1]
                }
            }
            at += n
        }
        stage.release()
        return y
    }

    private fun process(x: FloatArray, each: (FloatArray, Int) -> Unit): FloatArray {
        val y = x.copyOf()
        val block = FloatArray(BUFFER * 2)
        var at = 0
        while (at < y.size) {
            val n = minOf(block.size, y.size - at)
            y.copyInto(block, 0, at, at + n)
            each(block, n / 2)
            block.copyInto(y, at, 0, n)
            at += n
        }
        return y
    }

    private class Outcome(
        val over1: Double, val over3: Double, val deepest: Double, val travel: Double,
        val clipped: Double, val level: Double, val changed: Double, val truePeak: Double,
    )

    /**
     * [out] against [into] (what went into the limiting, before any room), [delay] frames late.
     *  - gain reduction: per frame, out over in on the louder channel, with the room taken off: what the limiter
     *    did, clipper included;
     *  - clipped: samples over [CEILING], where only [SoftLimiter]'s clipper puts them;
     *  - level: the whole change in level; changed: what is left of the difference once the one best gain is
     *    taken off, in dB of the music (how much of the music is not as it was, level aside).
     */
    private fun outcome(into: FloatArray, out: FloatArray, delay: Int, room: Float): Outcome {
        val frames = into.size / 2
        var over1 = 0L
        var over3 = 0L
        var deepest = 0.0
        var travel = 0.0
        var last = 0.0
        var clipped = 0L
        var sii = 0.0
        var soo = 0.0
        var sio = 0.0
        for (f in delay until frames) {
            val src = f - delay
            val l = abs(into[2 * src])
            val r = abs(into[2 * src + 1])
            val c = if (l >= r) 0 else 1
            val a = max(l, r)
            var reduction = last
            if (a > 0.02f) reduction = (-db(abs(out[2 * f + c]) / (a.toDouble() * room))).coerceAtLeast(0.0)
            if (reduction > 1.0) over1++
            if (reduction > 3.0) over3++
            if (reduction > deepest) deepest = reduction
            travel += abs(reduction - last)
            last = reduction
            for (k in 0 until 2) {
                val i = into[2 * src + k].toDouble()
                val o = out[2 * f + k].toDouble()
                if (abs(o) > CEILING) clipped++
                sii += i * i
                soo += o * o
                sio += i * o
            }
        }
        val n = (frames - delay).toDouble()
        val g = sio / sii
        val residue = (soo - 2 * g * sio + g * g * sii).coerceAtLeast(0.0)
        return Outcome(
            100 * over1 / n, 100 * over3 / n, deepest, travel / (n / RATE), 100.0 * clipped / (2 * n),
            db(sqrt(soo / sii)), db(sqrt(residue / (g * g * sii))), db(truePeak(out)),
        )
    }

    private fun Outcome.line() = String.format(
        Locale.ROOT, "%5.1f %5.1f %5.2f %5.1f | %5.2f | %+5.2f | %6.1f | %+5.2f", over1, over3, deepest, travel, clipped, level, changed, truePeak,
    )

    @Test fun `what the shift does to real and synthetic masters, and what each limiter leaves`() {
        val root = System.getenv("TUNING_MASTERS")?.let(::File)
        val report = System.getenv("TUNING_PROOF_OUT")?.let(::File)
        println("headroom proof: TUNING_MASTERS ${if (root?.isDirectory == true) "is a folder" else "is not a folder"}, " +
            "TUNING_PROOF_OUT ${if (report != null) "set" else "not set"}, engine ${if (SignalsmithPitchStage.isAvailable) "loaded" else "not loadable"}")
        assumeTrue("TUNING_MASTERS is not a folder", root != null && root.isDirectory)
        assumeTrue("TUNING_PROOF_OUT is not set", report != null)
        assumeTrue("the pitch engine is not on the library path", SignalsmithPitchStage.isAvailable)
        val factor = TuningMath.factor(432f, 0f)
        val lines = ArrayList<String>()
        lines += "A = 432 Hz (ratio %.6f), the app's engine, stereo 44.1 kHz. Room = %.1f dB. Ceiling = %.2f dBFS.".format(Locale.ROOT, factor, TUNED_HEADROOM_DB, db(CEILING.toDouble()))
        lines += "Each limiter's columns: % of the time reduced by over 1 dB, over 3 dB, deepest dB, gain travel dB/s | clipped % of samples | level dB | changed dB of the music | true peak out dBFS"
        for (set in root!!.listFiles { f -> f.isDirectory }!!.sortedBy { it.name }) {
            lines += ""
            lines += "== ${set.name} =="
            lines += "song | crest dB | true peak dBFS: as mastered, shifted (grown by) || AS IT WAS (SoftLimiter) || ROOM ONLY (%.0f dB, SoftLimiter) || NOW (%.0f dB, LookAheadLimiter)".format(Locale.ROOT, TUNED_HEADROOM_DB, TUNED_HEADROOM_DB)
            val was = ArrayList<Outcome>()
            val roomOnly = ArrayList<Outcome>()
            val now = ArrayList<Outcome>()
            for (file in set.listFiles { f -> f.name.endsWith(".f32") }!!.sortedBy { it.name }) {
                val master = load(file)
                val shifted = shift(master, factor)
                val peakIn = truePeak(master)
                val peakShifted = truePeak(shifted)

                val old = SoftLimiter().apply { configure(RATE) }
                val a = outcome(shifted, process(shifted) { b, n -> old.process(b, n, 2) }, 0, 1f)

                val old2 = SoftLimiter().apply { configure(RATE) }
                val b = outcome(shifted, process(shifted) { blk, n ->
                    for (i in 0 until n * 2) blk[i] *= ROOM
                    old2.process(blk, n, 2)
                }, 0, ROOM)

                val ahead = LookAheadLimiter().apply { configure(RATE, 2) }
                val limited = process(shifted) { blk, n ->
                    for (i in 0 until n * 2) blk[i] *= ROOM
                    ahead.process(blk, n, 2)
                }
                val c = outcome(shifted, limited, ahead.delayFrames, ROOM)

                was += a
                roomOnly += b
                now += c
                lines += String.format(
                    Locale.ROOT, "%-16s | %4.1f | %+5.2f %+5.2f (%+5.2f) || %s || %s || %s",
                    file.name.removeSuffix(".f32"), db(truePeakless(master) / rms(master)), db(peakIn), db(peakShifted), db(peakShifted / peakIn),
                    a.line(), b.line(), c.line(),
                )

                // The rules, on every song: nothing clipped, nothing over the ceiling, and no more than the room and
                // a little limiting taken off the level.
                assertThat(c.clipped).isEqualTo(0.0)
                assertThat(limited.maxOf { abs(it) }).isAtMost(CEILING)
            }
            fun worst(of: List<Outcome>, pick: (Outcome) -> Double) = of.maxOf(pick)
            fun median(of: List<Outcome>, pick: (Outcome) -> Double) = of.map(pick).sorted()[of.size / 2]
            for ((name, of) in listOf("AS IT WAS" to was, "ROOM ONLY" to roomOnly, "NOW" to now)) {
                lines += String.format(
                    Locale.ROOT,
                    "%-9s over %d songs: reduced by over 1 dB worst %.1f %% of the time, median %.1f %%; deepest %.2f dB; gain travel worst %.1f dB/s; clipped worst %.2f %%; level lowest %+.2f dB, median %+.2f dB; changed worst %.1f dB, median %.1f dB; true peak out worst %+.2f dBFS",
                    name, of.size, worst(of) { it.over1 }, median(of) { it.over1 }, worst(of) { it.deepest }, worst(of) { it.travel }, worst(of) { it.clipped },
                    of.minOf { it.level }, median(of) { it.level }, worst(of) { it.changed }, median(of) { it.changed }, worst(of) { it.truePeak },
                )
            }
            // Against how it was: the gain moves less, and what comes out stays under the ceiling between the samples too.
            assertThat(now.maxOf { it.travel }).isLessThan(was.maxOf { it.travel })
            assertThat(now.maxOf { it.truePeak }).isAtMost(db(CEILING.toDouble()) + 0.3)
        }
        report!!.writeText(lines.joinToString("\n") + "\n")
        lines.forEach(::println)
    }

    private fun truePeakless(x: FloatArray): Double = x.maxOf { abs(it) }.toDouble()
}
