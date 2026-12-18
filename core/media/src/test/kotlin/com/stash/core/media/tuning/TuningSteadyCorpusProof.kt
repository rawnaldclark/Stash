package com.stash.core.media.tuning

import com.google.common.truth.Truth.assertThat
import com.stash.core.media.equalizer.EqPlan
import com.stash.core.media.equalizer.LoudnessState
import com.stash.core.media.equalizer.dsp.FloatDspChain
import com.stash.core.media.equalizer.dsp.PitchStageFactory
import com.stash.core.media.equalizer.dsp.SignalsmithPitchStage
import com.stash.core.model.TuningMath
import com.stash.core.model.tuning.TuningEstimator
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.ln

/**
 * The whole of Tuning's playback path on real songs, on a PC: the hold ([SongStreams], [SongShiftHold]), the
 * output chain ([FloatDspChain]) and the app's own pitch engine (the JNI library built for the desktop), with
 * five songs of different tunings played the way a listener would: a tap, two gapless joins, a skip, a seek, and
 * a song whose reading only lands while it plays.
 *
 * Runs only with
 *  - `TUNING_CORPUS`: a folder of `name@shift.f32` files (mono 44.1 kHz float: a song as recorded, `@0`, and
 *    resampled by a known number of cents), as `TuningCorpusReport` reads;
 *  - `stash_tuning` loadable (its folder on the JVM's library path: on Windows, on PATH);
 *  - `TUNING_PROOF_OUT`: where the report is written.
 * The songs aren't in the repository, so in CI this is skipped. Songs are named by letter only.
 *
 * What it asserts: the ratio applied to every buffer of a song is one ratio; the shift the chain made is the
 * shift that ratio asks for, within a cent; and a measured song played whole comes out on the 432 grid within a
 * cent.
 */
class TuningSteadyCorpusProof {

    private companion object {
        const val RATE = 44_100
        const val BUFFER = 2_048
        const val HZ = 432f
    }

    private fun load(file: File): FloatArray {
        val floats = FloatArray((file.length() / 4).toInt())
        val chunk = ByteArray(1 shl 20)
        var at = 0
        file.inputStream().use { input ->
            while (at < floats.size) {
                val got = input.readNBytes(chunk, 0, chunk.size)
                if (got <= 0) break
                ByteBuffer.wrap(chunk, 0, got - got % 4).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer().get(floats, at, got / 4)
                at += got / 4
            }
        }
        return floats
    }

    /** The app's estimator on the whole file: what measuring a finished download stores. */
    private fun read(pcm: FloatArray): TuningEstimator.Result {
        val meter = TuningEstimator.Meter(RATE)
        val block = FloatArray(1 shl 16)
        var at = 0
        while (at < pcm.size) {
            val n = minOf(block.size, pcm.size - at)
            pcm.copyInto(block, 0, at, at + n)
            meter.add(block, n)
            at += n
        }
        return meter.result()
    }

    /** How far [a] is from [b] on the 100-cent circle, signed. */
    private fun apart(a: Double, b: Double): Double {
        var d = (a - b) % 100.0
        if (d > 50.0) d -= 100.0
        if (d < -50.0) d += 100.0
        return d
    }

    private val known = HashMap<String?, SongReading>()
    private val streams = SongStreams()
    private val hold = SongShiftHold(streams, SongReadings { known[it] ?: SongReading.None(coming = false) }) { 0L }
    private val fixedLog = ArrayList<SongShiftHold.Held>()

