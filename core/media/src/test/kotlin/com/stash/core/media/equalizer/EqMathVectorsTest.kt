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
 * The shared equalizer vectors of stash-eq v1. `src/test/resources/eq/eq-vectors.json` is a byte-for-byte copy of the
 * file stash-desktop writes from its reference engine (`crates/stash-core/src/eq/vectors.rs`, from `eq.rs`); the
 * desktop, the web player and this copy pin the same SHA-256. A change lands in all three repos at once, or in none.
 *
 * [EqMath] must give the file's numbers to 1e-9 (relative above 1: another platform's last bit in sin, cos or pow is
 * not a failure): every filter's coefficients at every rate, which filters a rate leaves out, each case's curve, its
 * highest point at each rate, its room and its preamp gain; and the burst's samples to 1e-6, through EqMath's own
 * coefficients and room and through the Android chain that plays them.
 *
 * Not checked here: the file's `smoothing` section, which is eq.rs's command protocol for the desktop's player (send,
 * wait, write). Android glides its own way in the same order (FloatDspChainEqTest); what links the two is checked
 * below: Android's shelf is never one of the "steep" ones that order needs more room for.
 */
class EqMathVectorsTest {

    private companion object {
        /** The SHA-256 of eq-vectors.json, as stash-desktop's `the_committed_vectors_are_what_eq_rs_computes` pins it. */
        const val EQ_VECTORS_SHA256 = "4355a56b821599af7fe76f82a24d883293e3f5745269cdedbb6fbc5f936d6a52"
    }

    private val bytes: ByteArray =
        requireNotNull(javaClass.getResourceAsStream("/eq/eq-vectors.json")) { "missing test resource eq/eq-vectors.json" }.use { it.readBytes() }
    private val v: JsonElement = Json.parseToJsonElement(bytes.toString(Charsets.UTF_8))

    private operator fun JsonElement.get(k: String): JsonElement = jsonObject[k] ?: JsonNull
    private val JsonElement.d: Double get() = jsonPrimitive.double
    private val JsonElement.s: String get() = jsonPrimitive.content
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
        assertThat(v["version"].jsonPrimitive.int).isEqualTo(1)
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
}
