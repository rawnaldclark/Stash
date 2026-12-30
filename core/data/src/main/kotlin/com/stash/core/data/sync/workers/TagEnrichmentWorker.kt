package com.stash.core.data.sync.workers

import android.content.Context
import android.util.Log
import androidx.hilt.work.HiltWorker
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.stash.core.data.db.dao.TrackDao
import com.stash.core.data.db.dao.TrackTagDao
import com.stash.core.data.db.entity.TrackTagEntity
import com.stash.core.data.lastfm.LastFmApiClient
import com.stash.core.data.lastfm.LastFmCredentials
import com.stash.core.data.lastfm.LastFmEnrichmentBackoff
import com.stash.core.data.lastfm.isTransientLastFmFailure
import com.stash.core.data.prefs.DataSaverSnapshot
import com.stash.core.data.sync.enqueueUniquePeriodicWorkReviving
import com.stash.core.model.DownloadNetworkMode
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.flow.first

/**
 * Background enrichment pass: for every downloaded, non-blacklisted track
 * that doesn't have rows in [TrackTagDao], fetches Last.fm tags and
 * writes them.
 *
 * Two-level strategy:
 *  1. `track.getTopTags(artist, title)` — specific but often empty.
 *  2. `artist.getTopTags(artist)` fallback — every listed artist has tags,
 *     so we always land at least some classification.
 *
 * Rate-limited to 5 requests / second (the conservative side of Last.fm's
 * documented ceiling) to avoid hitting 503s. Each batch processes a capped
 * number of tracks so the worker doesn't run for tens of minutes at a
 * stretch; WorkManager re-schedules periodically until the untagged set
 * drains.
 *
 * Runs only on unmetered network + device idle to respect battery /
 * data. Degrades to a no-op when Last.fm credentials aren't configured.
 */
