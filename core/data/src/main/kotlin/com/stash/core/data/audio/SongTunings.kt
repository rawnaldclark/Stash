package com.stash.core.data.audio

import com.stash.core.data.db.dao.TrackDao
import com.stash.core.model.tuning.SongTuning
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Each song's own tuning as playback and Now Playing read it (true tuning, spec 2026-11-21): [observe] follows the
 * stored reading; [measureAgain] is the listener's "Measure again"; [measureSoon] measures a file as soon as there
 * is one (a download that just finished, a song queued before the idle pass reached it), so its first play
 * already has its reading.
 */
@Singleton
class SongTunings internal constructor(
    private val trackDao: TrackDao,
    private val measurer: TuningMeasurer,
    /** Where [measureSoon] works; the tests hand in their own. */
    private val background: CoroutineScope,
) {
    @Inject constructor(trackDao: TrackDao, measurer: TuningMeasurer) :
        this(trackDao, measurer, CoroutineScope(SupervisorJob() + Dispatchers.IO))

    /** Tracks [measureSoon] is working on or has queued. */
    private val soon = java.util.concurrent.ConcurrentHashMap.newKeySet<Long>()

    /**
     * Measures the song's whole file in the background and stores what it reads. Returns at once; asking again
     * while it is queued or running does nothing.
     *
     * Not left to the idle-and-charging pass ([com.stash.core.data.sync.workers.TuningBackfillWorker], which
     * stays as the backfill), and not held back off the charger as loudness is: a song's first play should
     * already know its tuning, and this decode is mono at 11 kHz, a few seconds of one core against the
     * half minute loudness takes.
     *
     * @param file the file to read; null reads the row's own path.
     * @param replace true for a file that was just written (a download: what the row held described another
     *   recording); false measures only a song that has no reading yet.
     */
    fun measureSoon(trackId: Long, file: File? = null, replace: Boolean = false) {
        if (!soon.add(trackId)) return
        background.launch {
            try {
                val row = trackDao.getById(trackId) ?: return@launch
                if (!replace && row.tuningMeasuredAt != null) return@launch
                val target = (file ?: row.filePath?.let(::File))?.takeIf { it.exists() } ?: return@launch
                when (val r = measurer.measure(target)) {
                    is TuningMeasurer.Result.Measured -> trackDao.updateTuning(trackId, r.cents, r.confidence, System.currentTimeMillis())
                    is TuningMeasurer.Result.Failed -> {
                        Log.w(TAG, "tuning not measured for track $trackId: ${r.reason}")
                        trackDao.markTuningFailed(trackId, System.currentTimeMillis())
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "tuning not measured for track $trackId: ${e.message}")
            } finally {
                soon.remove(trackId)
            }
        }
    }

    /**
     * Twenty seconds from inside the song's file, read now: what a song about to start can wait for when its
     * whole file hasn't been measured yet ([TuningMeasurer.measurePiece]). Null when there is no file to open
     * or it can't be read. Nothing is stored: the whole-file reading ([measureSoon]) is the one that is kept.
     */
    suspend fun measureFilePiece(path: String, durationMs: Long?): TuningMeasurer.Result.Measured? {
        val file = File(path).takeIf { it.exists() } ?: return null
        return measurer.measurePiece(file.absolutePath, TuningMeasurer.pieceStartSeconds(durationMs), network = false)
            as? TuningMeasurer.Result.Measured
    }

    /** Twenty seconds from inside a stream, fetched and read now; null when ffmpeg couldn't read it. */
    suspend fun measureStreamPiece(url: String, durationMs: Long?): TuningMeasurer.Result.Measured? =
        measurer.measurePiece(url, TuningMeasurer.pieceStartSeconds(durationMs), network = true)
            as? TuningMeasurer.Result.Measured

    /** The song's tuning, and each change to it. A song that isn't in the library reads as not measured. */
    fun observe(trackId: Long): Flow<SongTuning> =
        trackDao.observeTuning(trackId)
            .map { row -> if (row == null) SongTuning.NotMeasured else SongTuning.of(row.cents, row.confidence, row.measuredAt) }
            .distinctUntilChanged()

    /**
     * Measures the song's file now and stores what it reads, whatever was stored before.
     *
     * @return false when the song has no file on this phone to measure (a stream, or a `content://` path).
     */
    suspend fun measureAgain(trackId: Long): Boolean {
        val file = trackDao.getById(trackId)?.filePath?.let(::File)?.takeIf { it.exists() } ?: return false
        when (val r = measurer.measure(file)) {
            is TuningMeasurer.Result.Measured -> trackDao.updateTuning(trackId, r.cents, r.confidence, System.currentTimeMillis())
            is TuningMeasurer.Result.Failed -> trackDao.markTuningFailed(trackId, System.currentTimeMillis())
        }
        return true
    }

    private companion object {
        const val TAG = "SongTunings"
    }
}
