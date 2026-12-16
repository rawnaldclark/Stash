package com.stash.core.media.equalizer

import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import com.stash.core.media.equalizer.EqMath.Band
import com.stash.core.media.equalizer.EqMath.Kind
import com.stash.core.media.equalizer.EqMath.Width
import com.stash.core.media.equalizer.dsp.FloatDspChain
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.double
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.junit.Test
import java.security.MessageDigest
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.sin

/**
 * The shared equalizer vectors of stash-eq v2. `src/test/resources/eq/eq-vectors.json` is a byte-for-byte copy of the
 * file stash-desktop writes from its reference engine (`crates/stash-core/src/eq/vectors.rs`, from `eq.rs`); the
 * desktop, the web player and this copy pin the same SHA-256. A change lands in all three repos at once, or in none.
 *
 * [EqMath] must give the file's numbers to 1e-9 (relative above 1: another platform's last bit in sin, cos or pow is
 * not a failure): every filter's coefficients at every rate, which filters a rate leaves out, each case's curve, its
 * highest point at each rate, its room and its preamp gain; and the burst's samples to 1e-6, through EqMath's own
 * coefficients and room and through the Android chain that plays them.
 *
 * Version 2's sections too, to 1e-9: `graphic_solve` (the ten sliders solved, round by round, and what they sound
 * like), `tone` (Bass and Treble's shelves), `looks` (the built-in looks and which look shows), `compare_level` (the
 * level "Hold to compare" plays at), Android's `migration` from v1, and each v2 case's filters as [EqMath.filtersOf]
 * makes them from the sliders.
 *
 * Not checked here: the file's `smoothing` section, which is eq.rs's command protocol for the desktop's player (send,
 * wait, write). Android glides its own way in the same order (FloatDspChainEqTest); what links the two is checked
 * below: Android's shelf is never one of the "steep" ones that order needs more room for.
 */
class EqMathVectorsTest {

    private companion object {
        /** The SHA-256 of eq-vectors.json, as stash-desktop's `the_committed_vectors_are_what_eq_rs_computes` pins it. */
        const val EQ_VECTORS_SHA256 = "1a8394b2ff93c2b2f71619e693aee50c9dab6f8bb0c4a530da7d8ac1f8161458"
    }

    private val bytes: ByteArray =
        requireNotNull(javaClass.getResourceAsStream("/eq/eq-vectors.json")) { "missing test resource eq/eq-vectors.json" }.use { it.readBytes() }
    private val v: JsonElement = Json.parseToJsonElement(bytes.toString(Charsets.UTF_8))

    private operator fun JsonElement.get(k: String): JsonElement = jsonObject[k] ?: JsonNull
    private val JsonElement.d: Double get() = jsonPrimitive.double
    private val JsonElement.s: String get() = jsonPrimitive.content
    private val JsonElement.sOrNull: String? get() = if (this is JsonNull) null else jsonPrimitive.content
    private val JsonElement.list: JsonArray get() = jsonArray

    /** Equal to 1e-9, relative above 1 (the file's own rule). */
    private fun close(actual: Double, expected: Double, tolerance: Double = 1e-9): Boolean =
        abs(actual - expected) <= tolerance * max(1.0, abs(expected))

    private fun assertClose(what: String, actual: Double, expected: Double, tolerance: Double = 1e-9) =
        assertWithMessage("$what: $actual, expected $expected").that(close(actual, expected, tolerance)).isTrue()

    private fun kind(s: String) = when (s) {
        "peak" -> Kind.PEAK
        "low-shelf" -> Kind.LOW_SHELF
        "high-shelf" -> Kind.HIGH_SHELF
        else -> error("kind $s")
    }

    private fun width(type: String, value: Double) = when (type) {
        "q" -> Width.Q(value)
        "octaves" -> Width.Octaves(value)
        "slope" -> Width.Slope(value)
        else -> error("width $type")
    }

