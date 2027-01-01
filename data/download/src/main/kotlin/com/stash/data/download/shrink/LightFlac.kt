package com.stash.data.download.shrink

import kotlin.math.PI
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

/**
 * Makes a light FLAC of 16-bit sound: in each piece of 512 samples it rounds off the lowest bits that are quieter than
 * the quietest part of the music around it, between 20 Hz and 16 kHz. FLAC then stores the emptied bits for nothing (it
 * counts a block's always-zero bits once), which takes about a quarter off a CD-quality song and 60% off a 24-bit one.
 *
 * Rounding to steps of `2^b` adds noise of power `4^b / 12`, spread evenly over the spectrum. The music's power is
 * measured in long windows (1024 samples, for the tone of it) and short ones (64, for the gaps around a drum hit), and
 * `b` is the most whose noise stays at or under the lowest of it. A piece with silence in it keeps every bit, and so
 * does a fade's end. Nothing is filtered or resampled. The idea is lossyWAV's.
 *
 * Feed it interleaved little-endian samples with [feed], then [finish]; what comes out, in order, goes to [out]. Uses a
 * fixed amount of memory whatever the song's length. One or two channels.
 */
internal class LightFlac(
    private val rateHz: Int,
    private val channels: Int,
    private val out: (bytes: ByteArray, length: Int) -> Unit,
) {
    init {
        require(channels in 1..2) { "$channels channels" }
    }

    /** The music being looked at: [LEAD] frames before the next piece, then the pieces, then [LOOK] after the last. */
    private val sound = ShortArray((LEAD + CHUNK + LOOK) * channels)
    private var filled = LEAD * channels
    private val bytes = ByteArray(CHUNK * channels * 2)
    private var lowByte = -1

    private val long = Window(1024, rateHz, smooth = 3)
    private val short = Window(64, rateHz, smooth = 1)
    private val quietest = DoubleArray(CHUNK / BLOCK)

    /** Bits dropped, summed over the pieces, and how many pieces: for the tests and the log. */
    var droppedBits = 0L
        private set
    var pieces = 0L
        private set

    fun feed(data: ByteArray, length: Int) {
        var i = 0
        if (lowByte >= 0 && length > 0) {
            add(((data[i++].toInt() shl 8) or lowByte).toShort())
            lowByte = -1
        }
        while (i + 1 < length) {
            add(((data[i + 1].toInt() shl 8) or (data[i].toInt() and 0xFF)).toShort())
            i += 2
        }
        if (i < length) lowByte = data[i].toInt() and 0xFF
    }

    fun finish() {
        val frames = filled / channels - LEAD
        if (frames > 0) {
            val blocks = (frames + BLOCK - 1) / BLOCK
            sound.fill(0, filled, min(sound.size, (LEAD + blocks * BLOCK + LOOK) * channels))
            round(blocks, frames)
        }
        filled = 0
    }

    private fun add(sample: Short) {
        sound[filled++] = sample
        if (filled == sound.size) {
            round(CHUNK / BLOCK, CHUNK)
            sound.copyInto(sound, 0, CHUNK * channels, sound.size)
            filled = (LEAD + LOOK) * channels
        }
    }

    private fun round(blocks: Int, frames: Int) {
        // The long windows start every half piece, and a piece is touched by three of them; so neighbours share one.
        var last = long.quietest(sound, channels, 0)
        for (b in 0 until blocks) {
            val start = LEAD + b * BLOCK
            val middle = long.quietest(sound, channels, start - 512)
            val next = long.quietest(sound, channels, start - 256)
            var low = min(last, min(middle, next))
            last = next
            var at = start
            while (at < start + BLOCK) {
                low = min(low, short.quietest(sound, channels, at))
                at += 32
            }
            quietest[b] = low
        }
        var n = 0
        for (b in 0 until blocks) {
            val drop = bitsToDrop(quietest[b])
            droppedBits += drop
            pieces++
            val step = 1 shl drop
            val from = (LEAD + b * BLOCK) * channels
            val to = min((LEAD + b * BLOCK + BLOCK) * channels, (LEAD + frames) * channels)
            for (i in from until to) {
                var v = sound[i].toInt()
                if (drop > 0) {
                    v = Math.rint(v.toDouble() / step).toInt() * step
                    if (v > Short.MAX_VALUE) v -= step
                }
                bytes[n++] = v.toByte()
                bytes[n++] = (v shr 8).toByte()
            }
        }
        out(bytes, n)
    }

    /** The quietest part of the spectrum in windows of [size] samples. */
    private class Window(private val size: Int, rateHz: Int, private val smooth: Int) {
        private val fft = Fft(size)
        private val shape = DoubleArray(size) { 0.5 - 0.5 * cos(2 * PI * it / size) }
        private val from = maxOf(1, ceil(20.0 * size / rateHz).toInt())
        private val to = (min(16_000.0, rateHz / 2 * 0.98) * size / rateHz).toInt()

        /** Turns a sum of [smooth] bins into the power of a sample: white noise of variance v reads v. */
        private val scale = 1.0 / (shape.sumOf { it * it } * smooth)
        private val re = DoubleArray(size)
        private val im = DoubleArray(size)

        /** The lowest power per sample, of either channel, in the window that starts at frame [at]. */
        fun quietest(sound: ShortArray, channels: Int, at: Int): Double {
            var i = at * channels
            // Two channels go through one transform, as its real and imaginary parts.
            if (channels == 2) {
                for (k in 0 until size) {
                    re[k] = sound[i] * shape[k]
                    im[k] = sound[i + 1] * shape[k]
                    i += 2
                }
            } else {
                for (k in 0 until size) {
                    re[k] = sound[i++] * shape[k]
                    im[k] = 0.0
                }
            }
            fft.run(re, im)
            var low = Double.MAX_VALUE
            var a2 = 0.0; var a1 = 0.0
            var b2 = 0.0; var b1 = 0.0
            for (k in from..to) {
                val m = size - k
                val a: Double
                val b: Double
                if (channels == 2) {
                    val ar = re[k] + re[m]; val ai = im[k] - im[m]
                    val br = im[k] + im[m]; val bi = re[m] - re[k]
                    a = (ar * ar + ai * ai) * 0.25
                    b = (br * br + bi * bi) * 0.25
                } else {
                    a = re[k] * re[k] + im[k] * im[k]
                    b = a
                }
                if (smooth == 1) {
                    if (a < low) low = a
                    if (b < low) low = b
                } else {
                    if (k >= from + 2) {
                        val sa = a + a1 + a2
                        val sb = b + b1 + b2
                        if (sa < low) low = sa
                        if (sb < low) low = sb
                    }
                    a2 = a1; a1 = a
                    b2 = b1; b1 = b
                }
            }
            return low * scale
        }
    }

    /** An in-place transform of [size] complex numbers, a power of two. */
    private class Fft(private val size: Int) {
        private val cosines = DoubleArray(size / 2) { cos(2 * PI * it / size) }
        private val sines = DoubleArray(size / 2) { -sin(2 * PI * it / size) }
        private val swaps: IntArray = run {
            val bits = Integer.numberOfTrailingZeros(size)
            (0 until size).flatMap { i ->
                val j = Integer.reverse(i) ushr (32 - bits)
                if (j > i) listOf(i, j) else emptyList()
            }.toIntArray()
        }

        fun run(re: DoubleArray, im: DoubleArray) {
            var s = 0
            while (s < swaps.size) {
                val i = swaps[s]; val j = swaps[s + 1]
                val r = re[i]; re[i] = re[j]; re[j] = r
                val m = im[i]; im[i] = im[j]; im[j] = m
                s += 2
            }
            // The first two rounds need no multiplying.
            var i = 0
            while (i < size) {
                val r0 = re[i] + re[i + 1]; val r1 = re[i] - re[i + 1]
                val r2 = re[i + 2] + re[i + 3]; val r3 = re[i + 2] - re[i + 3]
                val m0 = im[i] + im[i + 1]; val m1 = im[i] - im[i + 1]
                val m2 = im[i + 2] + im[i + 3]; val m3 = im[i + 2] - im[i + 3]
                re[i] = r0 + r2; im[i] = m0 + m2
                re[i + 2] = r0 - r2; im[i + 2] = m0 - m2
                re[i + 1] = r1 + m3; im[i + 1] = m1 - r3
                re[i + 3] = r1 - m3; im[i + 3] = m1 + r3
                i += 4
            }
            var half = 4
            while (half < size) {
                val step = size / (half * 2)
                var start = 0
                while (start < size) {
                    var t = 0
                    for (k in start until start + half) {
                        val c = cosines[t]; val d = sines[t]
                        val o = k + half
                        val r = re[o] * c - im[o] * d
                        val m = re[o] * d + im[o] * c
                        re[o] = re[k] - r; im[o] = im[k] - m
                        re[k] += r; im[k] += m
                        t += step
                    }
                    start += half * 2
                }
                half *= 2
            }
        }
    }

    companion object {
        /** A piece, and the FLAC block that holds it: each has one count of emptied bits. */
        const val BLOCK = 512

        /** How far back the first window of a piece reaches, and how far past its end the last one does. */
        private const val LEAD = 768
        private const val LOOK = 256
        private const val CHUNK = 64 * BLOCK
        private const val MOST_BITS = 12

        /** The most bits whose rounding noise (`4^b / 12`) is no more than [power]. */
        internal fun bitsToDrop(power: Double): Int {
            val room = 12 * power
            return if (room < 1) 0 else min(MOST_BITS, Math.getExponent(room) shr 1)
        }
    }
}