    /** One output stream: a chain, and whose frames are coming out of it (they come out the chain's delay later). */
    private inner class Stream {
        val chain = FloatDspChain(
            { EqPlan.OFF }, { LoudnessState(enabled = false) }, { HZ },
            PitchStageFactory { rate, channels -> SignalsmithPitchStage.create(rate, channels) }, hold,
        ).apply {
            configure(RATE, 1)
            engageTuning(true)
        }
        private var preRoll = chain.latencyFrames
        private val owed = ArrayDeque<Pair<Song, IntArray>>()
        private val slice = FloatArray(BUFFER)

        /** [frames] of [song] in (null: the silence that carries the end out); as many frames out, each heard as its own song's. */
        fun write(samples: FloatArray, frames: Int, song: Song?) {
            if (song != null) {
                song.heardIn.add(samples, frames)
                owed.addLast(song to intArrayOf(frames))
            }
            chain.process(samples, frames, tail = song == null)
            var at = minOf(preRoll, frames)
            preRoll -= at
            while (at < frames && owed.isNotEmpty()) {
                val (owner, left) = owed.first()
                val n = minOf(left[0], frames - at)
                samples.copyInto(slice, 0, at, at + n)
                owner.heardOut.add(slice, n)
                at += n
                left[0] -= n
                if (left[0] == 0) owed.removeFirst()
            }
        }
    }

    private class Song(val letter: String, val pcm: FloatArray) {
        val ratios = HashSet<Float>()
        var buffers = 0

        /** The estimator on what of this song went into the chain, and on what came out of it. */
        val heardIn = TuningEstimator.Meter(RATE)
        val heardOut = TuningEstimator.Meter(RATE)
    }

    private lateinit var stream: Stream
    private var offset = 1_000L

    private fun start(song: Song, resumed: Boolean = false) {
        endStream()
        streams.onFlush()
        stream = Stream()
        offset = 1_000L
        streams.onStreamRead(offset, song.letter, fresh = true, resumed = resumed)
        streams.onOutputStream(offset)
    }

    private fun join(song: Song) {
        streams.onBuffer()
        offset += 1_000_000_000L
        streams.onStreamRead(offset, song.letter, fresh = false)
        streams.onOutputStream(offset)
    }

    /** A seek inside the playing song: Media3 empties the sink and builds a new output; the stream is the same play. */
    private fun seekInside() {
        endStream(drain = false)
        streams.onPositionReset()
        streams.onFlush()
        stream = Stream()
    }

    private var ended = true
    private fun endStream(drain: Boolean = true) {
        if (ended) return
        ended = true
        if (!drain) {
            stream.chain.release()
            return
        }
        var left = stream.chain.latencyFrames
        while (left > 0) {
            val n = minOf(BUFFER, left)
            stream.write(FloatArray(n), n, song = null)
            left -= n
        }
        stream.chain.release()
    }

    private fun play(song: Song, fromSecond: Double, toSecond: Double, afterSeconds: Double = -1.0, then: () -> Unit = {}) {
        ended = false
        val from = (fromSecond * RATE).toInt()
        val to = if (toSecond * RATE >= song.pcm.size) song.pcm.size else (toSecond * RATE).toInt()
        var at = from
        var fired = afterSeconds < 0
        val buffer = FloatArray(BUFFER)
        while (at < to) {
            if (!fired && at - from >= afterSeconds * RATE) {
                fired = true
                then()
            }
            val n = minOf(BUFFER, to - at)
            song.pcm.copyInto(buffer, 0, at, at + n)
            stream.write(buffer, n, song)
            song.ratios += stream.chain.appliedFactor
            song.buffers++
            at += n
        }
    }