    private fun band(f: JsonElement) = Band(kind(f["kind"].s), f["hz"].d, width(f["width_type"].s, f["width"].d), f["db"].d)

    @Test fun `the vector file is the pinned one`() {
        val sha = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        assertThat(sha).isEqualTo(EQ_VECTORS_SHA256)
        assertThat(v["version"].jsonPrimitive.int).isEqualTo(2)
    }

    @Test fun `the constants are EqMath's`() {
        val k = v["constants"]
        assertThat(k["margin_db"].d).isEqualTo(EqMath.MARGIN_DB)
        assertThat(k["peak_threshold_db"].d).isEqualTo(EqMath.RAISED_ABOVE_DB)
        assertThat(k["nyquist_share"].d).isEqualTo(EqMath.NYQUIST_SHARE)
        assertThat(k["room_rates"].list.map { it.d }).containsExactlyElementsIn(EqMath.RATES.toList()).inOrder()
        // Android's shelves (Bass and Treble, and v1's bass) are gentle (Q under the 0.72 a "steep" shelf starts at):
        // their dB only grows with their gain at every frequency, which is what lets EqStage's plain order (pre-gain
        // down, filters, pre-gain up) cover every moment of a move without eq.rs's extra room for steep shelves.
        assertThat(k["steep_shelf"].s).contains("Q > 0.72")
        assertThat(EqMath.TONE_Q).isLessThan(0.72)
        assertThat(EqMath.V1_BASS_Q).isLessThan(0.72)
        // Version 2's sliders: the ten peaks, Bass and Treble.
        val g = k["graphic"]
        assertThat(g["kind"].s).isEqualTo("peak")
        assertThat(g["hz"].list.map { it.d }).containsExactlyElementsIn(EqMath.BAND_HZ.toList()).inOrder()
        assertThat(g["q"].d).isEqualTo(EqMath.BAND_Q)
        assertThat(g["most_db"].d).isEqualTo(EqMath.BAND_RANGE_DB)
        assertThat(g["step_db"].d).isEqualTo(EqMath.STEP_DB)
        assertThat(g["solve_rounds"].jsonPrimitive.int).isEqualTo(EqMath.SOLVE_ROUNDS)
        assertThat(g["solve_rate"].d).isEqualTo(EqMath.SOLVE_RATE)
        assertThat(g["solved_most_db"].d).isEqualTo(EqMath.SOLVED_LIMIT_DB)
        for ((key, i) in listOf("bass" to EqMath.BASS_FILTER, "treble" to EqMath.TREBLE_FILTER)) {
            val t = k[key]
            assertThat(kind(t["kind"].s)).isEqualTo(EqMath.filterKind(i))
            assertThat(t["hz"].d).isEqualTo(EqMath.filterHz(i))
            assertThat(t["q"].d).isEqualTo(EqMath.filterQ(i))
            assertThat(t["most_db"].d).isEqualTo(EqMath.TONE_RANGE_DB)
            assertThat(t["step_db"].d).isEqualTo(EqMath.STEP_DB)
        }
        assertThat(k["looks_most"].jsonPrimitive.int).isEqualTo(EqLooks.MAX_SAVED)
        assertThat(k["look_name_most"].jsonPrimitive.int).isEqualTo(EqLooks.NAME_MAX)
        val grid = v["cases"]["grid_hz"].list.map { it.d }
        assertThat(grid).hasSize(EqMath.GRID_HZ.size)
        for ((i, hz) in grid.withIndex()) assertClose("grid point $i", EqMath.GRID_HZ[i], hz)
    }

