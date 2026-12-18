package com.stash.core.media.equalizer

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sinh
import kotlin.math.sqrt

/**
 * The equalizer's maths, worked out exactly as Stash's reference engine works it out (the desktop's
 * `crates/stash-core/src/eq.rs`): the RBJ cookbook's filters in double precision and the curve they make at any
 * frequency and rate. Pure Kotlin: the audio thread, the Sound sheet and the shared test vectors (`eq-vectors.json`)
 * all use these same functions.
 *
 * A filter at or above [NYQUIST_SHARE] of a file's rate is left out for that file ([holds]), as eq.rs has it.
 *
 * **Nothing is made quieter for the boosts** (the shared spec of 12-17): the bands, Bass and Treble are heard as set,
 * louder where they boost, as in any equalizer; no pre-gain cut goes in front of them. What a boost takes over full
 * scale is the look-ahead limiter's ([com.stash.core.media.equalizer.dsp.LookAheadLimiter], −1 dBFS true peak), in the path
 * whenever the curve shapes the sound.
 *
 * Stash's own curve is at the end: ten graphic bands whose gains are solved so each slider is what you hear at its
 * centre ([solve]), Bass and Treble shelves, and the level "Hold to compare" plays at ([compareLevelDb]); then v1's
 * five bands, kept for the migration.
 */
object EqMath {

    /** A filter at or above this share of a file's rate is left out for that file (eq.rs `NYQUIST_SHARE`). */
    const val NYQUIST_SHARE = 0.49

    /** The kind of filter: a bell around its frequency, or a shelf that raises everything below (low) or above (high) it. */
    enum class Kind { PEAK, LOW_SHELF, HIGH_SHELF }

    /** How wide a filter is: by its Q, in octaves, or (a shelf) by its slope, where 1 is the steepest without a bump. */
    sealed class Width {
        abstract val value: Double

        data class Q(override val value: Double) : Width()
        data class Octaves(override val value: Double) : Width()
        data class Slope(override val value: Double) : Width()
    }

    /** One filter: its kind, its frequency in Hz, its width, and how many dB it raises (below 0, lowers) the sound. */
    data class Band(val kind: Kind, val hz: Double, val width: Width, val db: Double)

    /**
     * A filter's coefficients as FFmpeg keeps them, not divided by the first of the denominator's:
     * `b0 + b1·z⁻¹ + b2·z⁻²` over `a0 + a1·z⁻¹ + a2·z⁻²`.
     */
    data class Biquad(
        val b0: Double, val b1: Double, val b2: Double,
        val a0: Double, val a1: Double, val a2: Double,
    ) {
        /** The filter's gain in dB at [hz] in a file of [rate] Hz (eq.rs `Biquad::db_at`). */
        fun dbAt(hz: Double, rate: Double): Double {
            val w = 2.0 * PI * hz / rate
            return dbAtAngle(sin(w), cos(w))
        }

        /** As [dbAt], for the frequency whose angle has this sine and cosine. */
        internal fun dbAtAngle(sin: Double, cos: Double): Double {
            // |c0 + c1·e^-jw + c2·e^-2jw| is |(c0 + c2)·cos w + c1 + j·(c0 − c2)·sin w| (the same, times e^jw).
            val num = sq((b0 + b2) * cos + b1) + sq((b0 - b2) * sin)
            val den = sq((a0 + a2) * cos + a1) + sq((a0 - a2) * sin)
            return 10.0 * log10(num / den)
        }

        /** Normalized to `a0`: b0, b1, b2, a1, a2, as a Direct Form II Transposed filter runs them. */
        fun normalized(): DoubleArray = doubleArrayOf(b0 / a0, b1 / a0, b2 / a0, a1 / a0, a2 / a0)
    }

    /** The filter's coefficients at [rate], worked out as FFmpeg (and eq.rs) work them out. */
    fun biquad(band: Band, rate: Double): Biquad {
        val amp = 10.0.pow(band.db / 40.0)
        val w0 = 2.0 * PI * band.hz / rate
        val sin = sin(w0)
        val cos = cos(w0)
        val alpha = when (val w = band.width) {
            is Width.Q -> sin / (2.0 * w.value)
            is Width.Octaves -> sin * sinh(LN_2 / 2.0 * w.value * w0 / sin)
            is Width.Slope -> sin / 2.0 * sqrt(slopeRoot(w.value, band.db))
        }
        return cookbook(band.kind, amp, sin, cos, alpha)
    }

