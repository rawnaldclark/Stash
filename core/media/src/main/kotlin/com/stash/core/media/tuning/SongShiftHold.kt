package com.stash.core.media.tuning

/** What is known about a song's own tuning at the moment it starts. */
sealed interface SongReading {

    /**
     * A reading to shift by: the song sits [cents] from the 440 grid (0 for one that was measured and has no
     * pitch to read). [settled]: nothing better is expected, so the song needn't be measured as it plays (its
     * whole file was read, or a minute of it while it played). A short piece read ahead of a stream isn't.
     */
    data class Known(val cents: Float, val settled: Boolean) : SongReading

    /**
     * No reading: the song is shifted as a standard recording, at 440. [coming]: one is being fetched right now
     * and may land within moments (the row is being read, a piece of the stream or the file is being measured);
     * a song that starts fresh may wait a little for it ([SongShiftHold.START_WAIT_MS]).
     */
    data class None(val coming: Boolean) : SongReading
}

/** Where a starting song's reading comes from. */
fun interface SongReadings {
    /**
     * The reading for the song named [key] as it stands now. Called on a playback thread at a song's first
     * frame: answers from memory at once, never waits on a disk, a network or a lock held by slow work. An
     * implementation that doesn't know [key] yet starts finding out and says [SongReading.None] with `coming`.
     */
    fun peek(key: String?): SongReading

    companion object {
        /** Nothing is ever known: every song is shifted as a standard recording (the previews). */
        val NONE = SongReadings { SongReading.None(coming = false) }
    }
}

/** What [com.stash.core.media.equalizer.dsp.FloatDspChain] asks about the song whose frames it is given. */
interface SongShift {
    /** Which play the next frame belongs to. Changes only between one play's last frame and the next one's first. */
    fun serial(): Int

    /**
     * How far the current play's song sits from the 440 grid, in cents: what it is shifted by from its first
     * frame to its last. The same answer for as long as [serial] is the same. Never blocks.
     */
    fun cents(): Float

    /** Whether the current play's own audio should be measured as it plays (it has no settled reading). */
    fun measure(): Boolean

    companion object {
        /** Every song a standard recording, one play for ever: tests, and chains nobody tells about songs. */
        val STANDARD = object : SongShift {
            override fun serial() = 0
            override fun cents() = 0f
            override fun measure() = false
        }
    }
}

/**
 * The one decision Tuning takes per play: how far this song sits from the 440 grid, taken before the song's first
 * frame and held to its last. One per player.
 *
 * The rule (the owner's, 2026-12-14): **the shift never moves during a song.** So the reading is *pulled* once,
 * when the first frame of a play is about to be written, and nothing can push a new one in afterwards: a
 * measurement that lands a second later, a row that changes, "Measure again", all wait for the song's next play.
 *
 *  - A play that starts into silence (a tap, a skip, a resume, or the next song when the player ran dry
 *    waiting for it) may hold its first frame back while its reading is on its way ([readyToStart]), for at
 *    most [START_WAIT_MS].
 *  - A play that joins the previous song with no gap (gapless, repeat-one) takes what is known at that frame.
 *  - The same song picked up inside itself (a seek, its output rebuilt for a route or Tuning change, its
 *    stream resolved again mid-song) is the same play: it keeps its value.
 *  - No reading in time, or none sure enough: the play is shifted as a standard recording, and stays so.
 *
 * Playback thread only, but for [held] (any thread) and [readings] (set once by the service).
 */
class SongShiftHold(
    private val streams: SongStreams,
    @Volatile var readings: SongReadings = SongReadings.NONE,
    private val nowMs: () -> Long = { System.nanoTime() / 1_000_000L },
) : SongShift {

    /**
     * A play's fixed value. [measured]: it came from a reading (false: shifted as a standard recording).
     * [settled] as [SongReading.Known.settled].
     */
    class Held(val serial: Int, val key: String?, val cents: Float, val measured: Boolean, val settled: Boolean)

    /** The value the current (or last) play holds; null before the first. */
    @Volatile var held: Held? = null
        private set

    /** Told each new value as it is fixed (playback thread): the log, and what Now Playing says. */
    @Volatile var onHeld: ((Held) -> Unit)? = null

    private var waitSerial = -1
    private var waitSinceMs = 0L

    override fun serial(): Int = streams.current.serial

    override fun cents(): Float = settle(mayWait = false)!!.cents

    override fun measure(): Boolean = settle(mayWait = false)!!.let { it.key != null && !it.settled }

    /** Whether the play whose frames come next already has its value: the cheap question, asked per buffer. */
    fun isSettled(): Boolean = held?.serial == streams.current.serial

    /**
     * For the output stage, when the next frame would be heard after silence (the first of a stream, or the
     * next song's after the player ran dry): true once the song that is starting has its value. False while
     * its reading is still on its way and worth waiting for; the stage then writes nothing and asks again on
     * the player's next pass (about 10 ms later), so nothing blocks.
     */
    fun readyToStart(): Boolean = settle(mayWait = true) != null

    private fun settle(mayWait: Boolean): Held? {
        val song = streams.current
        val last = held
        if (last != null) {
            if (last.serial == song.serial) return last
            // The same song picked up inside itself: still the same play.
            if (song.resumed && !song.joined && song.key != null && song.key == last.key) {
                return Held(song.serial, last.key, last.cents, last.measured, last.settled).also { held = it }
            }
        }
        val reading = readings.peek(song.key)
        if (reading is SongReading.None && reading.coming && mayWait) {
            val now = nowMs()
            if (waitSerial != song.serial) {
                waitSerial = song.serial
                waitSinceMs = now
            }
            if (now - waitSinceMs < START_WAIT_MS) return null
        }
        val fixed = when (reading) {
            is SongReading.Known -> Held(song.serial, song.key, reading.cents, measured = true, settled = reading.settled)
            is SongReading.None -> Held(song.serial, song.key, 0f, measured = false, settled = false)
        }
        held = fixed
        onHeld?.invoke(fixed)
        return fixed
    }

    companion object {
        /**
         * The longest a song that is ready to play is held back for its reading, counted from the moment the
         * player first tries to write its first frame (so after the stream was found and buffered: the fetch
         * runs beside the player's own buffering, and this is only what is added on top).
         *
         * Why 600 ms. A start is felt as "the app answered" up to about 400 ms and as one unbroken action up
         * to about a second; a streamed song already takes one to three seconds from tap to sound (finding the
         * stream, then a second of buffer). 600 ms added in the worst case keeps a downloaded song's start
         * under a second and is a small part of a stream's. It is also enough for what the wait is for:
         *  - the library row (a few milliseconds), which is nearly always all there is to wait for;
         *  - a 20 second piece of a not yet measured file (decoded in well under the wait; measured on the
         *    PC, to be confirmed on a phone);
         *  - a piece of a stream on a good connection (it has had the player's buffering time as a head
         *    start). On a slow connection it misses: the play is shifted as a standard recording and holds,
         *    and the reading is kept for the next play.
         * Not measured without a phone on a real network: how often the stream piece lands inside the wait.
         */
        const val START_WAIT_MS = 600L
    }
}