    @Test fun `every filter's coefficients at every rate, and which a rate leaves out`() {
        val c = v["coefficients"]
        for (s in c["skip_checks"].list) {
            val rate = s["rate"].d
            assertThat(EqMath.NYQUIST_SHARE * rate).isEqualTo(s["limit"].d)
            assertWithMessage("${s["hz"].d} Hz at $rate").that(EqMath.holds(rate, s["hz"].d)).isEqualTo(s["held"].jsonPrimitive.boolean)
        }
        var checked = 0
        for (e in c["entries"].list) {
            val rate = e["rate"].d
            val b = band(e)
            val what = "${e["kind"].s} ${b.hz} Hz ${e["width_type"].s} ${e["width"].d} ${b.db} dB at $rate"
            if (e["skipped"].jsonPrimitive.boolean) {
                assertWithMessage(what).that(EqMath.holds(rate, b.hz)).isFalse()
                continue
            }
            assertWithMessage(what).that(EqMath.holds(rate, b.hz)).isTrue()
            val got = EqMath.biquad(b, rate).normalized()
            for ((i, key) in listOf("b0", "b1", "b2", "a1", "a2").withIndex()) assertClose("$what $key", got[i], e[key].d)
            checked++
        }
        assertThat(checked).isGreaterThan(800)
    }

    @Test fun `every case - its curve, its highest point at each rate, its room and its preamp gain`() {
        val cases = v["cases"]
        val rate = cases["rate"].d
        val grid = cases["grid_hz"].list.map { it.d }
        for (case in cases["list"].list) {
            val name = case["name"].s
            val bands = case["filters"].list.map { band(it) }
            val response = case["response_db"].list
            for ((i, hz) in grid.withIndex()) assertClose("$name curve at $hz Hz", EqMath.responseDb(bands, hz, rate), response[i].d)
            for ((r, peak) in case["peak_db_by_rate"].jsonObject) {
                assertClose("$name peak at $r Hz", EqMath.peakAt(bands, r.toDouble()), peak.d)
            }
            assertClose("$name peak", EqMath.peakOf(bands), case["peak_db"].d)
            val flat = case["flat"].jsonPrimitive.boolean
            val room = if (flat) 0.0 else EqMath.roomDb(bands, case["preamp_db"].d)
            assertClose("$name room", room, case["room_db"].d)
            assertClose("$name preamp gain", 10.0.pow(-room / 20.0), case["preamp_gain"].d)
        }
    }

    @Test fun `Android's v1 path from its settings to its pre-gain agrees with every android case`() {
        // EqStateV1 -> v1BandsOf -> v1PreGainDb, as phase 1 played it. The case's filter list also holds the
        // desktop's Bass and Treble shelves at 0 dB, which change nothing but add two points to the peak search: the
        // other search agrees to about 1e-6 dB, as the file says.
        var checked = 0
        for (case in v["cases"]["list"].list.filter { it["name"].s.startsWith("android-") }) {
            val name = case["name"].s
            val filters = case["filters"].list.associateBy { it["id"].s }
            val eq = EqStateV1(
                enabled = true,
                gainsDb = FloatArray(5) { filters.getValue("c$it")["db"].d.toFloat() },
                bassBoostDb = filters.getValue("c5")["db"].d.toFloat(),
                preampDb = case["preamp_db"].d.toFloat(),
            )
            // Android's filters are the case's, value for value (its 0.7f is passed as the decimal 0.7).
            for ((i, b) in EqMath.v1BandsOf(eq.gainsDb, eq.bassBoostDb).withIndex()) assertThat(b).isEqualTo(band(filters.getValue("c$i")))
            val expected = if (case["flat"].jsonPrimitive.boolean) 0.0 else case["room_db"].d
            assertClose("$name pre-gain", -EqMath.v1PreGainDb(eq), expected, tolerance = 1e-6)
            assertClose("$name pre-gain at 48 kHz", -EqMath.v1PreGainDb(eq, 48_000), expected, tolerance = 1e-6)
            checked++
        }
        assertThat(checked).isAtLeast(10)
    }

