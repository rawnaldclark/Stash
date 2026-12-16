package com.stash.core.media.tuning

import com.stash.core.model.tuning.SongTuning
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * What is known about the tuning of the songs that are playing or about to, held in memory so a song's first
 * frame can ask without waiting ([peek], from a playback thread).
 *
 * Each song asked about is *followed* until others push it out ([MAX_FOLLOWED]):
 *
 *  1. its library row ([rowTuning]): a whole-file measurement, or a minute of it as it played. That settles it.
 *  2. else what was noted for it ([notes]): a song with no row, or a piece read ahead of a stream on an
 *     earlier play.
 *  3. else a piece is measured now ([piece]): twenty seconds from inside its file or its stream.
 *
 * The playback service names the songs worth following ahead of time ([prepare]: the one playing and the next),
 * so by a song's first frame the answer is usually just there. [heard] keeps what a song reads as while it
 * plays, for its next play.
 *
 * Nothing here moves a song that is playing: [SongShiftHold] asks once per play.
 *
 * @param scope where the following runs (the service's, so it ends with it).
 * @param io where [notes] is read and written.
 * @param piece measures a piece of the song now, or null when there is nothing to measure or it isn't allowed
 *   (see [SongPieces]); it calls `fetching` when the measurement really starts, which is what a starting song
 *   may wait for.
 * @param storeOnRow keeps a reading taken as the song played on the song's library row, unless the row already
 *   has a measurement; false when the song has no row.
 */
class SongReadingBook(
    private val scope: CoroutineScope,
    private val io: CoroutineDispatcher,
    private val rowTuning: (trackId: Long) -> Flow<SongTuning>,
    private val notes: SongReadingNotes,
    private val piece: suspend (key: String, fetching: () -> Unit) -> Piece?,
    private val storeOnRow: suspend (trackId: Long, cents: Float, confidence: Float) -> Boolean,
    private val log: (String) -> Unit = {},
) : SongReadings {

    /** What a piece of a song read as. */
    data class Piece(val cents: Float, val confidence: Float)

    private class Followed(@Volatile var reading: SongReading) {
        var job: Job? = null
    }

    private val lock = Any()
    private val followed = object : LinkedHashMap<String, Followed>(16, 0.75f, /* accessOrder = */ true) {}

    override fun peek(key: String?): SongReading {
        if (key == null) return SongReading.None(coming = false)
        return follow(key).reading
    }

    /** Starts finding out about [keys] (the playing song, the next one), so their first frames needn't wait. */
    fun prepare(keys: Collection<String?>) {
        for (key in keys) if (key != null) follow(key)
    }

    private fun follow(key: String): Followed = synchronized(lock) {
        followed[key]?.let { return it }
        // Its row is being read: that takes milliseconds, and a song starting right now may wait for it.
        val entry = Followed(SongReading.None(coming = true))
        followed[key] = entry
        entry.job = scope.launch { watch(key, entry) }
        val eldest = followed.entries.iterator()
        while (followed.size > MAX_FOLLOWED && eldest.hasNext()) {
            val gone = eldest.next()
            if (gone.value === entry) continue
            gone.value.job?.cancel()
            eldest.remove()
        }
        entry
    }

    private suspend fun watch(key: String, entry: Followed) = coroutineScope {
        val trackId = trackIdOf(key)
        val rows = if (trackId != null) rowTuning(trackId) else flowOf(SongTuning.NotMeasured)
        var asked = false
        rows.collect { tuning ->
            if (tuning !is SongTuning.NotMeasured) {
                entry.reading = SongReading.Known(tuning.appliedCents, settled = true)
                return@collect
            }
            if (asked) {
                // The row lost its reading under a song already looked into ("Measure again", a new file):
                // what was found stays until the row has its new one.
                return@collect
            }
            asked = true
            val note = withContext(io) { notes.get(key) }
            if (note != null) {
                entry.reading = fromNote(note)
                return@collect
            }
            entry.reading = SongReading.None(coming = false)
            launch {
                val read = try {
                    piece(key) { if (entry.reading is SongReading.None) entry.reading = SongReading.None(coming = true) }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    log("a piece of $key could not be measured: ${e.javaClass.simpleName}")
                    null
                }
                if (read != null) {
                    // Kept sure or not: a piece that found nothing is not fetched again on every play.
                    withContext(io) { notes.put(key, read.cents, read.confidence, settled = false) }
                    log("a piece of %s reads %+.2f c of 440, confidence %.2f".format(java.util.Locale.US, key, read.cents, read.confidence))
                }
                // A whole-file reading that landed meanwhile stands.
                if (entry.reading is SongReading.None) {
                    entry.reading = read?.let { fromNote(SongReadingNotes.Note(it.cents, it.confidence, settled = false, atMs = 0L)) }
                        ?: SongReading.None(coming = false)
                }
            }
        }
    }

    private fun fromNote(note: SongReadingNotes.Note): SongReading = when {
        // A minute of the song as it played: sure of a tuning, or sure there is none to find.
        note.settled -> SongReading.Known(SongTuning.of(note.cents, note.confidence, note.atMs).appliedCents, settled = true)
        note.confidence >= PIECE_CONFIDENCE -> SongReading.Known(note.cents.coerceIn(-50f, 50f), settled = false)
        // The piece wasn't sure: a standard recording for now, measured as it plays.
        else -> SongReading.None(coming = false)
    }

    // --- what a song reads as while it plays ---

    private class Play(val serial: Int, val key: String) {
        val live = LiveTuning()
    }

    private val plays = java.util.concurrent.ConcurrentHashMap<Any, Play>()

    /**
     * A reading of the song [player] is playing, measured from its own audio as it plays. It is kept for the
     * song's next play once it rests on enough of the song ([LiveTuning]); the play that is running keeps the
     * shift it started with. [held] is the player's current play ([SongShiftHold.held]); a reading tagged for
     * another play ([TuningMonitor.Reading.of]) that can no longer be named is dropped.
     */
    fun heard(player: Any, held: SongShiftHold.Held?, reading: TuningMonitor.Reading) {
        val serial = reading.of as? Int ?: return
        var play = plays[player]
        if (play == null || play.serial != serial) {
            val key = held?.takeIf { it.serial == serial }?.key ?: return
            play = Play(serial, key)
            plays[player] = play
        }
        val keep = synchronized(play) { play.live.on(reading) } ?: return
        val key = play.key
        scope.launch {
            val trackId = trackIdOf(key)
            val onRow = trackId != null && storeOnRow(trackId, keep.cents, keep.confidence)
            if (!onRow) {
                withContext(io) { notes.put(key, keep.cents, keep.confidence, settled = true) }
                synchronized(lock) { followed[key] }?.let {
                    it.reading = fromNote(SongReadingNotes.Note(keep.cents, keep.confidence, settled = true, atMs = 1L))
                }
            }
            log("%s reads %+.2f c of 440 after %.0f s as it plays: kept for its next play".format(java.util.Locale.US, key, keep.cents, reading.seconds))
        }
    }

    companion object {
        /** Songs followed at once: the playing one and the next on two players (a crossfade), and a few just played. */
        const val MAX_FOLLOWED = 8

        /** A piece read ahead is believed from here up; the corpus numbers are in `TuningMeasurer.measurePiece`. */
        const val PIECE_CONFIDENCE = 0.7f
    }
}