    @Test fun `five real songs - a tap, two gapless joins, a skip, a seek, and a late reading`() {
        val dir = System.getenv("TUNING_CORPUS")?.let(::File)
        val report = System.getenv("TUNING_PROOF_OUT")?.let(::File)
        println("corpus proof: TUNING_CORPUS ${if (dir?.isDirectory == true) "is a folder" else "is not a folder"}, " +
            "TUNING_PROOF_OUT ${if (report != null) "set" else "not set"}, engine ${if (SignalsmithPitchStage.isAvailable) "loaded" else "not loadable"}")
        assumeTrue("TUNING_CORPUS is not a folder", dir != null && dir.isDirectory)
        assumeTrue("TUNING_PROOF_OUT is not set", report != null)
        assumeTrue("the pitch engine is not on the library path", SignalsmithPitchStage.isAvailable)
        val names = dir!!.listFiles { f -> f.name.endsWith("@0.f32") }!!.map { it.name.removeSuffix("@0.f32") }.sorted()
        fun file(index: Int, shift: String) = File(dir, "${names[index]}@$shift.f32")
        hold.onHeld = { fixedLog += it }

        // Five songs, three of them copies resampled by a known amount: songs "recorded" at other tunings.
        val a = Song("A", load(file(7, "0")))
        val b = Song("B", load(file(11, "-31.77"))) // a song already at 432
        val c = Song("C", load(file(4, "11.76")))
        val d = Song("D", load(file(0, "0")))
        val e = Song("E", load(file(12, "0")))
        val songs = listOf(a, b, c, d, e)

        // Measured when the download finished: the app's estimator on the whole file.
        val whole = songs.associateWith { read(it.pcm) }
        for (s in listOf(a, b, c, d)) known[s.letter] = SongReading.Known(whole.getValue(s).cents.toFloat(), settled = true)
        // E has no reading when it starts.

        start(a)                                       // a tap
        play(a, 0.0, Double.MAX_VALUE)
        join(b)                                        // gapless
        play(b, 0.0, Double.MAX_VALUE)
        join(c)                                        // gapless
        play(c, 0.0, 60.0)
        start(d)                                       // skipped a minute into C
        play(d, 0.0, 100.0)
        seekInside()                                   // a seek to 2:30
        play(d, 150.0, Double.MAX_VALUE)
        join(e)                                        // gapless, into a song with no reading yet
        play(e, 0.0, Double.MAX_VALUE, afterSeconds = 12.0) {
            // Twelve seconds in its reading lands (as the app used to apply it, sliding the pitch).
            known[e.letter] = SongReading.Known(whole.getValue(e).cents.toFloat(), settled = true)
        }
        endStream()

        val target = TuningMath.cents(HZ)
        val lines = ArrayList<String>()
        lines += "Tuning to A = 432 Hz (%.2f c of 440). Real songs through SongShiftHold + FloatDspChain + the app's pitch engine, %d-frame buffers.".format(target, BUFFER)
        lines += "song | how it was played | file reads (c, conf) | ratio held | buffers | distinct ratios | shift made vs asked (c) | output reads (c) | off the 432 grid (c)"
        for (s in songs) {
            val input = s.heardIn.result()
            val output = s.heardOut.result()
            val ratio = s.ratios.single()
            val asked = 1200.0 * ln(ratio.toDouble()) / ln(2.0)
            val made = apart(output.cents, input.cents)
            val shiftError = apart(made, asked)
            val offGrid = apart(output.cents, target)
            val how = when (s) {
                a -> "tap, whole"
                b -> "gapless join, whole"
                c -> "gapless join, first 60 s, then skipped"
                d -> "after the skip; seek from 1:40 to 2:30; to its end"
                else -> "gapless join, NO reading at its start (it lands 12 s in)"
            }
            lines += "%s | %s | %+.2f, %.2f | %.6f | %d | %d | %+.2f | %+.2f | %+.2f".format(
                s.letter, how, whole.getValue(s).cents, whole.getValue(s).confidence, ratio, s.buffers, s.ratios.size, shiftError, output.cents, offGrid,
            )

            // The rule: one ratio for the whole song.
            assertThat(s.ratios).hasSize(1)
            // The chain shifted by what its ratio asks, within a cent.
            assertThat(abs(shiftError)).isLessThan(1.0)
            when (s) {
                // A measured song played whole (or nearly: D lost 50 s to the seek) lands on the grid.
                a, b, d -> assertThat(abs(offGrid)).isLessThan(1.0)
                // E started with no reading: taken as a standard recording for the whole play.
                e -> assertThat(ratio).isEqualTo(TuningMath.factor(HZ, 0f))
                else -> Unit
            }
        }
        lines += "plays, as each was fixed: " + fixedLog.joinToString { "${it.key}=%+.2f c%s".format(it.cents, if (it.measured) "" else " (assumed)") }
        report!!.writeText(lines.joinToString("\n") + "\n")
        lines.forEach(::println)

        // One decision per play: A, B, C, D, E (the seek inside D is not a new one).
        assertThat(fixedLog.map { it.key }).containsExactly("A", "B", "C", "D", "E").inOrder()
    }
}
