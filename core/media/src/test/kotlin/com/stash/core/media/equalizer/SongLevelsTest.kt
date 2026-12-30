package com.stash.core.media.equalizer

import com.google.common.truth.Truth.assertThat
import com.stash.core.media.equalizer.dsp.FloatDspChain
import com.stash.core.media.tuning.SongStreams
import com.stash.core.model.StatedLevel
import kotlin.math.abs
import kotlin.math.pow
import kotlinx.coroutines.test.runTest
import org.junit.Test

/**
 * A song's loudness gain: where it comes from ([SongLevelBook]) and that a play keeps the one it started with
 * ([SongLevelHold]).
 */
class SongLevelsTest {
    private val rows = HashMap<Long, MeasuredLevel>()
    private val book = SongLevelBook { rows[it] }

    private fun SongLevelBook.db(key: String): Float? = gain(key)?.db

    // --- how much ---

    @Test fun `a stream louder than the target is turned down to it`() {
        assertThat(computeGain(StatedLevel(lufs = -8f))).isWithin(1e-4f).of(-6f)
        assertThat(computeGain(StatedLevel(lufs = -8f, peakDbfs = 0f))).isWithin(1e-4f).of(-6f)
    }

    @Test fun `a quiet stream is raised only as far as its peak leaves room`() {
        assertThat(computeGain(StatedLevel(lufs = -20f, peakDbfs = -4f))).isWithin(1e-4f).of(3f)
        assertThat(computeGain(StatedLevel(lufs = -20f, peakDbfs = -12f))).isWithin(1e-4f).of(6f)
    }

    @Test fun `a stream whose peak nobody gives is never raised`() {
        for (lufs in listOf(-14f, -16f, -20f, -35f)) {
            assertThat(computeGain(StatedLevel(lufs))).isAtMost(0f)
            // The same as a file that reaches full scale.
            assertThat(computeGain(StatedLevel(lufs))).isEqualTo(computeGain(lufs, 0f))
        }
    }

    @Test fun `a stream never goes further than a measured file may`() {
        assertThat(computeGain(StatedLevel(lufs = 0f))).isWithin(1e-4f).of(-14f)
        assertThat(computeGain(StatedLevel(lufs = -40f, peakDbfs = -30f))).isEqualTo(12f)
    }

    // --- from where ---

    @Test fun `nothing is known until the song's row was read`() = runTest {
        book.heard(1, StatedLevel(-8f))
        assertThat(book.db("1")).isNull()
        assertThat(book.read(1)).isFalse()
        assertThat(book.db("1")).isWithin(1e-4f).of(-6f)
    }

    @Test fun `our own measurement wins over the service's word`() = runTest {
        rows[1] = MeasuredLevel(lufs = -10f, peakDbfs = 0f)
        assertThat(book.read(1)).isTrue()
        book.heard(1, StatedLevel(-6f))
        assertThat(book.db("1")).isWithin(1e-4f).of(-4f)
    }

    @Test fun `a row with no measurement, or a failed one, leaves it to the service`() = runTest {
        rows[1] = MeasuredLevel(null, null)
        rows[2] = MeasuredLevel(Float.NaN, null)
        for (id in 1L..2L) {
            book.read(id)
            book.heard(id, StatedLevel(-9f))
            assertThat(book.db("$id")).isWithin(1e-4f).of(-5f)
        }
    }

    @Test fun `a file, or a service that says nothing, clears what another stream said`() = runTest {
        rows[1] = MeasuredLevel(null, null)
        book.read(1)
        book.heard(1, StatedLevel(-9f))
        assertThat(book.isStated(1)).isTrue()
        book.heard(1, null)
        assertThat(book.isStated(1)).isFalse()
        assertThat(book.db("1")).isEqualTo(0f)
    }

    @Test fun `a file measured since the last play is found by reading again`() = runTest {
        rows[1] = MeasuredLevel(null, null)
        book.read(1)
        assertThat(book.db("1")).isEqualTo(0f)
        rows[1] = MeasuredLevel(-11f, 0f)
        book.read(1)
        assertThat(book.db("1")).isWithin(1e-4f).of(-3f)
    }

    @Test fun `a Listen Together recording has no level here`() = runTest {
        book.read(1)
        assertThat(book.db("pin:yt:abc")).isNull()
    }

    @Test fun `it remembers the songs around the playing one, not every song ever played`() = runTest {
        for (id in 1L..200L) book.read(id)
        assertThat(book.db("1")).isNull()
        assertThat(book.db("200")).isEqualTo(0f)
    }

    // --- held for the play ---

    private val songs = SongStreams()
    private val gains = HashMap<String, Float?>()
    private val hold = SongLevelHold(songs, SongLevels { key -> gains[key]?.let { SongGain(it, stated = true) } })

    private fun tap(key: String?, resumed: Boolean = false) {
        songs.onFlush()
        songs.onStreamRead(1_000, key, fresh = true, resumed = resumed)
        songs.onOutputStream(1_000)
    }

    private fun join(key: String, at: Long) {
        songs.onBuffer()
        songs.onStreamRead(at, key, fresh = false)
        songs.onOutputStream(at)
    }

    @Test fun `what is learned while a song plays waits for its next play`() {
        gains["1"] = -6f
        tap("1")
        assertThat(hold.gainDb(streams = true)).isEqualTo(-6f)
        gains["1"] = -2f // its file was measured, or its stream looked up again
        assertThat(hold.gainDb(streams = true)).isEqualTo(-6f)
        tap("1", resumed = true) // a seek inside the song
        assertThat(hold.gainDb(streams = true)).isEqualTo(-6f)
        tap("1") // played again from the top
        assertThat(hold.gainDb(streams = true)).isEqualTo(-2f)
    }