    /**
     * The normalized coefficients (b0, b1, b2, a1, a2) of a filter of width Q into [out] from [at], with nothing
     * allocated: what the audio thread uses while a gain glides. Equal to [biquad]'s, normalized.
     */
    fun coefficients(kind: Kind, hz: Double, q: Double, db: Double, rate: Double, out: DoubleArray, at: Int = 0) {
        val amp = 10.0.pow(db / 40.0)
        val w0 = 2.0 * PI * hz / rate
        val sin = sin(w0)
        val cos = cos(w0)
        val alpha = sin / (2.0 * q)
        val root = 2.0 * sqrt(amp) * alpha
        val up = amp + 1.0
        val down = amp - 1.0
        val b0: Double; val b1: Double; val b2: Double; val a0: Double; val a1: Double; val a2: Double
        when (kind) {
            Kind.PEAK -> {
                b0 = 1.0 + alpha * amp; b1 = -2.0 * cos; b2 = 1.0 - alpha * amp
                a0 = 1.0 + alpha / amp; a1 = -2.0 * cos; a2 = 1.0 - alpha / amp
            }
            Kind.LOW_SHELF -> {
                b0 = amp * (up - down * cos + root); b1 = 2.0 * amp * (down - up * cos); b2 = amp * (up - down * cos - root)
                a0 = up + down * cos + root; a1 = -2.0 * (down + up * cos); a2 = up + down * cos - root
            }
            Kind.HIGH_SHELF -> {
                b0 = amp * (up + down * cos + root); b1 = -2.0 * amp * (down + up * cos); b2 = amp * (up + down * cos - root)
                a0 = up - down * cos + root; a1 = 2.0 * (down - up * cos); a2 = up - down * cos - root
            }
        }
        out[at] = b0 / a0
        out[at + 1] = b1 / a0
        out[at + 2] = b2 / a0
        out[at + 3] = a1 / a0
        out[at + 4] = a2 / a0
    }

    private fun cookbook(kind: Kind, amp: Double, sin: Double, cos: Double, alpha: Double): Biquad {
        val root = 2.0 * sqrt(amp) * alpha
        val up = amp + 1.0
        val down = amp - 1.0
        return when (kind) {
            Kind.PEAK -> Biquad(
                1.0 + alpha * amp, -2.0 * cos, 1.0 - alpha * amp,
                1.0 + alpha / amp, -2.0 * cos, 1.0 - alpha / amp,
            )
            Kind.LOW_SHELF -> Biquad(
                amp * (up - down * cos + root), 2.0 * amp * (down - up * cos), amp * (up - down * cos - root),
                up + down * cos + root, -2.0 * (down + up * cos), up + down * cos - root,
            )
            Kind.HIGH_SHELF -> Biquad(
                amp * (up + down * cos + root), -2.0 * amp * (down + up * cos), amp * (up + down * cos - root),
                up - down * cos + root, 2.0 * (down - up * cos), up - down * cos - root,
            )
        }
    }

    /**
     * What the cookbook takes the square root of for a shelf of slope [s] and gain [db]: below 0, no shelf has that
     * slope at that gain (eq.rs `slope_root`).
     */
    fun slopeRoot(s: Double, db: Double): Double {
        val amp = 10.0.pow(db / 40.0)
        return (amp + 1.0 / amp) * (1.0 / s - 1.0) + 2.0
    }

    /** Whether a file of [rate] Hz holds a filter at [hz]: it is below [NYQUIST_SHARE] of the rate. */
    fun holds(rate: Double, hz: Double): Boolean = hz < NYQUIST_SHARE * rate

    /** How many dB all of [bands] together raise the sound at [hz] in a file of [rate] Hz (those it holds). */
    fun responseDb(bands: List<Band>, hz: Double, rate: Double): Double {
        val w = 2.0 * PI * hz / rate
        val s = sin(w)
        val c = cos(w)
        var sum = 0.0
        for (b in bands) if (holds(rate, b.hz)) sum += biquad(b, rate).dbAtAngle(s, c)
        return sum
    }

    // ── Stash's equalizer (stash-eq v2: the Sound sheet) ───────────────────────────────────────────────────────────

    /** The ten graphic bands, an octave apart (ISO's, from 31.25 Hz), each a peak of Q [BAND_Q]. */
    val BAND_HZ: DoubleArray = doubleArrayOf(31.25, 62.5, 125.0, 250.0, 500.0, 1_000.0, 2_000.0, 4_000.0, 8_000.0, 16_000.0)

