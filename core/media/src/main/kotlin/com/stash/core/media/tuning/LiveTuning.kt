package com.stash.core.media.tuning

/**
 * What to keep of a song measured while it plays, for its next play. One per play of a song; fed each reading of
 * [TuningMonitor] on the song's own audio, before the pitch stage.
 *
 * Nothing here changes the play that is running: a song's shift is fixed at its first frame and held to its last
 * ([SongShiftHold]). Before 2026-12-14 the first confident reading was shifted to at once, twelve seconds or more
 * into the song, and that was the pitch moving mid-song.
 *
 * Real songs set the numbers (TuningCorpusReport, "how soon the reading settles"): most read within 1.5 cents of
 * their whole-song tuning after 12 to 20 seconds, but an intro can sit somewhere else, and a few are 8 to 19 cents
 * out until later. So only a reading that rests on a minute of the song is kept, once.
 */
class LiveTuning {

    /** A reading to keep on the song. */
    data class Stored(val cents: Float, val confidence: Float)

    private var stored = false

    /** [reading] of the song so far: what to keep of it, or null (too early, not sure enough, or already kept). */
    fun on(reading: TuningMonitor.Reading): Stored? {
        if (stored) return null
        val keep = when {
            reading.seconds >= STORE_SECONDS && reading.confidence >= STORE_CONFIDENCE -> true
            // Two minutes in and still not sure: kept as it reads (speech and drums as "nothing to read"), so the
            // next play doesn't measure again.
            reading.seconds >= LAST_CALL_SECONDS -> true
            else -> false
        }
        if (!keep) return null
        stored = true
        return Stored(reading.cents.toFloat(), reading.confidence.toFloat())
    }

    companion object {
        /** A reading is kept once it rests on this much of the song, and is this sure. */
        const val STORE_SECONDS = 60.0
        const val STORE_CONFIDENCE = 0.5

        /** Whatever a song reads as after this long is kept, sure or not. */
        const val LAST_CALL_SECONDS = 120.0
    }
}
