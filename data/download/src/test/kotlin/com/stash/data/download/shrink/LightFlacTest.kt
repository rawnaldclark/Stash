package com.stash.data.download.shrink

import com.google.common.truth.Truth.assertThat
import org.junit.Test
import java.io.ByteArrayOutputStream
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.random.Random

/** The light FLAC's rounding. Against its Python original it was compared on real songs (0 of 24 million samples differ). */
class LightFlacTest {
    private val rate = 44_100

    private fun light(sound: ByteArray, channels: Int = 2, pieces: () -> Int = { 8192 }): ByteArray {
        val out = ByteArrayOutputStream()
        val light = LightFlac(rate, channels) { bytes, n -> out.write(bytes, 0, n) }
        var at = 0
        while (at < sound.size) {
            val n = pieces().coerceAtMost(sound.size - at)
            light.feed(sound.copyOfRange(at, at + n), n)
            at += n
        }
        light.finish()
        return out.toByteArray()
    }

    private fun bytes(samples: ShortArray) = ByteArray(samples.size * 2) { i -> (samples[i / 2].toInt() shr (8 * (i % 2))).toByte() }
    private fun samples(bytes: ByteArray) = ShortArray(bytes.size / 2) { ((bytes[2 * it + 1].toInt() shl 8) or (bytes[2 * it].toInt() and 0xFF)).toShort() }

    /** Stereo noise, [level] of full scale, with a tone over it. */
    private fun music(seconds: Double, level: Double, random: Random = Random(1)) = ShortArray((seconds * rate).toInt() * 2) { i ->
        val tone = 0.1 * level * sin(2 * PI * 440 * (i / 2) / rate)
        ((tone + level * (random.nextDouble() * 2 - 1)) * 32_767).toInt().coerceIn(-32_768, 32_767).toShort()
    }

    /** The low bits that are zero in all of a block's samples, for each block of each channel. */
    private fun zeroBits(samples: ShortArray, channels: Int = 2): List<Int> = buildList {
        for (block in 0 until samples.size / channels / LightFlac.BLOCK) for (c in 0 until channels) {
            var all = 0
            for (f in 0 until LightFlac.BLOCK) all = all or samples[(block * LightFlac.BLOCK + f) * channels + c].toInt()
            add(if (all == 0) 16 else Integer.numberOfTrailingZeros(all))
        }
    }

    @Test fun `loud noise loses its lowest bits, and no more than that`() {
        val before = music(3.0, 0.5)
        val after = samples(light(bytes(before)))

        assertThat(after.size).isEqualTo(before.size)
        assertThat(zeroBits(after).average()).isGreaterThan(3.0)
        val error = sqrt(before.indices.sumOf { (before[it] - after[it]).toDouble().let { d -> d * d } } / before.size)
        val sound = sqrt(before.sumOf { it.toDouble() * it } / before.size)
        assertThat(20 * log10(sound / error)).isGreaterThan(20.0)
    }

    @Test fun `silence and the quietest sound come out as they went in`() {
        val silence = bytes(ShortArray(rate))
        assertThat(light(silence)).isEqualTo(silence)
        val faint = bytes(ShortArray(rate) { (it % 3 - 1).toShort() })
        assertThat(light(faint)).isEqualTo(faint)
    }

    @Test fun `how the sound is handed over makes no difference`() {
        val sound = bytes(music(2.0, 0.3))
        val whole = light(sound)
        val random = Random(7)
        // Odd pieces too, which split a sample in two.
        assertThat(light(sound) { random.nextInt(1, 5_000) }).isEqualTo(whole)
        assertThat(light(sound) { sound.size }).isEqualTo(whole)
    }

    @Test fun `any length comes out at that length, short ones too`() {
        for (frames in listOf(0, 1, 511, 512, 513, 1_025, 40_000)) for (channels in 1..2) {
            val sound = bytes(ShortArray(frames * channels) { ((it * 7919) % 20_000 - 10_000).toShort() })
            assertThat(light(sound, channels).size).isEqualTo(sound.size)
        }
    }

    @Test fun `rounding up at the top of the scale doesn't wrap around`() {
        val random = Random(3)
        val loud = ShortArray(rate * 2) { if (random.nextBoolean()) Short.MAX_VALUE else Short.MIN_VALUE }
        val after = samples(light(bytes(loud)))
        for (i in loud.indices) assertThat(abs(loud[i] - after[i])).isLessThan(1 shl 12)
    }

    @Test fun `a louder floor allows more bits, up to twelve`() {
        val bits = (-4..40).map { LightFlac.bitsToDrop(Math.pow(10.0, it / 2.0)) }
        assertThat(bits).isInOrder()
        assertThat(bits.first()).isEqualTo(0)
        assertThat(bits.max()).isAtMost(12)
        assertThat(LightFlac.bitsToDrop(0.0)).isEqualTo(0)
    }
}