    /** √2: a band an octave wide, so ten of them make a curve with no holes between their centres. */
    const val BAND_Q = 1.4142135623730951

    /** How far a band's slider goes either way, in dB, and its step. */
    const val BAND_RANGE_DB = 12.0
    const val STEP_DB = 0.5

    /** How many times the gains are corrected toward the sliders ([solve]), at what rate, and the most a gain may be. */
    const val SOLVE_ROUNDS = 8
    const val SOLVE_RATE = 48_000.0
    const val SOLVED_LIMIT_DB = 18.0

    /** Bass: a low shelf at this frequency; Treble: a high shelf at this one. Both [TONE_Q] (the desktop's 0.71). */
    const val BASS_HZ = 105.0
    const val TREBLE_HZ = 6_000.0
    const val TONE_Q = 0.71

    /** How far Bass and Treble go either way, in dB (by [STEP_DB]). */
    const val TONE_RANGE_DB = 6.0

    /** How many filters the curve has: the ten bands in order, then the bass shelf, then the treble shelf. */
    const val FILTERS = 12
    const val BASS_FILTER = 10
    const val TREBLE_FILTER = 11

    /**
     * The grid the compare level is averaged over ([compareLevelDb]): 1/12 octave from 20 Hz, 120 points, up to
     * 19.3 kHz, at [SOLVE_RATE]. The shared vectors' `grid_hz`.
     */
    val GRID_HZ: DoubleArray = DoubleArray(120) { 20.0 * 2.0.pow(it / 12.0) }

    /** Filter [i]'s kind, frequency and Q ([FILTERS] of them: the bands, Bass, Treble). */
    fun filterKind(i: Int): Kind = when (i) {
        BASS_FILTER -> Kind.LOW_SHELF
        TREBLE_FILTER -> Kind.HIGH_SHELF
        else -> Kind.PEAK
    }

    fun filterHz(i: Int): Double = when (i) {
        BASS_FILTER -> BASS_HZ
        TREBLE_FILTER -> TREBLE_HZ
        else -> BAND_HZ[i]
    }

    fun filterQ(i: Int): Double = if (i < BAND_HZ.size) BAND_Q else TONE_Q

    /**
     * The filter gains that make each band's slider what you hear at its centre (the shared spec §1). Ten peaks an
     * octave apart overlap: all ten at +6 dB sound +8.8 dB at the centres. So, from g = the sliders [targets], 8 times
     * over: the curve of the ten peaks (gains g, at 48 kHz, all ten) is read at each centre, and each gain moves by how
     * far its centre is off its slider (all from the same reading). Then each is held to ±[SOLVED_LIMIT_DB]. The same
     * gains play at every rate. Sliders all at 0 give gains all exactly 0.
     */
    fun solve(targets: DoubleArray): DoubleArray {
        val g = solveRounds(targets).last()
        for (j in g.indices) g[j] = g[j].coerceIn(-SOLVED_LIMIT_DB, SOLVED_LIMIT_DB)
        return g
    }

    /** [solve]'s gains after each of its [SOLVE_ROUNDS] rounds, before the clamp (eq-vectors `gains_by_round`). */
    internal fun solveRounds(targets: DoubleArray): List<DoubleArray> {
        require(targets.size == BAND_HZ.size) { "${targets.size} targets" }
        solves.get()[0]++
        val rounds = ArrayList<DoubleArray>(SOLVE_ROUNDS)
        val g = targets.copyOf()
        val sin = DoubleArray(BAND_HZ.size) { sin(2.0 * PI * BAND_HZ[it] / SOLVE_RATE) }
        val cos = DoubleArray(BAND_HZ.size) { cos(2.0 * PI * BAND_HZ[it] / SOLVE_RATE) }
        val heard = DoubleArray(BAND_HZ.size)
        repeat(SOLVE_ROUNDS) {
            val filters = Array(BAND_HZ.size) { biquad(Band(Kind.PEAK, BAND_HZ[it], Width.Q(BAND_Q), g[it]), SOLVE_RATE) }
            for (j in BAND_HZ.indices) {
                var sum = 0.0
                for (f in filters) sum += f.dbAtAngle(sin[j], cos[j])
                heard[j] = sum
            }
            for (j in BAND_HZ.indices) g[j] = g[j] + targets[j] - heard[j]
            rounds += g.copyOf()
        }
        return rounds
    }