    @Test fun `a song nobody could level stays so to its end`() {
        gains["1"] = 0f
        tap("1")
        assertThat(hold.gainDb(streams = true)).isEqualTo(0f)
        gains["1"] = -7f
        assertThat(hold.gainDb(streams = true)).isEqualTo(0f)
    }

    @Test fun `the next song takes its own gain at its first frame, not before`() {
        gains["1"] = -6f
        gains["2"] = -1f
        tap("1")
        assertThat(hold.gainDb(streams = true)).isEqualTo(-6f)
        songs.onStreamRead(500_000, "2", fresh = false) // read ahead: the first song still plays
        assertThat(hold.gainDb(streams = true)).isEqualTo(-6f)
        songs.onBuffer()
        songs.onOutputStream(500_000)
        assertThat(hold.gainDb(streams = true)).isEqualTo(-1f)
    }

    @Test fun `while the row is being read there is no answer, and the first one is held`() {
        tap("1")
        assertThat(hold.gainDb(streams = true)).isNull()
        gains["1"] = -5f
        assertThat(hold.gainDb(streams = true)).isEqualTo(-5f)
        gains["1"] = -9f
        assertThat(hold.gainDb(streams = true)).isEqualTo(-5f)
    }

    @Test fun `a player that can't name its song, or was given nowhere to ask, has no answer`() {
        tap(null)
        assertThat(hold.gainDb(streams = true)).isNull()
        assertThat(SongLevelHold(songs).gainDb(streams = true)).isNull()
    }

    // --- streamed songs have a switch of their own ---

    @Test fun `only a service's word waits for the switch, a measurement never does`() = runTest {
        rows[1] = MeasuredLevel(lufs = -10f, peakDbfs = 0f)
        book.read(1)
        book.heard(1, StatedLevel(-6f)) // the measured song, streamed
        book.read(2)
        book.heard(2, StatedLevel(-6f)) // YouTube gives no peak
        book.read(3)
        book.heard(3, StatedLevel(-20f, peakDbfs = -12f)) // Qobuz and Tidal do
        book.read(4) // nobody said anything
        fun heard(key: String, streams: Boolean) = book.gain(key)!!.heardDb(streams)

        assertThat(heard("1", streams = false)).isWithin(1e-4f).of(-4f)
        assertThat(heard("1", streams = true)).isWithin(1e-4f).of(-4f)
        assertThat(heard("2", streams = false)).isEqualTo(0f)
        assertThat(heard("2", streams = true)).isWithin(1e-4f).of(-8f)
        assertThat(heard("3", streams = false)).isEqualTo(0f)
        assertThat(heard("3", streams = true)).isWithin(1e-4f).of(6f)
        assertThat(heard("4", streams = false)).isEqualTo(0f)
        assertThat(heard("4", streams = true)).isEqualTo(0f)
    }

    @Test fun `the switch is heard under a playing stream, both ways, at the gain the song started with`() {
        gains["1"] = -6f
        tap("1")
        assertThat(hold.gainDb(streams = false)).isEqualTo(0f)
        gains["1"] = -9f // looked up again meanwhile: still for the next play
        assertThat(hold.gainDb(streams = true)).isEqualTo(-6f)
        assertThat(hold.gainDb(streams = false)).isEqualTo(0f)
    }

    /** A crossfade plays two songs on two players: each by its own rule. */
    @Test fun `while a measured song fades out, the stream fading in beside it plays as it is`() = runTest {
        rows[1] = MeasuredLevel(lufs = -9f, peakDbfs = 0f)
        book.read(1)
        book.read(2)
        book.heard(2, StatedLevel(-8f))
        fun player(key: String): SongLevelHold {
            val songs = SongStreams()
            songs.onFlush()
            songs.onStreamRead(1_000, key, fresh = true)
            songs.onOutputStream(1_000)
            return SongLevelHold(songs, book)
        }
        val (leaving, coming) = player("1") to player("2")
        assertThat(leaving.gainDb(streams = false)).isWithin(1e-4f).of(-5f)
        assertThat(coming.gainDb(streams = false)).isEqualTo(0f)
        assertThat(leaving.gainDb(streams = true)).isWithin(1e-4f).of(-5f)
        assertThat(coming.gainDb(streams = true)).isWithin(1e-4f).of(-6f)
    }

    // --- as it sounds ---

    /** Two songs end to end through the real chain: each at its own gain from its first frames to its last. */
    @Test fun `a streamed song starts at its level and never moves off it`() {
        val state = LoudnessState(enabled = true)
        val chain = FloatDspChain(
            eqPlan = { EqPlan.of(EqState(), comparing = false) },
            loudnessState = { state.copy(currentTrackGainDb = hold.gainDb(streams = true) ?: 0f) },
        )
        gains["1"] = -6f
        gains["2"] = -12f
        tap("1")
        chain.configure(48_000, 1)
        val out = ArrayList<Float>()
        fun play(buffers: Int, during: (Int) -> Unit = {}) = repeat(buffers) { i ->
            during(i)
            val block = FloatArray(480) { 0.25f }
            chain.process(block, 480)
            block.forEach(out::add)
        }
        play(100) { if (it == 50) gains["1"] = 0f } // learned mid-song: not heard in this play
        join("2", 500_000)
        play(100) { if (it == 50) gains["2"] = 0f }

        fun level(db: Float) = 0.25f * 10f.pow(db / 20f)
        // The limiter holds the sound back about 5 ms (240 frames), and a gain glides over 20 ms (960).
        for (i in 2_000 until 47_000) assertThat(abs(out[i] - level(-6f))).isLessThan(1e-4f)
        for (i in 50_000 until 95_000) assertThat(abs(out[i] - level(-12f))).isLessThan(1e-4f)
    }
}
