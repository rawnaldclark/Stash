package com.stash.app.debug.usbprobe

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToLong
import kotlin.math.sin

/**
 * DEBUG BUILDS ONLY. The probe's test tone: a 1 kHz sine at -20 dBFS (a tenth of full scale at its peaks), the same
 * in every channel, as little-endian PCM (24-bit packed in 3 bytes), fading in and out so it neither starts nor ends
 * with a click.
 *
 * HEARING SAFETY: somebody may have headphones on. Every tone is at [LEVEL_DBFS] and [ProbeToneTest] fails if that is
 * raised. The one exception is the guided test, which plays a tone again one step louder when its listener has said
 * they heard NOTHING at the level before ([ProbePlan.louder]), up to [LOUDEST_DBFS]: from inaudible, one step is
 * still quiet, whatever a DAC claims about its volume. The driver's own first-start level (-40 dB on the DAC's volume
 * control, or -30 dB of software gain) comes on top of all of it.
 */
internal class ProbeTone(
    val sampleRate: Int,
    val bits: Int,
    val channels: Int,
    val totalFrames: Long,
    val levelDbfs: Double = LEVEL_DBFS,
) {
    init {
        require(bits == 16 || bits == 24 || bits == 32) { "$bits-bit is not 16, 24 or 32" }
        require(channels in 1..8) { "$channels channels" }
        require(sampleRate in ProbePlan.MIN_RATE..ProbePlan.MAX_RATE) { "$sampleRate Hz" }
        require(totalFrames >= 0) { "$totalFrames frames" }
        check(LEVEL_DBFS <= -20.0 && LOUDEST_DBFS <= -6.0) { "the probe's levels were raised" }
        require(levelDbfs <= LOUDEST_DBFS) { "a tone at $levelDbfs dBFS is louder than $LOUDEST_DBFS" }
    }

    val bytesPerSample: Int = bits / 8
    val frameBytes: Int = bytesPerSample * channels

    /** The largest sample value of the format. */
    val fullScale: Long = (1L shl (bits - 1)) - 1

    private val amplitude: Double = fullScale * 10.0.pow(levelDbfs / 20.0)
    private val fadeFrames: Long = min(sampleRate.toLong() * FADE_MS / 1000, totalFrames / 2)

    /** The next frame [next] will write. */
    var position: Long = 0
        private set

    /** The value of every channel in frame [frame]. */
    fun sample(frame: Long): Long {
        if (frame < 0 || frame >= totalFrames) return 0
        // The phase from whole numbers, so that it is as exact after an hour as in the first cycle.
        val phase = 2.0 * PI * ((frame * FREQUENCY_HZ) % sampleRate) / sampleRate
        return (amplitude * envelope(frame) * sin(phase)).roundToLong()
    }

    /** 0 at both ends of the tone, 1 in between, with a raised cosine of [FADE_MS] at each end. */
    private fun envelope(frame: Long): Double {
        if (fadeFrames <= 0) return 1.0
        val fromEnd = totalFrames - 1 - frame
        val nearest = min(frame, fromEnd)
        return if (nearest >= fadeFrames) 1.0 else 0.5 * (1.0 - cos(PI * nearest / fadeFrames))
    }

    /** Writes the next whole frames into [buffer] from its start; the frames written, 0 when the tone is over. */
    fun next(buffer: ByteArray): Int {
        val frames = min((buffer.size / frameBytes).toLong(), totalFrames - position).toInt()
        var at = 0
        for (i in 0 until frames) {
            val value = sample(position + i)
            for (c in 0 until channels) {
                for (b in 0 until bytesPerSample) {
                    buffer[at++] = (value shr (8 * b)).toByte()
                }
            }
        }
        position += frames
        return frames
    }

    companion object {
        /** The level of the tone's peaks, relative to full scale. Never raise it (see the class note). */
        const val LEVEL_DBFS = -20.0

        /** The loudest a tone gets, step by step, for a listener who keeps hearing nothing. Never raise it either. */
        const val LOUDEST_DBFS = -6.0
        const val FREQUENCY_HZ = 1000L
        const val FADE_MS = 30L
    }
}
