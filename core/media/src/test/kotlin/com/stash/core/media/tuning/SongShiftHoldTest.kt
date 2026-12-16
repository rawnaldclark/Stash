package com.stash.core.media.tuning

import com.google.common.truth.Truth.assertThat
import org.junit.Test

/**
 * The rule: a play's shift is decided once, before its first frame, and held to its last ([SongShiftHold]).
 * Time is the test's own clock; nothing here waits.
 */
class SongShiftHoldTest {
    private val streams = SongStreams()
    private val known = HashMap<String?, SongReading>()
    private var now = 0L
    private val hold = SongShiftHold(streams, SongReadings { known[it] ?: SongReading.None(coming = false) }) { now }
    private val fixed = mutableListOf<SongShiftHold.Held>()

    init {
        hold.onHeld = { fixed += it }
    }

    private fun tap(key: String, resumed: Boolean = false) {
        streams.onFlush()
        streams.onStreamRead(1_000, key, fresh = true, resumed = resumed)
        streams.onOutputStream(1_000)
    }

    private var nextOffset = 500_000L
    private fun joinNext(key: String) {
        streams.onBuffer()
        streams.onStreamRead(nextOffset, key, fresh = false)
        streams.onOutputStream(nextOffset)
        nextOffset += 500_000L
    }

    // --- the wait at a cold start ---

    @Test fun `a reading that is there is taken at once`() {
        known["1"] = SongReading.Known(21.7f, settled = true)
        tap("1")
        assertThat(hold.readyToStart()).isTrue()
        assertThat(hold.cents()).isEqualTo(21.7f)
        assertThat(hold.measure()).isFalse() // settled: nothing more to learn by listening
    }

    @Test fun `a reading on its way is waited for, and used when it lands in time`() {
        known["1"] = SongReading.None(coming = true)
        tap("1")
        assertThat(hold.readyToStart()).isFalse()
        now += 300
        assertThat(hold.readyToStart()).isFalse()
        assertThat(hold.held).isNull() // nothing fixed while waiting

        known["1"] = SongReading.Known(-12.5f, settled = false) // the piece of the stream was measured
        now += 50
        assertThat(hold.readyToStart()).isTrue()
        assertThat(hold.cents()).isEqualTo(-12.5f)
        assertThat(hold.measure()).isTrue() // a piece read ahead: the song is still measured as it plays
    }

    @Test fun `a reading that is late is not waited for past the limit - the play assumes 440 and keeps it`() {
        known["1"] = SongReading.None(coming = true)
        tap("1")
        assertThat(hold.readyToStart()).isFalse()
        now += SongShiftHold.START_WAIT_MS - 1
        assertThat(hold.readyToStart()).isFalse()
        now += 1
        assertThat(hold.readyToStart()).isTrue()
        assertThat(hold.cents()).isEqualTo(0f)
        assertThat(hold.held!!.measured).isFalse()

        known["1"] = SongReading.Known(-12.5f, settled = false) // it lands a moment later
        now += 60_000
        assertThat(hold.cents()).isEqualTo(0f) // this play keeps what it started with
        assertThat(fixed).hasSize(1)
    }

    @Test fun `a reading that is not sure, or a fetch that failed, holds nothing up`() {
        known["1"] = SongReading.None(coming = false)
        tap("1")
        assertThat(hold.readyToStart()).isTrue()
        assertThat(hold.cents()).isEqualTo(0f)
        assertThat(hold.measure()).isTrue() // measured as it plays, for next time
    }

    @Test fun `a skip while waiting starts the next song's own wait, and the skipped song fixes nothing`() {
        known["1"] = SongReading.None(coming = true)
        known["2"] = SongReading.None(coming = true)
        tap("1")
        assertThat(hold.readyToStart()).isFalse()
        now += SongShiftHold.START_WAIT_MS - 10 // nearly out of patience with song 1

        tap("2") // skipped
        assertThat(hold.readyToStart()).isFalse() // song 2 has the whole wait of its own
        now += 100
        assertThat(hold.readyToStart()).isFalse()
        known["2"] = SongReading.Known(5f, settled = true)
        assertThat(hold.readyToStart()).isTrue()

        assertThat(fixed.map { it.key }).containsExactly("2")
        assertThat(hold.cents()).isEqualTo(5f)
    }

    @Test fun `an unnamed song never waits`() {
        streams.onOutputStream(77) // a stream the renderer never named
        assertThat(hold.readyToStart()).isTrue()
        assertThat(hold.cents()).isEqualTo(0f)
        assertThat(hold.measure()).isFalse() // nowhere to keep a reading
    }

    // --- held to the end ---

    @Test fun `a seek inside the song is the same play`() {
        known["1"] = SongReading.Known(10f, settled = true)
        tap("1")
        hold.cents()
        known["1"] = SongReading.Known(30f, settled = true) // "Measure again", or a whole-file reading, mid-song

        streams.onPositionReset()
        streams.onFlush()

        assertThat(hold.isSettled()).isTrue()
        assertThat(hold.cents()).isEqualTo(10f)
    }

    @Test fun `picked up inside itself after the renderer was rebuilt, the song is still the same play`() {
        known["1"] = SongReading.Known(10f, settled = true)
        tap("1")
        hold.cents()
        known["1"] = SongReading.Known(30f, settled = true)

        tap("1", resumed = true) // a seek after read-ahead, its stream resolved again mid-song, Listen Together's seek

        assertThat(hold.readyToStart()).isTrue()
        assertThat(hold.cents()).isEqualTo(10f)
        assertThat(fixed).hasSize(1) // not a new decision
    }

    @Test fun `started again from the top, it is a new play and takes the newer reading`() {
        known["1"] = SongReading.Known(10f, settled = true)
        tap("1")
        hold.cents()
        known["1"] = SongReading.Known(30f, settled = true)

        tap("1")

        assertThat(hold.cents()).isEqualTo(30f)
    }

    @Test fun `a gapless join takes what is known at that frame, without waiting`() {
        known["1"] = SongReading.Known(10f, settled = true)
        known["2"] = SongReading.None(coming = true)
        tap("1")
        hold.cents()

        joinNext("2")
        assertThat(hold.isSettled()).isFalse()
        assertThat(hold.cents()).isEqualTo(0f) // asked by the chain at the join: no reading, a standard recording
        known["2"] = SongReading.Known(-20f, settled = true) // lands half a second into the song
        assertThat(hold.cents()).isEqualTo(0f)
        assertThat(hold.held!!.measured).isFalse()
    }

    @Test fun `repeat-one - each time round is a play of its own`() {
        known["1"] = SongReading.None(coming = false)
        tap("1")
        assertThat(hold.cents()).isEqualTo(0f)
        known["1"] = SongReading.Known(-8f, settled = true) // kept after a minute of the first time round

        joinNext("1")

        assertThat(hold.cents()).isEqualTo(-8f)
        assertThat(fixed.map { it.cents }).containsExactly(0f, -8f).inOrder()
    }

    @Test fun `each play is announced once, with what it was fixed on`() {
        known["1"] = SongReading.Known(10f, settled = true)
        known["2"] = SongReading.Known(-3f, settled = false)
        tap("1")
        repeat(5) { hold.cents() }
        joinNext("2")
        repeat(5) { hold.cents() }
        assertThat(fixed.map { Triple(it.key, it.cents, it.settled) })
            .containsExactly(Triple("1", 10f, true), Triple("2", -3f, false)).inOrder()
    }
}
