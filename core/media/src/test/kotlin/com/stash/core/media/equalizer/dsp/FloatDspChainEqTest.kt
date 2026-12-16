package com.stash.core.media.equalizer.dsp

import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import com.stash.core.media.equalizer.EqMath
import com.stash.core.media.equalizer.EqState
import com.stash.core.media.equalizer.LoudnessState
import com.stash.core.media.equalizer.PresetCatalog
import com.stash.core.media.equalizer.plansOf
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

/**
 * The equalizer of phase 1 as the listener meets it: boosts that never distort (the room in front of the curve, the
 * limiter idle behind it), moves that never click (a dragged slider, a preset, the EQ switched on and off), a delay
 * that only a setting moves (never a song joining the next), nothing searched or allocated on the playback thread,
 * and with the EQ and loudness off, nothing in the path at all.
 */
class FloatDspChainEqTest {

    private companion object {
        const val RATE = 48_000
        const val BUFFER = 480 // 10 ms: what the output stage hands over at a time

        /** The most high-passed residual a move may leave under a 0.25 tone ([clickResidual] says why this). */
        const val CLICK_FREE = 3e-5
        val BASS_PRESET: FloatArray = PresetCatalog.byId("bass")!!.gainsDb
    }

    private var eq = EqState()
    private var loudness = LoudnessState(enabled = true, currentTrackGainDb = 0f)

    private fun chain(channels: Int = 2) = FloatDspChain(plansOf { eq }, { loudness }).apply { configure(RATE, channels) }

    /**
     * Runs interleaved [x] through in [BUFFER]-frame buffers; [before] is called ahead of each with its first frame,
     * to move a setting as the listener would (the chain reads the settings once a buffer).
     */
    private fun FloatDspChain.run(x: FloatArray, channels: Int = 2, before: (Int) -> Unit = {}): FloatArray {
        val y = x.copyOf()
        var frame = 0
        val total = x.size / channels
        while (frame < total) {
            before(frame)
            val n = minOf(BUFFER, total - frame)
            val block = y.copyOfRange(frame * channels, (frame + n) * channels)
            process(block, n)
            block.copyInto(y, frame * channels)
            frame += n
        }
        return y
    }

    /** A stereo sine, both channels alike; faded in over [fadeMs] as music is (a full-scale step is a click itself). */
    private fun sine(hz: Double, seconds: Double, amplitude: Float, fadeMs: Int = 0, phase: Double = 0.0): FloatArray {
        val frames = (RATE * seconds).toInt()
        val fade = RATE * fadeMs / 1000
        return FloatArray(frames * 2) {
            val f = it / 2
            val env = if (f < fade) 0.5 * (1 - cos(PI * f / fade)) else 1.0
            (amplitude * env * sin(2 * PI * hz * f / RATE + phase)).toFloat()
        }
    }

    private fun left(y: FloatArray) = FloatArray(y.size / 2) { y[it * 2] }

    /**
     * The 4 kHz high-pass residual of [GuardStageTest]: of a 100 Hz tone, nothing; of a click or a zipper, plenty.
     * Measured on eq-calc's models, a 0.25 tone, a move landing on the tone's worst phase: a 6 dB pre-gain move over
     * 30 ms in a straight line 5.9e-5, eased (as EqStage moves) 7.7e-6; a drag of 50 steps 3.7e-5 straight, 1.2e-5
     * eased; the limiter's delay crossfaded in (equal power, eased, 15 ms) 5.1e-6. Clicks: coefficients changed once a
     * buffer, as the old chain did, 2.4e-4; the delay put in at once 1.6e-3. [CLICK_FREE] sits between what EqStage
     * does and a straight line.
     */
    private fun clickResidual(y: FloatArray, from: Int = 200): Double {
        fun hp(x: DoubleArray, q: Double): DoubleArray {
            val w0 = 2 * PI * 4_000.0 / RATE
            val c = cos(w0)
            val al = sin(w0) / (2 * q)
            val a0 = 1 + al
            val b0 = (1 + c) / 2 / a0; val b1 = -(1 + c) / a0; val b2 = (1 + c) / 2 / a0
            val a1 = -2 * c / a0; val a2 = (1 - al) / a0
            var s1 = 0.0; var s2 = 0.0
            return DoubleArray(x.size) { n ->
                val v = b0 * x[n] + s1
                s1 = b1 * x[n] - a1 * v + s2
                s2 = b2 * x[n] - a2 * v
                v
            }
        }
        val r = hp(hp(DoubleArray(y.size) { y[it].toDouble() }, 0.5412), 1.3066)
        var worst = 0.0
        for (i in from until r.size) worst = maxOf(worst, abs(r[i]))
        return worst
    }

