package com.stash.core.media.equalizer

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.log2
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sinh
import kotlin.math.sqrt

/**
 * The equalizer's maths, worked out exactly as Stash's reference engine works it out (the desktop's
 * `crates/stash-core/src/eq.rs`): the RBJ cookbook's filters in double precision, the curve they make at any
 * frequency and rate, and the room the curve needs so a boost never distorts. Pure Kotlin: the audio thread, the
 * Equalizer screen and the shared test vectors (`eq-vectors.json`) all use these same functions.
 *
 * The rules, as eq.rs has them:
 *  - a filter at or above [NYQUIST_SHARE] of a file's rate is left out for that file ([holds]);
 *  - the curve's highest point is sought at every rate in [RATES] and the largest taken ([peakOf]), so the room is
 *    the same for every song whatever its rate, and its level against the next song's stays as it was;
 *  - the room is that highest point plus [MARGIN_DB], or an explicit preamp's cut when that asks for more; nothing
 *    when nothing is raised (no more than [RAISED_ABOVE_DB]); a positive preamp is never applied ([roomDb]).
 *
 * Stash's own curve is at the end: ten graphic bands whose gains are solved so each slider is what you hear at its
 * centre ([solve]), Bass and Treble shelves, the room ([preGainDb]) and the level "Hold to compare" plays at
 * ([compareLevelDb]); then v1's five bands, kept for the migration.
 */
object EqMath {

    /** The room kept above the curve's highest point, in dB (eq.rs `MARGIN_DB`). */
    const val MARGIN_DB = 1.0

    /** A filter at or above this share of a file's rate is left out for that file (eq.rs `NYQUIST_SHARE`). */
    const val NYQUIST_SHARE = 0.49

    /** A curve whose highest point is no more than this many dB is not raised: it takes no room. */
    const val RAISED_ABOVE_DB = 0.05

    /** The rates the room is worked out at; the largest need is taken (eq.rs `RATES`). */
    val RATES: DoubleArray = doubleArrayOf(44_100.0, 48_000.0, 96_000.0, 192_000.0)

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

    /** The highest point, in dB, of all of [bands] together, at each of [RATES], the largest taken (eq.rs `peak_of`). */
    fun peakOf(bands: List<Band>): Double {
        var peak = Double.NEGATIVE_INFINITY
        for (rate in RATES) peak = max(peak, peakAt(bands, rate))
        return peak
    }

    /**
     * The highest point, in dB, of all of [bands] together in a file of [rate] Hz (eq.rs `peak_at`): at 0 Hz (where a
     * low shelf has its whole gain), at half the rate (where a high shelf has its), at each filter's own frequency,
     * and on a grid of 1/48 octave from 2 Hz up, each high point of the grid then sought out between its neighbours
     * by golden section (a narrow shelf's bump falls between them). A filter the rate cannot hold is left out.
     */
    fun peakAt(bands: List<Band>, rate: Double): Double {
        searches.get()[0]++
        val held = bands.filter { holds(rate, it.hz) }
        val filters = held.map { biquad(it, rate) }
        val at = { hz: Double ->
            val w = 2.0 * PI * hz / rate
            val s = sin(w)
            val c = cos(w)
            var sum = 0.0
            for (f in filters) sum += f.dbAtAngle(s, c)
            sum
        }
        val top = rate / 2.0
        val steps = floor(48.0 * log2(top / 2.0)).toInt()
        val raw = ArrayList<Double>(steps + held.size + 2)
        for (k in 0..steps) raw += 2.0 * 2.0.pow(k / 48.0)
        for (b in held) raw += b.hz
        raw += top
        val points = raw.filter { it <= top }.sorted().distinct()
        val values = DoubleArray(points.size) { at(points[it]) }
        var peak = at(0.0)
        for (v in values) peak = max(peak, v)
        for (i in 1 until values.size - 1) {
            if (values[i] >= values[i - 1] && values[i] >= values[i + 1]) {
                peak = max(peak, highestBetween(at, points[i - 1], points[i + 1]))
            }
        }
        return peak
    }

