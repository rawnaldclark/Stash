package com.stash.core.addons

import com.google.common.truth.Truth.assertThat
import com.stash.addons.contract.StreamRequest
import com.stash.addons.contract.Tier
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.Test

class MornyeQualityTest {
    private fun options(json: String) = Json.parseToJsonElement(json)

    private val jio = options(
        """[{"id":"AAC_320","kind":"lossy","label":"AAC 320 kbps"},{"id":"AAC_160","kind":"lossy","label":"AAC 160 kbps"},
        {"id":"AAC_96","kind":"lossy","label":"AAC 96 kbps"},{"id":"AAC_12","kind":"lossy","label":"AAC 12 kbps"}]""",
    )
    private val qobuz = options(
        """[{"id":"MP3_320","kind":"lossy","label":"MP3 320"},{"id":"FLAC_16","kind":"lossless","label":"FLAC 16-bit"},
        {"id":"FLAC_24","kind":"lossless","label":"Hi-Res FLAC 24-bit"},{"id":"ATMOS","kind":"lossy","label":"Dolby Atmos"}]""",
    )

    @Test fun `options are read as tiers and spatial ones are left out`() {
        assertThat(MornyeQuality.tiersOf(jio)).containsExactly(Tier.LOW, Tier.HIGH).inOrder()
        assertThat(MornyeQuality.tiersOf(qobuz)).containsExactly(Tier.HIGH, Tier.LOSSLESS, Tier.HIRES).inOrder()
        assertThat(MornyeQuality.tiersOf(options("[]"))).containsExactly(Tier.HIGH)
    }

    @Test fun `the highest option inside the asked range is the one asked for`() {
        assertThat(MornyeQuality.pick(jio, StreamRequest(Tier.HIGH, Tier.HIGH))).isEqualTo("AAC_320")
        assertThat(MornyeQuality.pick(jio, StreamRequest(Tier.LOW, Tier.LOW))).isEqualTo("AAC_160")
        assertThat(MornyeQuality.pick(qobuz, StreamRequest(Tier.HIRES, Tier.LOSSLESS))).isEqualTo("FLAC_24")
        assertThat(MornyeQuality.pick(qobuz, StreamRequest(Tier.LOSSLESS, Tier.LOSSLESS))).isEqualTo("FLAC_16")
    }

    @Test fun `a song kept is a FLAC option where there is one, and ALAC only where there is no other`() {
        val apple = options(
            """[{"id":"ALAC_LOSSLESS","label":"ALAC Lossless (Beta)","description":"Apple Lossless, still in testing","kind":"lossless"},
            {"id":"DOLBY_ATMOS","label":"Dolby Atmos","kind":"spatial"},{"id":"AAC_256","label":"AAC 256 kbps","kind":"lossy"}]""",
        )
        val request = StreamRequest(Tier.HIRES, Tier.LOSSLESS)
        assertThat(MornyeQuality.pick(apple, request, forKeeping = true)).isEqualTo("ALAC_LOSSLESS")
        assertThat(MornyeQuality.pick(apple, request)).isEqualTo("ALAC_LOSSLESS")
        val both = options("""[{"id":"ALAC_24","kind":"lossless","label":"ALAC 24-bit"},{"id":"FLAC_16","kind":"lossless","label":"FLAC 16-bit"}]""")
        assertThat(MornyeQuality.pick(both, request, forKeeping = true)).isEqualTo("FLAC_16")
        assertThat(MornyeQuality.pick(both, request)).isEqualTo("ALAC_24")
    }

    @Test fun `an extension with no option in the range gets none picked`() {
        assertThat(MornyeQuality.pick(jio, StreamRequest(Tier.LOSSLESS, Tier.LOSSLESS))).isNull()
        assertThat(MornyeQuality.pick(jio, StreamRequest(Tier.HIGH, Tier.HIGH))).isEqualTo("AAC_320")
    }

    @Test fun `within a tier the best option wins, whatever order the list is in`() {
        val lossy = options("""[{"id":"AAC_96","kind":"lossy","label":"AAC 96 kbps"},{"id":"AAC_160","kind":"lossy","label":"AAC 160 kbps"},{"id":"AAC_48","kind":"lossy","label":"AAC 48 kbps"}]""")
        assertThat(MornyeQuality.pick(lossy, StreamRequest(Tier.LOW, Tier.LOW))).isEqualTo("AAC_160")
        val flac = options(
            """[{"id":"FLAC_16_44","kind":"lossless","label":"FLAC 16-bit 44.1 kHz"},{"id":"FLAC_24_192","kind":"lossless","label":"FLAC 24-bit 192 kHz"},
            {"id":"FLAC_24_96","kind":"lossless","label":"FLAC 24-bit 96 kHz"}]""",
        )
        assertThat(MornyeQuality.pick(flac, StreamRequest(Tier.HIRES, Tier.HIRES))).isEqualTo("FLAC_24_192")
        // Two options of one tier that say nothing to tell them apart: the list's order.
        val plain = options("""[{"id":"A","kind":"lossless"},{"id":"B","kind":"lossless"}]""")
        assertThat(MornyeQuality.pick(plain, StreamRequest(Tier.LOSSLESS, Tier.LOSSLESS))).isEqualTo("A")
    }

    @Test fun `CD and hi-res words make an option lossless`() {
        fun tier(json: String) = MornyeQuality.tierOf(Json.parseToJsonElement(json))
        assertThat(tier("""{"id":"cd","label":"CD quality"}""")).isEqualTo(Tier.LOSSLESS)
        assertThat(tier("""{"id":"HI_RES","label":"Hi-Res"}""")).isEqualTo(Tier.HIRES)
        assertThat(tier("""{"id":"hires","label":"Studio"}""")).isEqualTo(Tier.HIRES)
        assertThat(tier("""{"id":"HI RES","label":"max"}""")).isEqualTo(Tier.HIRES)
        // Not a word of CD or hi-res at all.
        assertThat(tier("""{"id":"ACDC_320","kind":"lossy","label":"MP3 320 kbps"}""")).isEqualTo(Tier.HIGH)
    }

    @Test fun `preparation keeps ten seconds of the resolve deadline for the sources after it`() {
        assertThat(EngineMornyeTransport.prepareBudgetMs(null)).isEqualTo(20_000)
        assertThat(EngineMornyeTransport.prepareBudgetMs(45_000)).isEqualTo(20_000)
        assertThat(EngineMornyeTransport.prepareBudgetMs(25_000)).isEqualTo(15_000)
        assertThat(EngineMornyeTransport.prepareBudgetMs(10_000)).isEqualTo(0)
        assertThat(EngineMornyeTransport.prepareBudgetMs(3_000)).isAtMost(0)
    }

    @Test fun `the deadline in the context counts down from when it began`() = runBlocking<Unit> {
        val deadline = ResolveDeadline(45_000, startedNanos = 0)
        assertThat(deadline.remainingMs(nanoTime = 5_000_000_000)).isEqualTo(40_000)
    }
}