    /** The burst's input signal, from its own description; checked against the file's samples. */
    private fun burstInput(): DoubleArray {
        val b = v["burst"]
        val n = b["length"].jsonPrimitive.int
        val from = b["sine_from"].jsonPrimitive.int
        val hz = b["sine_hz"].d
        val rate = b["rate"].d
        val amplitude = b["noise_amplitude"].d
        var s = b["seed"].jsonPrimitive.long.toInt() // a u32, kept in an Int's 32 bits
        return DoubleArray(n) { i ->
            when {
                i == 0 -> 1.0
                i < from -> {
                    s = s xor (s shl 13)
                    s = s xor (s ushr 17)
                    s = s xor (s shl 5)
                    ((s.toLong() and 0xFFFF_FFFFL).toDouble() / 2.0.pow(31) - 1.0) * amplitude
                }
                else -> sin((((2 * PI) * hz) * (i - from)) / rate)
            }
        }
    }

    @Test fun `the burst through EqMath's own coefficients and room - each sample to 1e-6`() {
        val b = v["burst"]
        val x = burstInput()
        val input = b["input"].list
        for (i in x.indices) assertClose("input $i", x[i], input[i].d, tolerance = 1e-15)
        val rate = b["rate"].d
        for (run in b["runs"].list) {
            val name = run["case"].s
            val case = v["cases"]["list"].list.first { it["name"].s == name }
            val bands = case["filters"].list.map { band(it) }
            val gain = 10.0.pow(-EqMath.roomFor(bands, case["preamp_db"].d, rate) / 20.0)
            assertClose("$name preamp gain", gain, run["preamp_gain"].d)
            val stages = bands.filter { EqMath.holds(rate, it.hz) }.map { EqMath.biquad(it, rate).normalized() }
            val y = DoubleArray(x.size) { x[it] * gain }
            for (c in stages) {
                var z1 = 0.0
                var z2 = 0.0
                for (i in y.indices) {
                    val inSample = y[i]
                    val out = c[0] * inSample + z1
                    z1 = (c[1] * inSample - c[3] * out) + z2
                    z2 = c[2] * inSample - c[4] * out
                    y[i] = out
                }
            }
            val expected = run["output"].list
            for (i in y.indices) assertClose("$name sample $i", y[i], expected[i].d, tolerance = 1e-6)
            assertClose("$name output peak", y.maxOf { abs(it) }, run["output_peak_abs"].d, tolerance = 1e-6)
        }
    }

    /** The burst through [state]'s filters and room as [EqMath] works them out, in double: what the chain must play. */
    private fun burstThrough(state: EqState, x: DoubleArray, rate: Double): DoubleArray {
        val bands = EqMath.filtersOf(state)
        val gain = 10.0.pow(EqMath.preGainDb(state, rate.toInt()) / 20.0)
        val stages = bands.filter { EqMath.holds(rate, it.hz) }.map { EqMath.biquad(it, rate).normalized() }
        val y = DoubleArray(x.size) { x[it] * gain }
        for (c in stages) {
            var z1 = 0.0
            var z2 = 0.0
            for (i in y.indices) {
                val inSample = y[i]
                val out = c[0] * inSample + z1
                z1 = (c[1] * inSample - c[3] * out) + z2
                z2 = c[2] * inSample - c[4] * out
                y[i] = out
            }
        }
        return y
    }

    @Test fun `the burst through the Android chain as it plays - the Bass look, Treble up, each sample to 1e-6`() {
        val eq = EqState(on = true, bands = EqLooks.builtIn("bass")!!.bands, treble = 3.0, look = "bass")
        val expected = burstThrough(eq, burstInput(), 48_000.0)
        val chain = FloatDspChain(plansOf { eq }, { LoudnessState(enabled = false) })
        chain.configure(48_000, 1)
        val x = burstInput()
        // Its stream starts with the equalizer on: the limiter's look-ahead is in from the first frame, a delay the
        // output stage counts.
        val samples = FloatArray(x.size + 2_048) { if (it < x.size) x[it].toFloat() else 0f }
        var at = 0
        while (at < samples.size) {
            val n = minOf(480, samples.size - at)
            val block = samples.copyOfRange(at, at + n)
            chain.process(block, n)
            block.copyInto(samples, at)
            at += n
        }
        val lag = chain.latencyFrames
        assertThat(lag).isGreaterThan(0)
        assertThat(lag).isAtMost(2_048)
        assertThat(expected.maxOf { abs(it) }).isLessThan(0.89) // under the limiter's ceiling: it passes untouched
        for (i in x.indices) assertClose("sample $i", samples[i + lag].toDouble(), expected[i], tolerance = 1e-6)
        assertThat(chain.limitedFrames).isEqualTo(0L)
    }