    // ── Boosts never distort ─────────────────────────────────────────────────────────────────────────────────────

    @Test fun `the Bass preset and the bass at its top, on a full-scale 60 Hz sine - never above the source, the limiter idle`() {
        for ((name, settings) in listOf(
            "Bass Boost preset" to EqState(enabled = true, presetId = "bass", gainsDb = BASS_PRESET),
            "bass slider at its top" to EqState(enabled = true, bassBoostDb = 15f),
            "both" to EqState(enabled = true, gainsDb = BASS_PRESET, bassBoostDb = 15f),
        )) {
            eq = settings
            val c = chain()
            val x = sine(60.0, seconds = 2.0, amplitude = 1f, fadeMs = 50)
            val y = c.run(x)
            val peak = y.maxOf { abs(it) }
            assertWithMessage(name).that(peak).isAtMost(x.maxOf { abs(it) })
            assertWithMessage(name).that(peak).isAtMost(LookAheadLimiter.CEILING) // the room alone kept it under
            assertWithMessage(name).that(c.limitedFrames).isEqualTo(0L)
            assertWithMessage(name).that(c.preGainDb).isWithin(1e-9).of(-EqMath.autoRoomDb(settings))
        }
    }

    @Test fun `a preamp the listener set by hand counts once - the larger cut of it and the room plays`() {
        eq = EqState(enabled = true, gainsDb = BASS_PRESET, preampDb = -3f)
        assertThat(chain().preGainDb).isWithin(1e-9).of(-EqMath.autoRoomDb(eq)) // 6.2 dB of room covers the 3
        eq = eq.copy(preampDb = -9f)
        assertThat(chain().preGainDb).isWithin(1e-9).of(-9.0)
        eq = eq.copy(preampDb = 6f) // up would only bring the clipping back: never applied
        assertThat(chain().preGainDb).isWithin(1e-9).of(-EqMath.autoRoomDb(eq))
    }

    @Test fun `every change between presets, on a full-scale sine - the pre-gain moves first, so nothing ever goes over`() {
        // Where the order matters: a boost that rose before the room was made would push the sine over, and the
        // limiter would have to act. Flat, Bass Boost, its bass at the top, Treble Boost, off, and back.
        val treble = PresetCatalog.byId("treble")!!.gainsDb
        val steps = listOf(
            EqState(enabled = true),
            EqState(enabled = true, gainsDb = BASS_PRESET),
            EqState(enabled = true, gainsDb = BASS_PRESET, bassBoostDb = 15f),
            EqState(enabled = true, gainsDb = treble),
            EqState(enabled = true, gainsDb = BASS_PRESET, bassBoostDb = 15f),
            EqState(),
            EqState(enabled = true, gainsDb = floatArrayOf(12f, 12f, 12f, 12f, 12f), bassBoostDb = 15f),
        )
        eq = steps.first()
        val c = chain()
        // Tones boosted by every step but held at least 0.85 dB under the ceiling by the room once settled (a tone at
        // a curve's very peak plays at −1 dBFS, a hair over the limiter's 0.891: that is the 60 Hz test above). At
        // −1.4 dBFS, so the steps with nothing raised (flat, off) are under the ceiling as they come: what the limiter
        // sees over it can only be a boost that came before its room.
        for (hz in doubleArrayOf(40.0, 230.0, 3_600.0)) {
            val x = sine(hz, seconds = steps.size * 0.25, amplitude = 0.85f, fadeMs = 50)
            eq = steps.first()
            c.reset()
            val y = c.run(x) { frame -> eq = steps[minOf(frame / (RATE / 4), steps.size - 1)] }
            assertWithMessage("$hz Hz").that(y.maxOf { abs(it) }).isAtMost(LookAheadLimiter.CEILING)
        }
        assertThat(c.limitedFrames).isEqualTo(0L)
    }