    /** The highest value of [at] between [low] and [high] Hz, by golden section on a log scale (eq.rs `highest_between`). */
    private fun highestBetween(at: (Double) -> Double, low: Double, high: Double): Double {
        val golden = (sqrt(5.0) - 1.0) / 2.0
        var a = ln(low)
        var b = ln(high)
        var c = b - golden * (b - a)
        var d = a + golden * (b - a)
        var fc = at(exp(c))
        var fd = at(exp(d))
        repeat(40) {
            if (fc >= fd) {
                b = d
                d = c
                fd = fc
                c = b - golden * (b - a)
                fc = at(exp(c))
            } else {
                a = c
                c = d
                fc = fd
                d = a + golden * (b - a)
                fd = at(exp(d))
            }
        }
        return max(fc, fd)
    }

    /**
     * How many dB softer the music plays to leave room for the boosts (eq.rs `Eq::room_db`, for a curve that is not
     * flat): the curve's highest point plus [MARGIN_DB], or the cut an explicit [preampDb] asks for when that is
     * more; 0 when nothing is raised. A positive [preampDb] is not applied.
     */
    fun roomDb(bands: List<Band>, preampDb: Double = 0.0): Double {
        val peak = peakOf(bands)
        val forBoosts = if (peak > RAISED_ABOVE_DB) peak + MARGIN_DB else 0.0
        return maxOf(forBoosts, -preampDb, 0.0)
    }

    /**
     * The room in a file of [rate] Hz (eq.rs `Eq::room_for`): the room every song gets ([roomDb]), or more in a file
     * of another rate whose own curve rises higher (a low rate leaves out a cut above it that held a boost down).
     */
    fun roomFor(bands: List<Band>, preampDb: Double, rate: Double?): Double {
        val room = roomDb(bands, preampDb)
        if (rate == null || RATES.any { it == rate }) return room
        val peak = peakAt(bands, rate)
        return if (peak > RAISED_ABOVE_DB) max(room, peak + MARGIN_DB) else room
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

    /**
     * The room [state]'s curve takes, in dB: its highest point plus [MARGIN_DB] when anything is raised, else 0 (off,
     * flat, cuts only). What the line under the curve says ("Plays 4.2 dB quieter so boosts never distort").
     */
    fun autoRoomDb(state: EqState): Double = if (curveIsFlat(state)) 0.0 else roomDb(filtersOf(state))

    /** The gain in front of [state]'s curve in a stream of [rate] Hz, in dB (0 or below): the room, cut. */
    fun preGainDb(state: EqState, rate: Int? = null): Double {
        if (curveIsFlat(state)) return 0.0
        val room = roomFor(filtersOf(state), 0.0, rate?.toDouble())
        return if (room == 0.0) 0.0 else -room // no room is 0, not −0
    }

    /**
     * How loud [filters] behind a pre-gain of −[roomDb] play pink-ish music, in dB (0 or below): the mean power of the
     * curve over [GRID_HZ] at [SOLVE_RATE] (equal weight per octave), as a level. "Hold to compare" plays the song flat
     * at this level, so the equalizer off and on are heard at the same loudness and louder never wins. Never above 0:
     * never louder than the source.
     */
    fun compareLevelDb(filters: List<Band>, roomDb: Double): Double {
        var power = 0.0
        for (hz in GRID_HZ) power += 10.0.pow((responseDb(filters, hz, SOLVE_RATE) - roomDb) / 10.0)
        val level = 10.0 * log10(power / GRID_HZ.size)
        return if (level >= 0.0) 0.0 else level
    }

    /** [compareLevelDb] for [state] (0 when it shapes nothing). */
    fun compareLevelDb(state: EqState): Double =
        if (curveIsFlat(state)) 0.0 else filtersOf(state).let { compareLevelDb(it, roomDb(it)) }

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

    /** v1's pre-gain rule (the room and its manual preamp), for the v1 vectors. */
    fun v1PreGainDb(eq: EqStateV1, rate: Int? = null): Double {
        if (!eq.enabled) return 0.0
        if (eq.gainsDb.all { it == 0f } && eq.bassBoostDb == 0f) return minOf(eq.preampDb.toDouble(), 0.0)
        val room = roomFor(v1BandsOf(eq.gainsDb, eq.bassBoostDb), eq.preampDb.toDouble(), rate?.toDouble())
        return if (room == 0.0) 0.0 else -room
    }

    /** How many times this thread has searched a curve ([peakAt]): tests, "the playback thread never does". */
    internal val searchesOnThisThread: Long get() = searches.get()[0]
    private val searches = ThreadLocal.withInitial { LongArray(1) }

    private const val LN_2 = 0.6931471805599453

    private fun sq(x: Double) = x * x
}