    // ── Version 2 ────────────────────────────────────────────────────────────────────────────────────────────────

    private fun doubles(e: JsonElement): DoubleArray = e.list.map { it.d }.toDoubleArray()

    private fun state(bands: JsonElement, bass: Double, treble: Double) =
        EqState(on = true, bands = bands.list.map { it.d }, bass = bass, treble = treble, look = null)

    /** A curve on the grid, a highest point, a room and a preamp gain: what eq.rs says of [filters]. */
    private fun assertCurve(name: String, filters: List<Band>, e: JsonElement) {
        val grid = v["cases"]["grid_hz"].list.map { it.d }
        val response = e["response_db"].list
        for ((i, hz) in grid.withIndex()) assertClose("$name curve at $hz Hz", EqMath.responseDb(filters, hz, 48_000.0), response[i].d)
        assertClose("$name peak", EqMath.peakOf(filters), e["peak_db"].d)
        assertClose("$name room", EqMath.roomDb(filters), e["room_db"].d)
        assertClose("$name preamp gain", 10.0.pow(-EqMath.roomDb(filters) / 20.0), e["preamp_gain"].d)
    }

    @Test fun `the graphic solve - every round, the gains, the curve at the centres and on the grid, the room`() {
        val g = v["graphic_solve"]
        assertThat(g["hz"].list.map { it.d }).containsExactlyElementsIn(EqMath.BAND_HZ.toList()).inOrder()
        assertThat(g["q"].d).isEqualTo(EqMath.BAND_Q)
        assertThat(g["rate"].d).isEqualTo(EqMath.SOLVE_RATE)
        assertThat(g["rounds"].jsonPrimitive.int).isEqualTo(EqMath.SOLVE_ROUNDS)
        var checked = 0
        for (e in g["list"].list) {
            val name = e["name"].s
            val targets = doubles(e["targets"])
            val rounds = EqMath.solveRounds(targets)
            for ((r, expected) in e["gains_by_round"].list.withIndex()) {
                for (j in 0 until 10) assertClose("$name round ${r + 1} band $j", rounds[r][j], expected.list[j].d)
            }
            val gains = EqMath.solve(targets)
            for (j in 0 until 10) assertClose("$name gain $j", gains[j], e["gains"].list[j].d)
            val filters = EqMath.filtersOf(gains, 0.0, 0.0)
            for (j in 0 until 10) {
                assertClose("$name heard at ${EqMath.BAND_HZ[j]} Hz", EqMath.responseDb(filters, EqMath.BAND_HZ[j], 48_000.0), e["heard_db"].list[j].d)
            }
            assertCurve(name, filters, e)
            // The same through the settings: a state with these sliders plays these filters and this room.
            val s = EqState(on = true, bands = targets.toList(), look = null)
            if (!EqMath.curveIsFlat(s)) assertClose("$name room of the state", EqMath.autoRoomDb(s), e["room_db"].d)
            checked++
        }
        assertThat(checked).isAtLeast(20)
    }