    // ── Moves never click ────────────────────────────────────────────────────────────────────────────────────────

    @Test fun `a slider dragged 0 to +12 dB under a tone - no click, no zipper, and the band follows the finger`() {
        // 97 Hz: the 10 ms steps land at every phase of the tone, its worst included.
        for (hz in doubleArrayOf(97.0, 103.0)) drag(hz)
    }

    private fun drag(hz: Double) {
        eq = EqState(enabled = true)
        val c = chain()
        val amplitude = 0.25f
        val x = sine(hz, seconds = 1.0, amplitude = amplitude)
        val dragFrom = RATE / 10
        val steps = 50 // 0.24 dB a buffer: 12 dB in half a second
        var trailed = 0.0
        val y = c.run(x) { frame ->
            val step = if (frame < dragFrom) 0 else ((frame - dragFrom) / BUFFER + 1).coerceAtMost(steps)
            eq = EqState(enabled = true, gainsDb = floatArrayOf(step * 0.24f, 0f, 0f, 0f, 0f))
            // How far the room (the band's dB it covers: −pre-gain − 1) is behind the finger as this buffer starts.
            if (step in 10..steps) trailed = maxOf(trailed, step * 0.24 - (-c.preGainDb - 1))
        }
        val l = left(y)
        // No sample-to-sample step bigger than the tone's own (amplitude × ω, the steepest the sine moves), allowing
        // for the level the room and the band move through.
        val steepest = amplitude * 2 * PI * hz / RATE
        for (i in 1 until l.size) assertWithMessage("$hz Hz frame $i").that(abs(l[i] - l[i - 1]).toDouble()).isAtMost(steepest * 1.05)
        // Nothing broadband: the high-passed residual stays where an eased glide leaves it. (From 50 ms in: the tone
        // starts at once, and with loudness on the limiter's delay is in from the first frame, so it starts there.)
        val residual = clickResidual(l, from = RATE / 20)
        assertWithMessage("$hz Hz: high-passed residual $residual").that(residual).isLessThan(CLICK_FREE)
        // The room followed the finger: no further behind than the step just asked and the move in flight (the
        // model: the band itself within 0.48 dB). Restarting the order at each step, it fell 12 dB behind.
        assertWithMessage("$hz Hz: trailed by $trailed dB").that(trailed).isAtMost(0.75)
        assertThat(c.preGainDb).isWithin(1e-9).of(-13.0) // and it is all there once the finger stops
    }

    @Test fun `the EQ switched on and off under a playing song - no click either way, and off, it leaves the path`() {
        // The moves land on the tone at a zero, a peak, and between.
        for (phase in doubleArrayOf(0.0, PI / 4, PI / 2, 3 * PI / 4)) onAndOff(phase)
    }

