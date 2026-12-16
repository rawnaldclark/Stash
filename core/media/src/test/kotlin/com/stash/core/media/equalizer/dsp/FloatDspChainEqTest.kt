package com.stash.core.media.equalizer.dsp

import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import com.stash.core.media.equalizer.EqLooks
import com.stash.core.media.equalizer.EqMath
import com.stash.core.media.equalizer.EqPlan
import com.stash.core.media.equalizer.EqState
import com.stash.core.media.equalizer.LoudnessState
import com.stash.core.media.equalizer.plansOf
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

/**
 * The equalizer as the listener meets it: boosts that never distort (the room in front of the curve, the limiter
 * idle behind it), moves that never click (a dragged band, a look, "Hold to compare", the EQ switched on and off), a delay
 * that only a setting moves (never a song joining the next), nothing searched or allocated on the playback thread,
 * and with the EQ and loudness off, nothing in the path at all.
 */
class FloatDspChainEqTest {

    private companion object {
        const val RATE = 48_000
        const val BUFFER = 480 // 10 ms: what the output stage hands over at a time

        /** The most high-passed residual a move may leave under a 0.25 tone ([clickResidual] says why this). */
        const val CLICK_FREE = 3e-5
        val BASS_LOOK: List<Double> = EqLooks.builtIn("bass")!!.bands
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

    @Test fun `the Bass look, Bass at its top and everything at the top, on a full-scale sine - never above the source, the limiter idle`() {
        for ((name, settings) in listOf(
            "the Bass look" to EqState(on = true, bands = BASS_LOOK, look = "bass"),
            "Bass at its top" to EqState(on = true, bass = 6.0),
            "both" to EqState(on = true, bands = BASS_LOOK, bass = 6.0, look = "bass"),
            "everything at the top" to EqState(on = true, bands = List(10) { 12.0 }, bass = 6.0, treble = 6.0, look = null),
        )) for (hz in doubleArrayOf(60.0, 10_000.0)) {
            eq = settings
            val c = chain()
            val x = sine(hz, seconds = 2.0, amplitude = 1f, fadeMs = 50)
            val y = c.run(x)
            val peak = y.maxOf { abs(it) }
            assertWithMessage("$name at $hz Hz").that(peak).isAtMost(x.maxOf { abs(it) })
            assertWithMessage("$name at $hz Hz").that(peak).isAtMost(LookAheadLimiter.CEILING) // the room alone kept it under
            assertWithMessage("$name at $hz Hz").that(c.limitedFrames).isEqualTo(0L)
            assertWithMessage("$name at $hz Hz").that(c.preGainDb).isWithin(1e-9).of(-EqMath.autoRoomDb(settings))
        }
    }

    @Test fun `every change between looks, on a full-scale sine - the pre-gain moves first, so nothing ever goes over`() {
        // Where the order matters: a boost that rose before the room was made would push the sine over, and the
        // limiter would have to act. Flat, the Bass look, Bass at the top, Bright with Treble up, off, everything up.
        val steps = listOf(
            EqState(on = true),
            EqState(on = true, bands = BASS_LOOK),
            EqState(on = true, bands = BASS_LOOK, bass = 6.0),
            EqState(on = true, bands = EqLooks.builtIn("bright")!!.bands, treble = 6.0),
            EqState(on = true, bands = BASS_LOOK, bass = 6.0),
            EqState(),
            EqState(on = true, bands = List(10) { 12.0 }, bass = 6.0, treble = 6.0),
            EqState(on = true, bands = EqLooks.builtIn("vocal")!!.bands, treble = -6.0),
        )
        eq = steps.first()
        val c = chain()
        // Tones boosted by every step but held at least 0.85 dB under the ceiling by the room once settled (a tone at
        // a curve's very peak plays at −1 dBFS, a hair over the limiter's 0.891: that is the test above). At
        // −1.4 dBFS, so the steps with nothing raised (flat, off) are under the ceiling as they come: what the limiter
        // sees over it can only be a boost that came before its room.
        for (hz in doubleArrayOf(40.0, 230.0, 2_000.0, 9_000.0)) {
            val x = sine(hz, seconds = steps.size * 0.25, amplitude = 0.85f, fadeMs = 50)
            eq = steps.first()
            c.reset()
            val y = c.run(x) { frame -> eq = steps[minOf(frame / (RATE / 4), steps.size - 1)] }
            assertWithMessage("$hz Hz").that(y.maxOf { abs(it) }).isAtMost(LookAheadLimiter.CEILING)
        }
        assertThat(c.limitedFrames).isEqualTo(0L)
    }

    // ── Hold to compare ──────────────────────────────────────────────────────────────────────────────────────────

    @Test fun `held to compare, the song plays flat at the curve's loudness - no click either way, the delay never moves`() {
        val settings = EqState(on = true, bands = BASS_LOOK, treble = 2.0)
        loudness = LoudnessState(enabled = false)
        var held = false
        val c = FloatDspChain(comparePlans({ settings }, { held }), { loudness }).apply { configure(RATE, 2) }
        val hold = RATE
        val release = 3 * RATE
        val latencies = ArrayList<Int>()
        // 100 Hz, as clickResidual is measured on, where the Bass look lifts most: the filters move under the tone.
        val x = sine(100.0, seconds = 4.0, amplitude = 0.25f)
        var heldPreGain = Double.NaN
        val y = c.run(x) { frame ->
            if (frame > 0) latencies += c.latencyFrames
            if (frame == release - BUFFER) heldPreGain = c.preGainDb
            held = frame in hold until release
        }
        val level = EqMath.compareLevelDb(settings)
        assertThat(heldPreGain).isWithin(1e-9).of(level)
        assertThat(c.preGainDb).isWithin(1e-9).of(-EqMath.autoRoomDb(settings))
        assertThat(latencies.distinct()).hasSize(1)
        // From 50 ms in: the EQ is on from the first frame, so the limiter's delay is in from the start, and the tone
        // starts at once behind it.
        val residual = clickResidual(left(y), from = RATE / 20)
        assertWithMessage("high-passed residual $residual").that(residual).isLessThan(CLICK_FREE)
        // Settled while held: the input, flat, at the compare level, the delay late.
        val lag = c.latencyFrames
        val g = FloatDspChain.dbToLinear(level.toFloat())
        val l = left(y)
        val xl = left(x)
        for (i in hold + RATE / 2 until release - BUFFER) {
            assertWithMessage("frame $i").that(l[i + lag]).isWithin(2e-6f).of(xl[i] * g)
        }
    }

    /** As [plansOf], with "Hold to compare" held or not: each change worked out once, as EqController does. */
    private fun comparePlans(state: () -> EqState, held: () -> Boolean): () -> EqPlan {
        var last: Pair<EqState, Boolean>? = null
        var plan = EqPlan.OFF
        return {
            val now = state() to held()
            if (now != last) {
                last = now
                plan = EqPlan.of(now.first, comparing = now.second)
            }
            plan
        }
    }

    // ── Moves never click ────────────────────────────────────────────────────────────────────────────────────────

    @Test fun `a band dragged 0 to +12 dB under a tone - no click, no zipper, and the room follows the finger`() {
        // 97 Hz: the 10 ms steps land at every phase of the tone, its worst included.
        for (hz in doubleArrayOf(97.0, 103.0)) drag(hz)
    }

    private fun drag(hz: Double) {
        eq = EqState(on = true)
        val c = chain()
        val amplitude = 0.25f
        val x = sine(hz, seconds = 1.0, amplitude = amplitude)
        val dragFrom = RATE / 10
        val steps = 50 // 0.24 dB a buffer: 12 dB in half a second
        var trailed = 0.0
        val y = c.run(x) { frame ->
            val step = if (frame < dragFrom) 0 else ((frame - dragFrom) / BUFFER + 1).coerceAtMost(steps)
            eq = EqState(on = true, bands = listOf(0.0, step * 0.24) + List(8) { 0.0 })
            // How far the room is behind the one the finger asks for, as this buffer starts.
            if (step in 10..steps) trailed = maxOf(trailed, EqMath.autoRoomDb(eq) + c.preGainDb)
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
        assertThat(c.preGainDb).isWithin(1e-9).of(-EqMath.autoRoomDb(eq)) // and it is all there once the finger stops
        assertThat(c.preGainDb).isWithin(0.1).of(-13.0)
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
            eq = if (frame in on until off) EqState(on = true, bands = BASS_LOOK) else EqState()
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

    @Test fun `with the EQ off and loudness off, nothing is in the path - bit for bit`() {
        val x = sine(60.0, seconds = 1.0, amplitude = 1f)
        for ((name, settings) in listOf(
            "off" to (EqState() to LoudnessState(enabled = false)),
            "off, with a curve set" to (EqState(on = false, bands = BASS_LOOK, bass = 6.0, treble = 3.0) to LoudnessState(enabled = false)),
            "on but flat" to (EqState(on = true) to LoudnessState(enabled = false, currentTrackGainDb = 4f)),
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
        for ((name, settings) in listOf("nothing on" to EqState(), "on but flat" to EqState(on = true))) {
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
            assertWithMessage(name).that(active.distinct()).containsExactly(false)
            assertWithMessage(name).that(y).isEqualTo(x)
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