    @Test fun `Bass and Treble alone - each shelf at every rate, the curve, the room`() {
        var checked = 0
        for (e in v["tone"]["list"].list) {
            val name = e["name"].s
            val bass = e["bass"].d
            val treble = e["treble"].d
            val filters = EqMath.filtersOf(DoubleArray(10), bass, treble)
            for (shelf in e["shelves"].list) {
                val i = if (shelf["id"].s == "bass") EqMath.BASS_FILTER else EqMath.TREBLE_FILTER
                assertThat(band(shelf)).isEqualTo(filters[i])
                for ((rate, c) in shelf["b0_b1_b2_a1_a2_by_rate"].jsonObject) {
                    val got = EqMath.biquad(filters[i], rate.toDouble()).normalized()
                    for (k in 0 until 5) assertClose("$name ${shelf["id"].s} at $rate coefficient $k", got[k], c.list[k].d)
                }
            }
            assertCurve(name, filters, e)
            val s = EqState(on = true, bass = bass, treble = treble)
            assertClose("$name room of the state", EqMath.autoRoomDb(s), e["room_db"].d)
            checked++
        }
        assertThat(checked).isAtLeast(8)
    }

    @Test fun `the looks - built in in their order with their names, and which look shows for which bands`() {
        val l = v["looks"]
        val builtIn = l["built_in"].list
        assertThat(builtIn.map { it["id"].s }).containsExactlyElementsIn(EqLooks.builtIn.map { it.id }).inOrder()
        for (e in builtIn) {
            val look = EqLooks.builtIn(e["id"].s)!!
            assertThat(look.name).isEqualTo(e["name"].s)
            assertThat(look.bands).containsExactlyElementsIn(e["bands"].list.map { it.d }).inOrder()
        }
        assertThat(l["saved_most"].jsonPrimitive.int).isEqualTo(EqLooks.MAX_SAVED)
        assertThat(l["name_most"].jsonPrimitive.int).isEqualTo(EqLooks.NAME_MAX)
        val saved = l["saved"].list.map { Look(it["id"].s, it["name"].s, it["bands"].list.map { b -> b.d }) }
        for (e in l["shown"].list) {
            val chosen = e["chosen"].sOrNull
            val expected = e["shown"].sOrNull
            assertWithMessage(e["about"].s).that(EqLooks.shown(e["bands"].list.map { it.d }, chosen, saved)).isEqualTo(expected)
        }
    }

    @Test fun `the compare level - the curve behind its room, as loud, and the gain while held`() {
        var checked = 0
        for (e in v["compare_level"]["list"].list) {
            val name = e["name"].s
            val s = state(e["bands"], e["bass"].d, e["treble"].d)
            val filters = EqMath.filtersOf(s)
            assertCurve(name, filters, e)
            val level = EqMath.compareLevelDb(s)
            assertClose("$name compare level", level, e["compare_db"].d)
            assertClose("$name compare gain", 10.0.pow(level / 20.0), e["compare_gain"].d)
            // Held: the plan plays the filters flat and the pre-gain at that level, at every rate.
            val held = EqPlan.of(s, comparing = true)
            for (rate in intArrayOf(44_100, 48_000, 96_000, 192_000)) assertClose("$name held at $rate", held.preGainDbAt(rate), level)
            for (i in 0 until EqMath.FILTERS) assertThat(held.filterDb(i)).isEqualTo(0.0)
            checked++
        }
        assertThat(checked).isAtLeast(15)
    }