    private fun onAndOff(phase: Double) {
        eq = EqState()
        loudness = LoudnessState(enabled = false) // the EQ alone: its limiter fades in and out with it
        val c = chain()
        val x = sine(100.0, seconds = 9.0, amplitude = 0.25f, phase = phase)
        val on = RATE // a second in
        val off = 4 * RATE
        val y = c.run(x) { frame ->
            eq = if (frame in on until off) EqState(enabled = true, gainsDb = BASS_PRESET) else EqState()
        }
        val residual = clickResidual(left(y))
        assertWithMessage("phase $phase: high-passed residual $residual").that(residual).isLessThan(CLICK_FREE)
        // Off for a few seconds: the room has come back up, the filters have rung out, the limiter's delay has faded
        // out. Nothing is in the path, and what goes through is the input, bit for bit.
        assertThat(c.isActive()).isFalse()
        assertThat(c.latencyFrames).isEqualTo(0)
        val tail = sine(440.0, seconds = 0.5, amplitude = 0.7f)
        assertThat(c.run(tail)).isEqualTo(tail)
    }

    // ── Off is off ───────────────────────────────────────────────────────────────────────────────────────────────

    @Test fun `with the EQ off, the bass off and loudness off, nothing is in the path - bit for bit`() {
        val x = sine(60.0, seconds = 1.0, amplitude = 1f)
        for ((name, settings) in listOf(
            "off" to (EqState() to LoudnessState(enabled = false)),
            "off, with a curve set" to (EqState(enabled = false, gainsDb = BASS_PRESET, bassBoostDb = 15f) to LoudnessState(enabled = false)),
            "on but flat, a positive preamp saved" to (EqState(enabled = true, preampDb = 6f) to LoudnessState(enabled = false, currentTrackGainDb = 4f)),
        )) {
            eq = settings.first
            loudness = settings.second
            val c = chain()
            assertWithMessage(name).that(c.isActive()).isFalse() // the output stage never calls process
            val y = c.run(x) // and were it called, it would change nothing
            assertWithMessage(name).that(y).isEqualTo(x)
            assertWithMessage(name).that(c.latencyFrames).isEqualTo(0)
        }
    }

    @Test fun `a preamp cut alone brings no limiter and no delay`() {
        eq = EqState(enabled = true, preampDb = -4f)
        loudness = LoudnessState(enabled = false)
        val c = chain()
        val x = FloatArray(2 * 2_000).also { it[200] = 0.5f; it[201] = 0.5f }
        val y = c.run(x)
        assertThat(c.latencyFrames).isEqualTo(0)
        assertThat(y.indexOfFirst { it != 0f }).isEqualTo(200) // the same frame
    }

    @Test fun `loudness on as a setting brings the delay from the stream's first frame - a song it leaves at 0 dB is delayed, not touched`() {
        loudness = LoudnessState(enabled = true, currentTrackGainDb = 0f)
        val c = chain()
        assertThat(c.isActive()).isTrue() // the output stage runs it from the first frame: nothing to fade in later
        val x = sine(1_000.0, seconds = 0.5, amplitude = 1f)
        val y = c.run(x)
        val lag = c.latencyFrames
        assertThat(lag).isGreaterThan(0)
        for (i in 0 until x.size - 2 * lag) assertThat(y[i + 2 * lag]).isEqualTo(x[i]) // over −1 dBFS and not limited
    }

    // ── Only a setting moves the delay ───────────────────────────────────────────────────────────────────────────

    @Test fun `a gapless join from a loud song to a quiet one loudness lifts never moves the delay`() {
        val loud = LoudnessState(enabled = true, currentTrackGainDb = -6f)
        val quiet = LoudnessState(enabled = true, currentTrackGainDb = 6f)
        loudness = loud
        val c = chain()
        val x = sine(440.0, seconds = 2.0, amplitude = 0.2f)
        val join = RATE // the next song's first frame: the player hands this stream its gain from here
        val latencies = ArrayList<Int>()
        val y = c.run(x) { frame ->
            if (frame > 0) latencies += c.latencyFrames
            loudness = if (frame < join) loud else quiet
        }
        val lag = c.latencyFrames
        assertThat(lag).isGreaterThan(0)
        assertThat(latencies.distinct()).containsExactly(lag) // every buffer, the join's included
        // The loud song turned down, the quiet one lifted (after loudness's own 15 ms ramp), both exactly the delay late.
        val down = FloatDspChain.dbToLinear(-6f)
        val up = FloatDspChain.dbToLinear(6f)
        val ramp = RATE * GainRamp.RAMP_MS / 1000
        val l = left(y)
        val xl = left(x)
        for (i in lag until join) assertWithMessage("frame $i").that(l[i]).isEqualTo(xl[i - lag] * down)
        for (i in join + ramp + lag until l.size) assertWithMessage("frame $i").that(l[i]).isEqualTo(xl[i - lag] * up)
        assertThat(c.limitedFrames).isEqualTo(0L)
    }

