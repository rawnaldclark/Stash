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
import kotlin.math.exp
import kotlin.math.log10
import kotlin.math.sin

/**
 * The equalizer as the listener meets it: boosts that play as set and never clip (nothing made quieter in front of
 * the curve; the look-ahead limiter behind it takes only what would go over, and below its ceiling it is a delay and
 * nothing else), moves that never click (a dragged band, a look, "Hold to compare", the EQ switched on and off), a
 * delay that only a setting moves (never a song joining the next), nothing solved or allocated on the playback thread,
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

    // ── Boosts play as set, and never clip ───────────────────────────────────────────────────────────────────────

    /**
     * Something like a mastered song, stereo, [seconds] long: a kick on every beat, a bass line, a chord, hats (the
     * channels a little apart), its sample peak at [peak].
     */
    private fun song(seconds: Double, peak: Double): FloatArray {
        val frames = (RATE * seconds).toInt()
        val beat = RATE / 2 // 120 bpm
        val l = DoubleArray(frames)
        val r = DoubleArray(frames)
        var seed = 2_463_534_242L
        for (n in 0 until frames) {
            seed = seed xor (seed shl 13 and 0xFFFFFFFFL)
            seed = seed xor (seed ushr 17)
            seed = seed xor (seed shl 5 and 0xFFFFFFFFL)
            val noise = seed.toDouble() / 2_147_483_648.0 - 1.0
            val t = n.toDouble() / RATE
            val k = (n % beat).toDouble() / RATE
            val kick = exp(-k / 0.12) * sin(2 * PI * (48.0 * k + 1.6 * (1 - exp(-k / 0.02))))
            val bassHz = doubleArrayOf(55.0, 55.0, 73.42, 65.41)[(n / (2 * beat)) % 4]
            val bass = 0.45 * sin(2 * PI * bassHz * t)
            val chord = 0.12 * (sin(2 * PI * 220.0 * t) + sin(2 * PI * 277.18 * t) + sin(2 * PI * 329.63 * t))
            val hats = 0.25 * noise * exp(-((n % (beat / 2)).toDouble() / RATE) / 0.015)
            l[n] = kick + bass + chord + hats
            r[n] = kick + bass + 0.8 * chord + 0.7 * hats
        }
        val most = maxOf(l.maxOf { abs(it) }, r.maxOf { abs(it) })
        return FloatArray(frames * 2) { ((if (it % 2 == 0) l[it / 2] else r[it / 2]) * peak / most).toFloat() }
    }

    /**
     * [x] through [state]'s twelve filters as the chain plays them once settled (EqStage: the same coefficients, the
     * same Direct Form II Transposed in doubles, the same order), and nothing else: what goes into the limiter.
     */
    private fun equalized(x: FloatArray, state: EqState, channels: Int = 2): FloatArray {
        val plan = EqPlan.of(state)
        val coef = DoubleArray(EqMath.FILTERS * 5)
        for (i in 0 until EqMath.FILTERS) {
            EqMath.coefficients(EqMath.filterKind(i), EqMath.filterHz(i), EqMath.filterQ(i), plan.filterDb(i), RATE.toDouble(), coef, i * 5)
        }
        val z = DoubleArray(channels * EqMath.FILTERS * 2)
        val y = FloatArray(x.size)
        for (i in x.indices) {
            var v = x[i].toDouble()
            var s = (i % channels) * EqMath.FILTERS * 2
            var k = 0
            for (b in 0 until EqMath.FILTERS) {
                val out = coef[k] * v + z[s]
                z[s] = coef[k + 1] * v - coef[k + 3] * out + z[s + 1]
                z[s + 1] = coef[k + 2] * v - coef[k + 4] * out
                v = out
                s += 2
                k += 5
            }
            y[i] = v.toFloat()
        }
        return y
    }

    @Test fun `a song pushed to +6 dBFS by the curve comes out at or below the ceiling - nothing above it`() {
        loudness = LoudnessState(enabled = false) // the equalizer's own limiter
        for ((name, settings) in listOf(
            "every band +6" to EqState(on = true, bands = List(10) { 6.0 }),
            "the Bass look, Bass +6" to EqState(on = true, bands = BASS_LOOK, bass = 6.0, look = "bass"),
        )) {
            eq = settings
            // Scaled so the curve pushes it to +6 dBFS exactly: twice full scale, before the limiter.
            val raw = song(seconds = 4.0, peak = 1.0)
            val pushed = equalized(raw, settings).maxOf { abs(it) }
            val x = FloatArray(raw.size) { raw[it] * (2f / pushed) }
            assertWithMessage(name).that(20 * log10(equalized(x, settings).maxOf { abs(it) }.toDouble())).isWithin(0.01).of(6.02)
            val c = chain()
            val y = c.run(x)
            assertWithMessage(name).that(c.preGainDb).isEqualTo(0.0) // nothing made quieter in front of the curve
            assertWithMessage(name).that(c.limitedFrames).isGreaterThan(0L)
            for (i in y.indices) assertWithMessage("$name sample $i").that(abs(y[i])).isAtMost(LookAheadLimiter.CEILING)
        }
    }

    @Test fun `below the ceiling the limiter is a delay and nothing else - the curve's output, bit for bit`() {
        loudness = LoudnessState(enabled = false)
        val settings = EqState(on = true, bands = List(10) { 6.0 })
        eq = settings
        // Pushed to 0.8 (−1.9 dBFS): loud, and under the ceiling (−1 dBFS, true peak: between the samples too) everywhere.
        val raw = song(seconds = 3.0, peak = 1.0)
        val scale = 0.8f / equalized(raw, settings).maxOf { abs(it) }
        val x = FloatArray(raw.size) { raw[it] * scale }
        val want = equalized(x, settings)
        val c = chain()
        val y = c.run(x)
        val lag = c.latencyFrames
        assertThat(lag).isGreaterThan(0)
        assertThat(c.limitedFrames).isEqualTo(0L)
        for (i in 0 until want.size - lag * 2) assertWithMessage("sample $i").that(y[i + lag * 2]).isEqualTo(want[i])
    }

    @Test fun `every change between looks, on a loud sine - the limiter catches every boost, moves included`() {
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
        loudness = LoudnessState(enabled = false)
        for (hz in doubleArrayOf(40.0, 230.0, 2_000.0, 9_000.0)) {
            eq = steps.first()
            val c = chain()
            val x = sine(hz, seconds = steps.size * 0.25, amplitude = 0.85f, fadeMs = 50)
            val y = c.run(x) { frame -> eq = steps[minOf(frame / (RATE / 4), steps.size - 1)] }
            assertWithMessage("$hz Hz").that(y.maxOf { abs(it) }).isAtMost(LookAheadLimiter.CEILING)
        }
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
        assertThat(level).isGreaterThan(0.0) // the curve boosts: held, the song plays that much louder
        assertThat(heldPreGain).isWithin(1e-9).of(level)
        assertThat(c.preGainDb).isEqualTo(0.0)
        assertThat(latencies.distinct()).hasSize(1)
        // From 50 ms in: the EQ is on from the first frame, so the limiter's delay is in from the start, and the tone
        // starts at once behind it.
        val residual = clickResidual(left(y), from = RATE / 20)
        assertWithMessage("high-passed residual $residual").that(residual).isLessThan(CLICK_FREE)
        // Settled while held: the input, flat, at the compare level, the delay late (under the ceiling: not limited).
        val lag = c.latencyFrames
        val g = FloatDspChain.dbToLinear(level.toFloat())
        val l = left(y)
        val xl = left(x)
        for (i in hold + RATE / 2 until release - BUFFER) {
            assertWithMessage("frame $i").that(l[i + lag]).isWithin(2e-6f).of(xl[i] * g)
        }
    }

    @Test fun `held to compare on a loud song - louder by the compare level, and the limiter still holds the ceiling`() {
        val settings = EqState(on = true, bands = BASS_LOOK, bass = 3.0, look = "bass")
        loudness = LoudnessState(enabled = false)
        var held = false
        val c = FloatDspChain(comparePlans({ settings }, { held }), { loudness }).apply { configure(RATE, 2) }
        val x = song(seconds = 3.0, peak = 0.98)
        val y = c.run(x) { frame -> held = frame in RATE until 2 * RATE }
        assertThat(EqMath.compareLevelDb(settings)).isGreaterThan(2.0)
        for (i in y.indices) assertWithMessage("sample $i").that(abs(y[i])).isAtMost(LookAheadLimiter.CEILING)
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

    @Test fun `a band dragged 0 to +12 dB under a tone - no click, no zipper, and the band follows the finger`() {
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
        val y = c.run(x) { frame ->
            val step = if (frame < dragFrom) 0 else ((frame - dragFrom) / BUFFER + 1).coerceAtMost(steps)
            eq = EqState(on = true, bands = listOf(0.0, step * 0.24) + List(8) { 0.0 })
        }
        val l = left(y)
        // No sample-to-sample step bigger than the tone's own (amplitude × ω, the steepest the sine moves), allowing
        // for the level the band lifts it to.
        val heard = EqMath.responseDb(EqMath.filtersOf(eq), hz, RATE.toDouble())
        val steepest = amplitude * FloatDspChain.dbToLinear(heard.toFloat()) * 2 * PI * hz / RATE
        for (i in 1 until l.size) assertWithMessage("$hz Hz frame $i").that(abs(l[i] - l[i - 1]).toDouble()).isAtMost(steepest * 1.05)
        // Nothing broadband: the high-passed residual stays where an eased glide leaves it. (From 50 ms in: the tone
        // starts at once, and with loudness on the limiter's delay is in from the first frame, so it starts there.)
        val residual = clickResidual(l, from = RATE / 20)
        assertWithMessage("$hz Hz: high-passed residual $residual").that(residual).isLessThan(CLICK_FREE)
        // The band followed the finger: 40 ms after the last step the tone is where the curve puts it (restarting the
        // order at each step, the band would not have moved until the finger stopped). Nothing made quieter.
        val stop = dragFrom + steps * BUFFER
        val lag = c.latencyFrames
        var most = 0f
        for (i in stop + RATE / 25 + lag until stop + RATE / 25 + lag + RATE / 50) most = maxOf(most, abs(l[i]))
        assertWithMessage("$hz Hz").that(20 * log10(most / amplitude.toDouble())).isWithin(0.05).of(heard)
        assertThat(c.preGainDb).isEqualTo(0.0)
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
        // Off for a few seconds: the filters have rung out, the limiter's delay has faded out. Nothing is in the path, and what goes through is the input, bit for bit.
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
        for (i in 0 until x.size - 2 * lag) assertThat(y[i + 2 * lag]).isEqualTo(x[i]) // over the ceiling and not limited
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

    @Test fun `taking changes, the playback thread solves no curve and allocates nothing`() {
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
        val result = Regex("ALLOCATED=(-?\\d+) SOLVES=(\\d+) CHANGES=(\\d+)").find(output)
        assertWithMessage(output).that(result).isNotNull()
        val (allocated, solves, changes) = result!!.destructured
        assertWithMessage("bytes allocated taking $changes changes").that(allocated.toLong()).isEqualTo(0L)
        assertWithMessage("curves solved taking $changes changes").that(solves.toLong()).isEqualTo(0L)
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