    @Test fun `Android's v1 settings move to v2 as the file says - the old curve, the bands, on kept, the look`() {
        var checked = 0
        for (e in v["migration"]["android"].list) {
            val name = e["name"].s
            val old = e["v1"]
            val v1 = EqStateV1(
                enabled = old["on"].jsonPrimitive.boolean,
                gainsDb = old["bands"].list.map { it.d.toFloat() }.toFloatArray(),
                bassBoostDb = old["bass"].d.toFloat(),
                preampDb = old["preamp"].d.toFloat(),
            )
            // The file's v1 numbers are exact as floats, so Android's stored floats are the same values.
            for ((i, g) in v1.gainsDb.withIndex()) assertThat(g.toDouble()).isEqualTo(old["bands"].list[i].d)
            val curve = EqMath.v1BandsOf(v1.gainsDb, v1.bassBoostDb)
            for ((j, hz) in EqMath.BAND_HZ.withIndex()) {
                assertClose("$name old curve at $hz Hz", EqMath.responseDb(curve, hz, 48_000.0), e["old_curve_db"].list[j].d)
            }
            val got = EqMigration.toV2(v1)
            val want = e["v2"]
            assertWithMessage("$name on").that(got.on).isEqualTo(want["on"].jsonPrimitive.boolean)
            assertWithMessage("$name bands").that(got.bands).containsExactlyElementsIn(want["bands"].list.map { it.d }).inOrder()
            assertWithMessage("$name bass").that(got.bass).isEqualTo(want["bass"].d)
            assertWithMessage("$name treble").that(got.treble).isEqualTo(want["treble"].d)
            val look = want["look"].sOrNull
            assertWithMessage("$name look").that(got.look).isEqualTo(look)
            // Never −0 (a list's equals tells it from 0).
            assertWithMessage("$name no -0").that(got.bands.none { 1.0 / it == Double.NEGATIVE_INFINITY }).isTrue()
            checked++
        }
        assertThat(checked).isAtLeast(15)
    }

    @Test fun `each v2 case's filters are what EqMath makes of its sliders`() {
        var checked = 0
        for (case in v["cases"]["list"].list.filter { it["name"].s.startsWith("v2-") }) {
            val name = case["name"].s
            val tone = case["tone"]
            val s = state(case["bands"], tone["bass"].d, tone["treble"].d)
            val ours = EqMath.filtersOf(s)
            val theirs = case["filters"].list.map { band(it) }
            assertThat(ours).hasSize(theirs.size)
            for (i in ours.indices) {
                assertThat(ours[i].kind).isEqualTo(theirs[i].kind)
                assertThat(ours[i].hz).isEqualTo(theirs[i].hz)
                assertThat(ours[i].width).isEqualTo(theirs[i].width)
                assertClose("$name filter $i gain", ours[i].db, theirs[i].db)
            }
            assertClose("$name room", EqMath.autoRoomDb(s), case["room_db"].d)
            for (rate in intArrayOf(44_100, 48_000, 96_000, 192_000)) {
                assertClose("$name pre-gain at $rate", EqPlan.of(s).preGainDbAt(rate), -case["room_db"].d)
            }
            checked++
        }
        assertThat(checked).isAtLeast(4)
    }

    @Test fun `the v2 burst through the Android chain as it plays - each sample to 1e-6 of the file's`() {
        val run = v["burst"]["runs"].list.first { it["case"].s == "v2-look-bass-bass-plus-2-treble-minus-1" }
        val case = v["cases"]["list"].list.first { it["name"].s == run["case"].s }
        val eq = state(case["bands"], case["tone"]["bass"].d, case["tone"]["treble"].d)
        assertClose("pre-gain", 10.0.pow(EqPlan.of(eq).preGainDbAt(48_000) / 20.0), run["preamp_gain"].d)
        val chain = FloatDspChain(plansOf { eq }, { LoudnessState(enabled = false) })
        chain.configure(48_000, 1)
        val x = burstInput()
        val samples = FloatArray(x.size + 2_048) { if (it < x.size) x[it].toFloat() else 0f }
        var at = 0
        while (at < samples.size) {
            val n = minOf(480, samples.size - at)
            val block = samples.copyOfRange(at, at + n)
            chain.process(block, n)
            block.copyInto(samples, at)
            at += n
        }
        val lag = chain.latencyFrames
        val expected = run["output"].list
        for (i in x.indices) assertClose("sample $i", samples[i + lag].toDouble(), expected[i].d, tolerance = 1e-6)
        assertThat(chain.limitedFrames).isEqualTo(0L)
    }
}
