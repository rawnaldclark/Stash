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

    @Test fun `an extension with no option in the range is refused up front`() {
        assertThat(MornyeQuality.answers(jio, StreamRequest(Tier.LOSSLESS, Tier.LOSSLESS))).isFalse()
        assertThat(MornyeQuality.answers(jio, StreamRequest(Tier.HIGH, Tier.HIGH))).isTrue()
        assertThat(MornyeQuality.pick(jio, StreamRequest(Tier.LOSSLESS, Tier.LOSSLESS))).isNull()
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