    /** The curve's filters: the ten bands at [solved] gains, then Bass and Treble (each there at 0 dB too). */
    fun filtersOf(solved: DoubleArray, bassDb: Double, trebleDb: Double): List<Band> =
        List(BAND_HZ.size) { i -> Band(Kind.PEAK, BAND_HZ[i], Width.Q(BAND_Q), solved[i]) } +
            Band(Kind.LOW_SHELF, BASS_HZ, Width.Q(TONE_Q), bassDb) +
            Band(Kind.HIGH_SHELF, TREBLE_HZ, Width.Q(TONE_Q), trebleDb)

    /** [state]'s curve as filters ([solve] on its sliders), whether it is on or not. */
    fun filtersOf(state: EqState): List<Band> =
        filtersOf(solve(state.bands.toDoubleArray()), state.bass, state.treble)

    /** True when [state] shapes nothing: off, or every band, Bass and Treble at 0 dB. */
    fun curveIsFlat(state: EqState): Boolean =
        !state.on || (state.bands.all { it == 0.0 } && state.bass == 0.0 && state.treble == 0.0)

    /** The most the compare level goes either way, in dB ([compareLevelDb]; eq-vectors `compare_most_db`). */
    const val COMPARE_MOST_DB = 12.0

    /**
     * How loud [filters] (behind a preamp of [preampDb] of their own, applied only below 0) play pink-ish music, in
     * dB: the mean power of the curve over [GRID_HZ] at [SOLVE_RATE] (equal weight per octave), as a level, held to
     * ±[COMPARE_MOST_DB] (eq.rs `Eq::compare_db`). "Hold to compare" plays the song flat at this level, so the
     * equalizer off and on are heard at the same loudness and louder never wins. Above 0 when the curve boosts: held,
     * the song as it was made plays that much louder, through the same limiter.
     */
    fun compareLevelDb(filters: List<Band>, preampDb: Double = 0.0): Double {
        val own = minOf(preampDb, 0.0)
        var power = 0.0
        for (hz in GRID_HZ) power += 10.0.pow((responseDb(filters, hz, SOLVE_RATE) + own) / 10.0)
        val level = 10.0 * log10(power / GRID_HZ.size)
        return level.coerceIn(-COMPARE_MOST_DB, COMPARE_MOST_DB) + 0.0 // never −0
    }

    /** [compareLevelDb] for [state] (0 when it shapes nothing). */
    fun compareLevelDb(state: EqState): Double = if (curveIsFlat(state)) 0.0 else compareLevelDb(filtersOf(state))

    /** [value] to the nearest [STEP_DB], a half away from 0 (as eq.rs's `f64::round`); never −0. */
    fun toStep(value: Double): Double {
        val halves = kotlin.math.floor(kotlin.math.abs(value) * 2.0 + 0.5)
        return (if (value < 0.0) -halves else halves) / 2.0 + 0.0
    }

    // ── Android's old equalizer (stash-eq v1, kept to migrate from) ──────────────────────────────────────────────

    /** v1's five bands (the old platform EQ's), each a peak of Q [V1_BAND_Q]. */
    val V1_BAND_HZ: DoubleArray = doubleArrayOf(60.0, 230.0, 910.0, 3_600.0, 14_000.0)
    const val V1_BAND_Q = 1.0

    /** v1's bass boost: a low shelf at this frequency and Q, 0 to +15 dB. */
    const val V1_BASS_HZ = 100.0
    const val V1_BASS_Q = 0.7

    /** v1's curve as filters: the five bands in order, then the bass shelf (at 0 dB when not raised). */
    fun v1BandsOf(gainsDb: FloatArray, bassDb: Float): List<Band> =
        List(V1_BAND_HZ.size) { i -> Band(Kind.PEAK, V1_BAND_HZ[i], Width.Q(V1_BAND_Q), gainsDb.getOrElse(i) { 0f }.toDouble()) } +
            Band(Kind.LOW_SHELF, V1_BASS_HZ, Width.Q(V1_BASS_Q), bassDb.toDouble())

    /** How many times this thread has solved a curve ([solve]): tests, "the playback thread never does". */
    internal val solvesOnThisThread: Long get() = solves.get()[0]
    private val solves = ThreadLocal.withInitial { LongArray(1) }

    private const val LN_2 = 0.6931471805599453

    private fun sq(x: Double) = x * x
}