@HiltWorker
class TagEnrichmentWorker @AssistedInject constructor(
    @Assisted appContext: Context,
    @Assisted params: WorkerParameters,
    private val trackDao: TrackDao,
    private val trackTagDao: TrackTagDao,
    private val lastFmApiClient: LastFmApiClient,
    private val credentials: LastFmCredentials,
    private val backoff: LastFmEnrichmentBackoff,
    private val streamingPreference: com.stash.core.data.prefs.StreamingPreference,
    private val songEdits: com.stash.core.data.library.SongEdits? = null,
) : CoroutineWorker(appContext, params) {

    companion object {
        private const val TAG = "TagEnrichment"
        private const val WORK_NAME = "stash_tag_enrichment"
        private const val BATCH_SIZE = 200
        private const val REQUEST_INTERVAL_MS = 220L // ~4.5 req/sec target
        private const val MAX_TAGS_PER_TRACK = 5

        /** Transient failures in a row that end the batch early (Last.fm or the network is down). */
        private const val MAX_CONSECUTIVE_ERRORS = 5

        /**
         * The daily pass's constraints: [mode]'s, except that "Any network" waits for Wi-Fi while
         * Data saver is on ([backgroundConstraintsFor]), like the discovery drain.
         */
        internal fun periodicConstraints(mode: DownloadNetworkMode, dataSaverOn: Boolean): Constraints =
            backgroundConstraintsFor(mode, dataSaverOn)

        /**
         * Schedule / re-schedule the periodic enrichment with [periodicConstraints]. `UPDATE` policy
         * so a preference change (the network mode, Data saver) replaces the running schedule in place.
         */
        suspend fun schedulePeriodic(context: Context, mode: DownloadNetworkMode) {
            val work = PeriodicWorkRequestBuilder<TagEnrichmentWorker>(
                repeatInterval = 1,
                repeatIntervalTimeUnit = TimeUnit.DAYS,
            )
                .setConstraints(periodicConstraints(mode, DataSaverSnapshot.isOn(context)))
                .build()
            WorkManager.getInstance(context).enqueueUniquePeriodicWorkReviving(
                WORK_NAME,
                ExistingPeriodicWorkPolicy.UPDATE,
                work,
            )
        }
    }

    override suspend fun doWork(): Result {
        if (!credentials.isConfigured) {
            Log.d(TAG, "Last.fm creds not configured — skipping")
            return Result.success()
        }

        // Tracks a recent run failed on wait their turn (LastFmEnrichmentBackoff):
        // taken newest first, the same failing tracks headed every run and
        // ended it, so no older track was ever tagged.
        val startedAt = System.currentTimeMillis()
        val streamOnly = streamingPreference.enabled.first()
        val candidates = backoff.candidates(LastFmEnrichmentBackoff.Pass.TAGS, BATCH_SIZE, startedAt) { limit ->
            // The songs a mix reads as the listener's own (MixGenerator.library): in Stream only, the library's.
            if (streamOnly) trackTagDao.findUntaggedStreamLibraryTrackIds(limit) else trackTagDao.findUntaggedDownloadedTrackIds(limit)
        }
        if (candidates.isEmpty()) {
            Log.d(TAG, "no untagged tracks — nothing to do")
            return Result.success()
        }
        Log.i(TAG, "enriching ${candidates.size} tracks")

        val failed = mutableListOf<Long>()
        val processed = try {
            enrich(candidates, failed)
        } finally {
            // Also when the run is stopped: the failures so far still count.
            withContext(NonCancellable) {
                backoff.recordFailures(LastFmEnrichmentBackoff.Pass.TAGS, failed, startedAt)
            }
        }
        Log.i(TAG, "done: processed=$processed errors=${failed.size}")
        return Result.success()
    }

    /**
     * Tags each of [candidates], adding the ones Last.fm couldn't be asked
     * about to [failed]. Returns how many were settled (tags or sentinel).
     */
    private suspend fun enrich(candidates: List<Long>, failed: MutableList<Long>): Int {
        var processed = 0
        var consecutiveErrors = 0
        for (trackId in candidates) {
            val track = trackDao.getById(trackId) ?: continue
            if (track.artist.isBlank() || track.title.isBlank()) continue

            // A song the listener renamed: by the names it came with, then by theirs when nobody tagged those.
            var tags: List<TaggedResult>? = emptyList()
            for (called in songEdits?.lookUpAs(track) ?: listOf(track)) {
                tags = fetchTagsWithFallback(called.artist, called.title)
                if (tags == null || tags.isNotEmpty()) break
            }
            if (tags == null) {
                // Last.fm couldn't be asked (network drop, 5xx, 429, all keys
                // throttled), or keeps failing on this track. Write NOTHING: the
                // sentinel below is permanent, and stamping it here used to
                // poison every track a short outage touched. The track stays
                // untagged, and backs off so the next run starts elsewhere.
                failed += trackId
                if (++consecutiveErrors >= MAX_CONSECUTIVE_ERRORS) {
                    // The rest of the batch would fail the same way; stop
                    // spending requests and let the next periodic run resume.
                    Log.w(TAG, "stopping early after $consecutiveErrors consecutive Last.fm failures")
                    break
                }
                delay(REQUEST_INTERVAL_MS)
                continue
            }
            consecutiveErrors = 0
            // Persist AT LEAST a sentinel (empty with source=ARTIST) so this
            // track isn't re-tried on every pass when Last.fm truly has no
            // data. We use a synthetic "__untaggable__" row with weight 0
            // to mark "we tried and found nothing."
            val now = System.currentTimeMillis()
            val rows = if (tags.isEmpty()) {
                listOf(
                    TrackTagEntity(
                        trackId = trackId,
                        tag = "__untaggable__",
                        weight = 0f,
                        source = TrackTagEntity.SOURCE_ARTIST,
                        fetchedAt = now,
                    ),
                )
            } else {
                tags.take(MAX_TAGS_PER_TRACK).map {
                    TrackTagEntity(
                        trackId = trackId,
                        tag = it.tag,
                        weight = it.weight,
                        source = it.source,
                        fetchedAt = now,
                    )
                }
            }
            trackTagDao.replaceForTrack(trackId, rows)
            processed++

            // Rate-limit politely — one delay between tracks covers both
            // the track-level request and the possible artist-level
            // fallback in aggregate.
            delay(REQUEST_INTERVAL_MS)
        }
        return processed
    }

    private data class TaggedResult(val tag: String, val weight: Float, val source: String)

    /**
     * Try track-level first, fall back to artist-level. Returns an empty
     * list only when Last.fm DEFINITIVELY has no usable tags for either
     * (an answer, or its "not found" error), and null when either call
     * failed transiently, since then we don't know. A transient track-level
     * failure counts even if the artist answered empty: the track itself
     * may well have tags.
     */
    private suspend fun fetchTagsWithFallback(
        artist: String,
        title: String,
    ): List<TaggedResult>? {
        val trackResult = lastFmApiClient.getTrackTopTags(artist = artist, track = title)
        val trackTags = trackResult.getOrNull().orEmpty()
        if (trackTags.isNotEmpty()) {
            return trackTags.map {
                TaggedResult(it.name, it.weight, TrackTagEntity.SOURCE_TRACK)
            }
        }
        val artistResult = lastFmApiClient.getArtistTopTags(artist)
        val artistTags = artistResult.getOrNull().orEmpty()
        if (artistTags.isNotEmpty()) {
            return artistTags.map {
                TaggedResult(it.name, it.weight, TrackTagEntity.SOURCE_ARTIST)
            }
        }
        // isTransientLastFmFailure also rethrows a captured cancellation.
        if (trackResult.isTransientLastFmFailure() || artistResult.isTransientLastFmFailure()) {
            return null
        }
        return emptyList()
    }
}