    @Test fun `with loudness off a join never adds a delay - whatever the next song's gain`() {
        val x = sine(440.0, seconds = 2.0, amplitude = 0.2f)
        val join = RATE
        for ((name, settings) in listOf("nothing on" to EqState(), "a preamp cut on" to EqState(enabled = true, preampDb = -3f))) {
            eq = settings
            loudness = LoudnessState(enabled = false, currentTrackGainDb = -6f)
            val c = chain()
            val latencies = ArrayList<Int>()
            val active = ArrayList<Boolean>()
            val y = c.run(x) { frame ->
                loudness = LoudnessState(enabled = false, currentTrackGainDb = if (frame < join) -6f else 6f)
                latencies += c.latencyFrames
                active += c.isActive()
            }
            assertWithMessage(name).that(latencies.distinct()).containsExactly(0)
            assertWithMessage(name).that(active.distinct()).containsExactly(settings.enabled)
            val g = if (settings.enabled) FloatDspChain.dbToLinear(-3f) else 1f
            for (i in x.indices) assertWithMessage("$name, sample $i").that(y[i]).isWithin(1e-6f).of(x[i] * g)
        }
    }

    // ── Nothing searched, nothing allocated on the playback thread ─────────────────────────────────────────────

    @Test fun `taking changes, the playback thread searches no curve and allocates nothing`() {
        // In a JVM of its own (ChainAllocationCheck says why); the same java, the tests' classpath, in an argument
        // file (a classpath this long is over what a Windows command line takes; forward slashes: in an argument
        // file a backslash is an escape).
        val java = File(System.getProperty("java.home"), "bin/java").path
        val args = File.createTempFile("chain-allocation", ".args").apply { deleteOnExit() }
        args.writeText("-cp\n\"" + System.getProperty("java.class.path").replace('\\', '/') + "\"\n" + ChainAllocationCheck::class.java.name + "\n")
        val child = ProcessBuilder(java, "@" + args.path).redirectErrorStream(true).start()
        val output = child.inputStream.bufferedReader().readText()
        assertWithMessage(output).that(child.waitFor()).isEqualTo(0)
        assumeTrue("this JVM does not count a thread's allocations", !output.contains("UNSUPPORTED"))
        val result = Regex("ALLOCATED=(-?\\d+) SEARCHES=(\\d+) CHANGES=(\\d+)").find(output)
        assertWithMessage(output).that(result).isNotNull()
        val (allocated, searches, changes) = result!!.destructured
        assertWithMessage("bytes allocated taking $changes changes").that(allocated.toLong()).isEqualTo(0L)
        assertWithMessage("curves searched taking $changes changes").that(searches.toLong()).isEqualTo(0L)
    }

    @Test fun `loudness lifting a song brings the limiter, as a net - it stays idle under the true-peak cap`() {
        loudness = LoudnessState(enabled = true, currentTrackGainDb = 4f)
        val c = chain()
        val x = sine(1_000.0, seconds = 1.0, amplitude = 0.5f) // 4 dB up: 0.79, under the ceiling
        val y = c.run(x)
        assertThat(c.latencyFrames).isGreaterThan(0)
        assertThat(c.limitedFrames).isEqualTo(0L)
        assertThat(y.maxOf { abs(it) }).isWithin(0.01f).of(0.5f * FloatDspChain.dbToLinear(4f))
    }
}
