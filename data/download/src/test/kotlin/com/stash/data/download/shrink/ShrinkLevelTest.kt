package com.stash.data.download.shrink

import com.google.common.truth.Truth.assertThat
import com.stash.core.data.db.dao.ShrinkableTrack
import com.stash.data.download.lossless.FlacRateLimit.Format
import com.stash.data.download.lossless.LosslessQualityTier
import org.junit.Test

class ShrinkLevelTest {
    private fun goal(level: ShrinkLevel, rate: Int, bits: Int, channels: Int = 2, shrunkTo: String? = null) =
        level.goalFor(FlacHead(Format(rate, bits), channels, 0), shrunkTo)

    @Test fun `a limit changes only the songs above it`() {
        assertThat(goal(ShrinkLevel.KHZ_48, 192_000, 24)).isEqualTo(ShrinkGoal.Limit(Format(48_000, 24)))
        assertThat(goal(ShrinkLevel.KHZ_48, 88_200, 24)).isEqualTo(ShrinkGoal.Limit(Format(44_100, 24)))
        assertThat(goal(ShrinkLevel.KHZ_48, 48_000, 24)).isNull()
        assertThat(goal(ShrinkLevel.KHZ_48, 44_100, 16)).isNull()
        assertThat(goal(ShrinkLevel.KHZ_96, 192_000, 24)).isEqualTo(ShrinkGoal.Limit(Format(96_000, 24)))
        assertThat(goal(ShrinkLevel.KHZ_96, 96_000, 24)).isNull()
        assertThat(goal(ShrinkLevel.CD, 44_100, 24)).isEqualTo(ShrinkGoal.Limit(Format(44_100, 16)))
        assertThat(goal(ShrinkLevel.CD, 44_100, 16)).isNull()
    }

    @Test fun `light FLAC and Opus take every song, once`() {
        assertThat(goal(ShrinkLevel.LIGHT, 44_100, 16)).isEqualTo(ShrinkGoal.Light(44_100))
        assertThat(goal(ShrinkLevel.LIGHT, 48_000, 24)).isEqualTo(ShrinkGoal.Light(48_000))
        assertThat(goal(ShrinkLevel.LIGHT, 96_000, 24)).isEqualTo(ShrinkGoal.Light(48_000))
        assertThat(goal(ShrinkLevel.LIGHT, 176_400, 24)).isEqualTo(ShrinkGoal.Light(44_100))
        assertThat(goal(ShrinkLevel.LIGHT, 44_100, 16, shrunkTo = "LIGHT")).isNull()
        assertThat(goal(ShrinkLevel.LIGHT, 44_100, 16, shrunkTo = "CD")).isEqualTo(ShrinkGoal.Light(44_100))
        assertThat(goal(ShrinkLevel.LIGHT, 44_100, 16, shrunkTo = "FULL")).isEqualTo(ShrinkGoal.Light(44_100))
        assertThat(goal(ShrinkLevel.OPUS, 44_100, 16, shrunkTo = "LIGHT")).isEqualTo(ShrinkGoal.Opus)
    }

    @Test fun `a light file is not put through a limit, which would undo its saving`() {
        assertThat(goal(ShrinkLevel.CD, 48_000, 16, shrunkTo = "LIGHT")).isNull()
        assertThat(goal(ShrinkLevel.KHZ_48, 48_000, 16, shrunkTo = "LIGHT")).isNull()
    }

    @Test fun `surround songs keep their channels`() {
        assertThat(goal(ShrinkLevel.LIGHT, 96_000, 24, channels = 6)).isNull()
        assertThat(goal(ShrinkLevel.OPUS, 96_000, 24, channels = 6)).isNull()
        assertThat(goal(ShrinkLevel.KHZ_48, 96_000, 24, channels = 6)).isEqualTo(ShrinkGoal.Limit(Format(48_000, 24)))
        // Found out once, by either level: then neither offers it again (a plan doesn't know the channels), and the limits still do.
        assertThat(goal(ShrinkLevel.LIGHT, 96_000, 24, shrunkTo = ShrinkLevel.SURROUND)).isNull()
        assertThat(goal(ShrinkLevel.OPUS, 96_000, 24, shrunkTo = ShrinkLevel.SURROUND)).isNull()
        assertThat(goal(ShrinkLevel.KHZ_48, 96_000, 24, shrunkTo = ShrinkLevel.SURROUND)).isEqualTo(ShrinkGoal.Limit(Format(48_000, 24)))
    }

    @Test fun `a DAC is offered what it can play, and nothing when it plays everything`() {
        assertThat(listOf(44_100, 48_000, 96_000, 192_000, 384_000).map(ShrinkLevel::forDac))
            .containsExactly(ShrinkLevel.CD, ShrinkLevel.KHZ_48, ShrinkLevel.KHZ_96, null, null).inOrder()
        // And it is the FLAC quality the same DAC is matched with.
        for (rate in listOf(44_100, 48_000, 96_000)) assertThat(ShrinkLevel.forDac(rate)!!.tier).isEqualTo(LosslessQualityTier.forDac(rate))
    }

    @Test fun `names are read back, and an unknown one is none`() {
        assertThat(ShrinkLevel.entries.map { it.name }).containsExactly("KHZ_96", "KHZ_48", "CD", "LIGHT", "OPUS").inOrder()
        for (level in ShrinkLevel.entries) assertThat(ShrinkLevel.of(level.name)).isEqualTo(level)
        assertThat(ShrinkLevel.of("SOMETHING_NEW")).isNull()
        assertThat(ShrinkLevel.of(null)).isNull()
    }

    @Test fun `each level makes a song smaller than the one before, where it changes it`() {
        for ((rate, bits) in listOf(44_100 to 16, 44_100 to 24, 48_000 to 16, 48_000 to 24, 88_200 to 24, 96_000 to 24, 192_000 to 24)) {
            val sizes = ShrinkLevel.entries.mapNotNull { ShrinkEstimate.after(song(1, rate, bits), it) }
            assertThat(sizes).isNotEmpty()
            assertThat(sizes).isInOrder(reverseOrder<Long>())
            assertThat(sizes.max()).isLessThan(MB * 50)
        }
        // A song whose rate nobody knows yet promises nothing.
        for (level in ShrinkLevel.entries) assertThat(ShrinkEstimate.after(song(1, 96_000, 24).copy(sampleRateHz = null), level)).isNull()
    }

    @Test fun `a plan takes the songs that give most back first, and a shared file once`() {
        val songs = listOf(song(1, 96_000, 24, mb = 80), song(2, 44_100, 16, mb = 90), song(3, 192_000, 24, mb = 200), song(4, 96_000, 24, mb = 80).copy(filePath = "/1"))
        val plan = LibraryShrinker.planOf(ShrinkLevel.KHZ_48, songs)
        assertThat(plan.songs.map { it.id }).containsExactly(3L, 1L).inOrder()
        assertThat(plan.fromBytes).isEqualTo(280 * MB)
        assertThat(plan.freedBytes).isEqualTo(plan.fromBytes - plan.toBytes)
        assertThat(plan.freedBytes / MB).isIn(170L..175L)
    }

    private fun song(id: Long, rate: Int, bits: Int, mb: Long = 50) = ShrinkableTrack(
        id, "Song $id", "Artist", "Album", null, null, "/$id", mb * MB, 240_000, rate, bits, null,
    )

    private companion object {
        const val MB = 1024L * 1024
    }
}
