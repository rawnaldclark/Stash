package com.stash.core.data.sync.workers

import android.content.Context
import android.util.Log
import androidx.hilt.work.HiltWorker
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequest
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.stash.core.data.db.dao.DiscoveryQueueDao
import com.stash.core.data.db.dao.ListeningEventDao
import com.stash.core.data.db.dao.PlaylistDao
import com.stash.core.data.db.dao.StashMixRecipeDao
import com.stash.core.data.db.dao.TrackDao
import com.stash.core.data.db.dao.TrackSkipEventDao
import com.stash.core.data.db.entity.PlaylistEntity
import com.stash.core.data.db.entity.PlaylistTrackCrossRef
import com.stash.core.data.db.entity.StashMixRecipeEntity
import com.stash.core.data.db.entity.TrackEntity
import com.stash.core.data.lastfm.LastFmApiClient
import com.stash.core.data.lastfm.LastFmCredentials
import com.stash.core.data.lastfm.LastFmPeriod
import com.stash.core.data.lastfm.LastFmPersonas
import com.stash.core.data.lastfm.LastFmSessionPreference
import com.stash.core.data.lastfm.LastFmTopArtist
import com.stash.core.data.lastfm.LastFmTopTrack
import com.stash.core.data.mix.MixGenerator
import com.stash.core.data.mix.MixSeedGenerator
import com.stash.core.data.mix.MixSeedStrategy
import com.stash.core.data.mix.MixSlots
import com.stash.core.data.mix.LastFmRecommendationSource
import com.stash.core.data.mix.RecipeTagResolver
import com.stash.core.data.mix.StashMixDefaults
import com.stash.core.data.mix.TagPoolBuilder
import com.stash.core.data.mix.v2.MixFit
import com.stash.core.data.mix.v2.MixPicks
import com.stash.core.data.mix.v2.MixPool
import com.stash.core.data.mix.v2.MixSearches
import com.stash.core.data.mix.v2.MixStock
import com.stash.core.data.prefs.DataSaverSnapshot
import com.stash.core.data.prefs.DownloadNetworkPreference
import com.stash.core.data.record.MixTaste
import com.stash.core.data.record.RecordMixTaste
import com.stash.core.data.recs.ArtistKey
import com.stash.core.data.recs.OneSong
import com.stash.core.data.share.SharedMixPublishWorker
import com.stash.core.data.sync.TrackMatcher
import com.stash.core.data.sync.enqueueUniquePeriodicWorkReviving
import com.stash.core.model.MusicSource
import com.stash.core.model.PlaylistType
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import java.time.Instant
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt

/**
 * Periodic worker that regenerates every active Stash Mix. For each
 * recipe:
 *
 *  1. Run [MixGenerator.generate] — pure-Kotlin ranking over the library.
 *  2. Find-or-create the backing [PlaylistEntity]. First refresh creates
 *     a new row with `type = STASH_MIX` and stores its id back on the
 *     recipe. Subsequent refreshes replace the track list in place so
 *     the Home-screen card URL and the user's history pointers stay
 *     stable.
 *  3. Rewrite [PlaylistTrackCrossRef] rows (REFRESH semantics).
 *  4. Recompute the cover art tiles from the top tracks.
 *  5. Stamp `last_refreshed_at`.
 *  6. For recipes with non-zero discovery ratio: query Last.fm
 *     `artist.getSimilar` seeded from the user's current top artists in
 *     that recipe's tag space, and enqueue candidate tracks into
 *     [com.stash.core.data.db.dao.DiscoveryQueueDao]. The actual search
 *     + download happens in a separate worker.
 *
 * Runs once per day (via WorkManager periodic scheduling) with no network
 * constraint — mix generation is purely local. The discovery Last.fm
 * queries inside run in a best-effort runCatching so a network outage
 * never blocks refreshing.
 */
@HiltWorker
class StashMixRefreshWorker @AssistedInject constructor(
    @Assisted appContext: Context,
    @Assisted params: WorkerParameters,
    private val recipeDao: StashMixRecipeDao,
    private val playlistDao: PlaylistDao,
    private val discoveryQueueDao: DiscoveryQueueDao,
    private val listeningEventDao: ListeningEventDao,
    private val trackDao: TrackDao,
    private val mixGenerator: MixGenerator,
    private val seedGenerator: MixSeedGenerator,
    private val lastFmApiClient: LastFmApiClient,
    private val lastFmCredentials: LastFmCredentials,
    private val sessionPreference: LastFmSessionPreference,
    private val blocklistGuard: com.stash.core.data.blocklist.BlocklistGuard,
    private val trackSkipEventDao: TrackSkipEventDao,
    private val tagPoolBuilder: TagPoolBuilder,
    private val trackMatcher: TrackMatcher,
    private val downloadNetworkPreference: DownloadNetworkPreference,
    private val mixPool: com.stash.core.data.mix.v2.MixPool,
    /**
     * Your record's taste (feature:record works it out from the imported history): read once per run. None (no import, or "Use
     * your record in mixes" off) and every mix is made exactly as before.
     */
    private val recordMixTaste: RecordMixTaste = RecordMixTaste.NONE,
) : CoroutineWorker(appContext, params) {

    /**
     * Whether the phone has a validated internet connection right now. A seam so tests run the worker offline. Read when
     * a run starts and when it ends: see [networkPartWorked].
     */
    internal var networkAvailable: () -> Boolean = { hasValidatedNetwork(applicationContext) }

    /**
     * Whether this run's network part worked, for [StashMixRefreshStamp]: a full refresh that ran offline must not be
     * recorded, or the next online cold start would skip it for a day (and an airplane-mode night would do that every
     * night). Cleared by a persona fetch that didn't fully come back and by a discovery queueing that failed. With Last.fm
     * set up, the run must also have been online when it began and when it ended: the discovery seed calls swallow their
     * failures (an offline run just finds no candidates), so for someone with no Last.fm username nothing else would tell.
     */
    private var networkPartWorked = true

    /** Whether this run gave a mix other songs. */
    private var changedAMix = false

    companion object {
        private const val TAG = "StashMixRefresh"
        private const val WORK_NAME = "stash_mix_refresh"

        /** Serializes [materializeMix] across concurrent worker instances. */
        private val materializeMutex = kotlinx.coroutines.sync.Mutex()
        const val ONE_SHOT_WORK_NAME = "stash_mix_refresh_oneshot"

        /**
         * Unique name for the materialize-only re-link, kept apart from
         * [ONE_SHOT_WORK_NAME]. Sharing it with REPLACE meant every stub the
         * discovery drain materialized cancelled an in-flight FULL refresh
         * (cold start, "Refresh" tap) mid-loop: the remaining recipes queued
         * no discovery candidates that run and its closing drain kick never
         * happened. The two can safely overlap; [materializeMutex]
         * serializes the playlist writes.
         */
        const val MATERIALIZE_WORK_NAME = "stash_mix_relink_oneshot"

        /** The unique-work name [enqueueOneTime] uses for each mode. */
        internal fun oneShotWorkName(materializeOnly: Boolean): String =
            if (materializeOnly) MATERIALIZE_WORK_NAME else ONE_SHOT_WORK_NAME

        private const val TOP_ARTISTS_LIMIT = 8
        private const val SIMILAR_REQUEST_INTERVAL_MS = 220L
        private const val AFFINITY_LOOKBACK_DAYS = 180L

        /**
         * Floor for the filtered discovery pool. Below this, the TAG_GRAPH
         * fallback fires.
         *
         * Why 20 and not the recipe's discoveryCap (40 for Daily Discover, which
         * is all recommendations)? The cap isn't filled from one refresh's
         * candidates: materializeMix rotates over the recipe's whole DONE
         * backlog (up to [SURVIVOR_POOL_LIMIT]), which every daily refresh adds
         * to. And not every queued candidate becomes a viable survivor:
         * StashDiscoveryWorker.handle() applies an additional blocklist check;
         * some candidates don't resolve (no match, no audio available, etc.);
         * and some get canonical-deduped against tracks added to the library
         * AFTER the seed-gen filter ran. Twenty pre-filter survivors typically
         * yields ~10-15 resolved DONE rows a refresh, which keeps the backlog
         * growing. The fallback is a viability gate, not a precise capacity match.
         */
        private const val MIN_DISCOVERY_POOL_AFTER_FILTER = 20

        /** Skip-event ban threshold: this many "early" skips in the time window → ban. */
        private const val DISCOVERY_SKIP_BAN_MIN_COUNT = 3

        /** Skip-event ban time window in milliseconds. */
        private val DISCOVERY_SKIP_BAN_WINDOW_MS = TimeUnit.DAYS.toMillis(90)

        /** Skip-position cutoff: skips in the first this-many ms count as rejection. */
        private const val DISCOVERY_SKIP_BAN_MAX_POSITION_MS = 30_000L

        /** Timeout for the TAG_GRAPH fallback Last.fm call. */
        private const val SEED_FALLBACK_TIMEOUT_MS = 30_000L

        // ── #287: day-fresh Daily Discover ────────────────────────────────
        /**
         * "Yesterday's listening" window that leads the seed chain. Two days,
         * not one — a calendar-day boundary would empty the window every
         * morning before the user plays anything.
         */
        private val RECENT_LISTENING_LOOKBACK_MS = TimeUnit.HOURS.toMillis(48)

        /** Guaranteed newest slice of the rotated survivor window. */
        private const val FRESH_HEAD_RATIO = 0.3f

        /** Upper bound on the DONE backlog considered for rotation. */
        private const val SURVIVOR_POOL_LIMIT = 500

        private val DAY_MS = TimeUnit.DAYS.toMillis(1)

        /**
         * #287: rotate the discovery-survivor window across the recipe's whole
         * accepted backlog instead of pinning the newest [cap] forever — the
         * old newest-first `.take(cap)` meant a refresh with no new DONE rows
         * recomputed the identical list and the idempotency backstop skipped
         * the write, so "Refresh" visibly did nothing.
         *
         * [pool] arrives newest-first. The newest ~[FRESH_HEAD_RATIO] of the
         * window is always kept (new finds must surface); the rest is a
         * seeded shuffle of the remaining backlog. Same [seed] → same window:
         * manual refreshes pass a per-tap seed (every tap rotates), periodic
         * runs pass a day bucket (rotates daily, stable within the day so
         * same-day re-runs still no-op).
         */
        internal fun rotateSurvivorWindow(pool: List<Long>, cap: Int, seed: Long): List<Long> {
            if (cap <= 0) return emptyList()
            val rnd = kotlin.random.Random(seed)
            // Small pools rotate their ORDER too — a static order is the same
            // invisibility bug at smaller scale.
            if (pool.size <= cap) return pool.shuffled(rnd)
            val freshHead = (cap * FRESH_HEAD_RATIO).roundToInt().coerceIn(0, cap)
            val head = pool.take(freshHead)
            val rest = pool.drop(freshHead).shuffled(rnd)
            // The freshness guarantee is MEMBERSHIP, not position: pinning the
            // newest finds at the top froze positions 0..N (and the cover
            // mosaic = first 4 positions) across refreshes — users watched the
            // one part of the mix that never moved and read Refresh as a
            // no-op. Shuffle the final window so position 0 and the art
            // rotate every seed while new finds stay guaranteed present.
            return (head + rest.take(cap - head.size)).shuffled(rnd)
        }

        /**
         * #287: recent listening leads, older taste backfills — dedup'd,
         * capped at [limit]. Keeps discovery pointed at what the user played
         * yesterday without collapsing to a single-artist echo chamber when
         * the recent window is thin.
         */
        internal fun <T> blendRecentFirst(recent: List<T>, fallback: List<T>, limit: Int): List<T> =
            (recent + fallback.filterNot { it in recent }).take(limit)

        /**
         * Input-data key for [enqueueOneTime] (single-recipe overload).
         * When present and > 0, [doWork] only refreshes that one recipe
         * instead of iterating every active builtin. Backs the manual
         * "Refresh this mix" action surfaced from the Home long-press
         * menu.
         */
        const val KEY_RECIPE_ID = "stash_mix_refresh_recipe_id"

        /**
         * Input-data key for [enqueueOneTime]'s materialize-only overload.
         * When true, [doWork] LINKS already-drained discovery stubs into the
         * mix playlists but does NOT re-queue discovery candidates and does
         * NOT re-kick the discovery drain. This is the post-drain re-link
         * path ([com.stash.core.data.sync.workers.StashDiscoveryWorker] fires
         * it when it materializes a stub) — running it in full mode formed a
         * runaway refresh⇄drain loop that continuously cleared + reinserted
         * every mix (the user-visible "load 40 tracks, then repopulate with
         * different tracks" churn on multi-genre mixes).
         */
        const val KEY_MATERIALIZE_ONLY = "stash_mix_refresh_materialize_only"

        /**
         * Input-data key for the single-recipe [enqueueOneTime]: the mix made again in today's order (its discoveries rotated by
         * the day, as the day's periodic run rotates them, never reshuffled as a "Refresh this mix" tap reshuffles them). What
         * it is made from changed: "Use your record in mixes" was flipped.
         */
        const val KEY_SAME_DAY = "stash_mix_refresh_same_day"

        /**
         * The mix being made right now, 0 for none. Its songs are on a record and in a queue as they come, so putting it together
         * again leaves the finds it has where they are and only fills the places still free.
         */
        internal const val KEY_MAKING = "stash_mix_refresh_making"

        /** The mix is put together whatever the connection is; with none, from the listener's own songs ([KEY_LATER] does the rest). */
        internal const val KEY_AT_ONCE = "stash_mix_refresh_at_once"

        /**
         * What a mix put together without a connection still misses: the search for new songs. The mix is as long as their library
         * could make it, and it stays so: what is found takes places in it, and none is emptied to wait for a find.
         */
        internal const val KEY_LATER = "stash_mix_refresh_later"

        /** The unique name of [recipeId]'s [KEY_LATER] run, waiting for a connection. */
        fun laterWorkName(recipeId: Long): String = "${ONE_SHOT_WORK_NAME}_later_$recipeId"

        /**
         * The periodic refresh's constraints: battery not low and, while Data saver is on, Wi-Fi
         * ([backgroundNetworkType]). Otherwise no network constraint: the library-only path works
         * offline, and discovery is opportunistic and tolerates being skipped when offline.
         */
        internal fun periodicConstraints(dataSaverOn: Boolean): Constraints = Constraints.Builder()
            .setRequiresBatteryNotLow(true)
            .setRequiredNetworkType(backgroundNetworkType(dataSaverOn, otherwise = NetworkType.NOT_REQUIRED))
            .build()

        /**
         * The automatic full one-shot's constraints (cold start, after a discovery download, Stash
         * Mixes switched on): any connection, Wi-Fi while Data saver is on. Its Last.fm look-ups and
         * discovery queueing are background work. The materialize-only re-link is local and keeps
         * any connection; a mix the user refreshes or makes ([enqueueOneTime] by recipe) is theirs.
         */
        internal fun oneShotConstraints(materializeOnly: Boolean, dataSaverOn: Boolean): Constraints =
            Constraints.Builder()
                .setRequiredNetworkType(if (materializeOnly) NetworkType.CONNECTED else backgroundNetworkType(dataSaverOn))
                .build()

        /** Schedule the periodic refresh: a 24-hour cadence with [periodicConstraints]. */
        suspend fun schedulePeriodic(context: Context) {
            val work = PeriodicWorkRequestBuilder<StashMixRefreshWorker>(
                repeatInterval = 1,
                repeatIntervalTimeUnit = TimeUnit.DAYS,
            )
                .setConstraints(periodicConstraints(DataSaverSnapshot.isOn(context)))
                .build()
            // 2026-05-11: UPDATE (not KEEP) so existing installs reschedule against
            // the current worker spec on the next cold start. KEEP previously meant
            // constraint changes / class changes were ignored across upgrades —
            // a credible cause of "periodic refresh hasn't fired in 3 days" reports.
            // UPDATE can't revive a FAILED job, hence the reviving enqueue.
            WorkManager.getInstance(context).enqueueUniquePeriodicWorkReviving(
                WORK_NAME,
                ExistingPeriodicWorkPolicy.UPDATE,
                work,
            )
        }

        /**
         * Fire a one-shot refresh immediately — used on app launch (at most
         * about once a day, see [StashMixRefreshStamp]) so users see populated
         * mixes without waiting 24 hours for the periodic schedule, by the
         * Stash Mixes switch, and by the post-download chain.
         */
        fun enqueueOneTime(context: Context, materializeOnly: Boolean = false, making: Long? = null) {
            val builder = OneTimeWorkRequestBuilder<StashMixRefreshWorker>()
                .setConstraints(oneShotConstraints(materializeOnly, DataSaverSnapshot.isOn(context)))
            if (materializeOnly) {
                builder.setInputData(androidx.work.workDataOf(KEY_MATERIALIZE_ONLY to true, KEY_MAKING to (making ?: 0L)))
            }
            // REPLACE within each mode: a newer request supersedes a pending
            // one of the same kind (a re-link restarted by a fresh stub picks
            // that stub up too). Across modes the names differ, so a re-link
            // never cancels a full refresh.
            WorkManager.getInstance(context).enqueueUniqueWork(
                oneShotWorkName(materializeOnly),
                androidx.work.ExistingWorkPolicy.REPLACE,
                builder.build(),
            )
        }

        /**
         * The Data saver switch flipped: the automatic full one-shot ([enqueueOneTime], cold start or
         * after a discovery download), if still waiting for its network, is queued again with the new
         * constraint ([requeueIfWaiting]).
         */
        suspend fun requeueAutomaticIfWaiting(context: Context, dataSaverOn: Boolean): Boolean =
            WorkManager.getInstance(context).requeueIfWaiting(
                ONE_SHOT_WORK_NAME,
                OneTimeWorkRequestBuilder<StashMixRefreshWorker>()
                    .setConstraints(oneShotConstraints(materializeOnly = false, dataSaverOn = dataSaverOn))
                    .build(),
            )

        /**
         * Fire a one-shot refresh for a single recipe. Used by the Home
         * long-press "Refresh this mix" action. Distinct unique-work name
         * per recipe id so refreshing mix A doesn't clobber a still-pending
         * refresh of mix B; REPLACE means a rapid double-tap on the same
         * mix coalesces into one job.
         *
         * [making]: the mix was just made or changed in New mix, and its page fills as its songs come in ([KEY_MAKING]).
         *
         * [atOnce]: the mix was just saved in New mix, so it doesn't wait for a connection ([KEY_AT_ONCE]): on a phone in airplane
         * mode it stayed empty until the phone was back online, although the library had all its songs.
         */
        fun enqueueOneTime(context: Context, recipeId: Long, sameDay: Boolean = false, making: Boolean = false, atOnce: Boolean = false) {
            val manager = WorkManager.getInstance(context)
            // This run does what the one still waiting for a connection was going to.
            manager.cancelUniqueWork(laterWorkName(recipeId))
            manager.enqueueUniqueWork(
                "${ONE_SHOT_WORK_NAME}_$recipeId",
                androidx.work.ExistingWorkPolicy.REPLACE,
                forOne(
                    if (atOnce) NetworkType.NOT_REQUIRED else NetworkType.CONNECTED,
                    KEY_RECIPE_ID to recipeId, KEY_SAME_DAY to sameDay, KEY_MAKING to if (making) recipeId else 0L, KEY_AT_ONCE to atOnce,
                ),
            )
        }

        /** The search [recipeId]'s mix couldn't do without a connection, as soon as there is one ([KEY_LATER]). */
        private fun enqueueLater(context: Context, recipeId: Long, making: Long?) {
            WorkManager.getInstance(context).enqueueUniqueWork(
                laterWorkName(recipeId),
                androidx.work.ExistingWorkPolicy.REPLACE,
                forOne(NetworkType.CONNECTED, KEY_RECIPE_ID to recipeId, KEY_MAKING to (making ?: 0L), KEY_LATER to true),
            )
        }

        private fun forOne(network: NetworkType, vararg data: Pair<String, Any?>): OneTimeWorkRequest =
            OneTimeWorkRequestBuilder<StashMixRefreshWorker>()
                .setConstraints(Constraints.Builder().setRequiredNetworkType(network).build())
                .setInputData(androidx.work.workDataOf(*data))
                .build()
    }

    override suspend fun doWork(): Result {
        // Safety net: make sure default recipes exist. Normally seeded at
        // app startup; running here too means a fresh-install user gets
        // their first mixes even if the startup hook is racy with the
        // first WorkManager tick.
        StashMixDefaults.seedIfNeeded(recipeDao)

        val materializeOnly = inputData.getBoolean(KEY_MATERIALIZE_ONLY, false)
        val targetId = inputData.getLong(KEY_RECIPE_ID, -1L)
        val making = inputData.getLong(KEY_MAKING, 0L).takeIf { it > 0L }
        val atOnce = inputData.getBoolean(KEY_AT_ONCE, false)
        val later = inputData.getBoolean(KEY_LATER, false)
        val active = if (targetId > 0L) {
            val one = recipeDao.getById(targetId)?.takeIf { it.isActive }
            if (one == null) {
                Log.d(TAG, "single-recipe refresh: recipe $targetId not found or inactive")
                return Result.success()
            }
            listOf(one)
        } else {
            recipeDao.getActive()
        }
        if (active.isEmpty()) {
            Log.d(TAG, "no active recipes")
            return Result.success()
        }
        Log.i(
            TAG,
            "refreshing ${active.size} Stash Mix(es)" +
                if (targetId > 0L) " (single: ${active.first().name})" else "",
        )
        // v0.9.21: diagnostic snapshot of every active recipe so we can rule
        // out duplicate-recipe / mismatched-id pathologies when a mix
        // mysteriously fails to link survivors.
        recipeDao.getActive().forEach { r ->
            Log.i(
                TAG,
                "  active recipe: id=${r.id} name='${r.name}' " +
                    "playlistId=${r.playlistId} ratio=${r.discoveryRatio} " +
                    "target=${r.targetLength} seed=${r.seedStrategy}",
            )
        }

        val now = System.currentTimeMillis()
        val lastFmConfigured = lastFmCredentials.isConfigured
        val taste = readTaste()
        // Just saved with no connection: the listener's own songs now, and nothing that would only wait for the network to fail.
        val offline = atOnce && !networkAvailable()

        // A mix the person just made or refreshed: its engine starts now, beside the Last.fm profile reads and the
        // library part below, because they are watching it. Its first songs are found once the mix's playlist
        // exists ([linked]).
        val linked = CompletableDeferred<Unit>()
        val early = active.singleOrNull()?.takeIf {
            targetId > 0L && !materializeOnly && !offline && lastFmConfigured && it.discoveryRatio > 0f && it.algo >= 2 &&
                MixSeedStrategy.fromStored(it.seedStrategy) == MixSeedStrategy.TAG_GRAPH
        }?.let { r -> CoroutineScope(currentCoroutineContext()).async { runCatching { queueFittingDiscovery(r, taste, linked, making) } } }

        // Last.fm set up means this run has a network part (personas, discovery seeds): it must start online to count.
        networkPartWorked = !lastFmConfigured || networkAvailable()
        // Whether anything can be found now. With nothing to look with, no place waits for a find.
        val canSearch = lastFmConfigured && networkPartWorked

        val username = sessionPreference.session.first()?.username
        // The Last.fm profile reads (ten requests, seconds) only feed the queueing of new songs. A re-link queues
        // none, and a mix just made by hand queues from its own picks ([early]): neither waits for them.
        val needsProfile = !materializeOnly && !offline && early == null
        val personas = if (needsProfile && lastFmConfigured && !username.isNullOrBlank()) {
            // v0.9.16: Bound the persona fetch — 5 periods × 2 endpoints =
            // 10 sequential HTTP calls. With a slow connection or upstream
            // hiccup, OkHttp's default timeouts could stack into multiple
            // minutes and blow past WorkManager's 10-min budget. 30s ceiling
            // means we degrade gracefully to library-only seeding when
            // Last.fm is sluggish; the next refresh tries again.
            runCatching {
                withTimeout(30_000L) { fetchPersonas(username) }
            }.getOrElse { e ->
                Log.w(TAG, "persona fetch failed/timed-out, falling back to local seeds", e)
                null
            }.let { fetched ->
                if (fetched?.allCameBack != true) networkPartWorked = false
                fetched?.personas ?: LastFmPersonas.EMPTY
            }
        } else LastFmPersonas.EMPTY

        // v0.9.20: pre-sort by dedup priority so the most-restrictive
        // recipes claim their natural picks before more-permissive ones
        // see them. excludeIds accumulates library + discovery ids
        // across iterations and is threaded into both generate() and
        // materializeMix() — guarantees no track appears in two
        // playlists in a single refresh run.
        val orderedRecipes = active.sortedBy { recipeDedupPriority(it) }
        val excludeIds = mutableSetOf<Long>()

        // #287: manual single-recipe refresh rotates on every tap; periodic
        // batch runs rotate once per day (stable within the day so the
        // idempotency backstop still suppresses same-day no-op flashes).
        val rotationSeed = if (targetId > 0L && !inputData.getBoolean(KEY_SAME_DAY, false)) now else now / DAY_MS

        // v0.9.20 follow-up: single-recipe path needs explicit seeding from the
        // OTHER mixes' current playlist contents. The batch-mode loop accumulates
        // excludeIds naturally as it iterates; the single-element loop has nothing
        // to accumulate, so we seed it manually from the materialized state of the
        // other builtin mixes. Effect: manual refresh of one mix no longer overlaps
        // with whatever is currently in the others.
        if (targetId > 0L) {
            val otherPlaylistIds = recipeDao.getActive()
                .filter { it.id != targetId && it.playlistId != null }
                .mapNotNull { it.playlistId }
            if (otherPlaylistIds.isNotEmpty()) {
                excludeIds += playlistDao.getTrackIdsForPlaylists(otherPlaylistIds)
            }
        }

        for (recipe in orderedRecipes) {
            // Snapshot to an immutable Set per iteration so callees can't
            // observe (or accidentally mutate) the accumulator, and so
            // tests / future tracing can see exactly what was excluded
            // at the moment of the call.
            val excludeSnapshot = excludeIds.toSet()
            val tracks = mixGenerator.generate(recipe, excludeSnapshot, taste, offline = offline)

            // Empty-tracks skip is only safe for library-only recipes
            // (discoveryRatio == 0). Pure-discovery recipes like "Stash
            // Discover" (ratio = 1.0) produce an empty generator result
            // by design — the playlist gets its content from the
            // discovery re-link pass inside materializeMix + the async
            // StashDiscoveryWorker. Skipping them here would keep stale
            // pre-retune content in the playlist forever.
            if (tracks.isEmpty() && recipe.discoveryRatio == 0f) {
                Log.d(TAG, "'${recipe.name}' produced 0 tracks and has no discovery — skipping materialize")
                continue
            }

            // #287: serialize materialization across worker instances — the
            // manual single-recipe refresh and the chained batch pass can run
            // concurrently (separate WorkManager unique chains), and the
            // clear-then-reinsert membership write is not atomic. Observed on
            // device: two runs 10s apart interleaved and left Daily Discover
            // with 25 of 39 rows (and a wrong count) — a torn playlist.
            // Only this write is locked, not the whole run: a full refresh
            // spends most of its time on network calls, and a "Refresh this
            // mix" tap shouldn't wait for them. `recipe` was read before the
            // lock, so materializeMix also finds the playlist by its source id.
            val result = materializeMutex.withLock {
                materializeMix(
                    recipe, tracks, now, excludeSnapshot, rotationSeed, taste,
                    // Its own refresh queues what it looks for next; the re-link after that search has the last word.
                    keepFinds = materializeOnly && recipe.id == making,
                    searching = canSearch && !later && recipe.keepsItsLength && ((recipe.id == targetId && !materializeOnly) || refreshRuns(recipe.id)),
                )
            }
            recipeDao.setPlaylistId(recipe.id, result.playlistId)
            recipeDao.setLastRefreshedAt(recipe.id, now)
            linked.complete(Unit)

            // v0.9.20: accumulate so the next recipe in the ordering doesn't re-pick these.
            excludeIds += result.ownIds
            excludeIds += result.discoveryIds

            // Discovery — opportunistic. Don't block refresh success on it.
            // Skipped in materialize-only mode: the post-drain re-link must not
            // queue MORE candidates (that's the loop's fuel).
            if (offline) {
                Log.i(TAG, "'${recipe.name}': no connection, made from the library")
            } else if (recipe.discoveryRatio > 0f && lastFmConfigured && !materializeOnly) {
                runCatching { if (early != null) early.await().getOrThrow() else queueDiscoveryForRecipe(recipe, personas, taste) }
                    .onFailure {
                        networkPartWorked = false
                        Log.w(TAG, "discovery queueing failed for '${recipe.name}'", it)
                    }
            } else if (recipe.discoveryRatio > 0f && !lastFmConfigured && !materializeOnly) {
                Log.i(TAG, "'${recipe.name}': no discovery this run, Last.fm isn't configured")
            }
        }

        // v0.9.38 — hydrate fresh stream-only stubs with art + duration.
        // StashDiscoveryWorker lands those rows bare; without this chain
        // they'd render empty in the mix until the player resolves a
        // queue window at play time (conversation 2026-05-28). Fire-and-
        // forget — backfill failure must never block a successful refresh,
        // so the enqueue itself is guarded (e.g. WorkManager not yet
        // initialised in a unit-test JVM throws IllegalStateException).
        // A mix the user made or refreshed (by recipe) gets its art on any connection.
        runCatching { ArtBackfillWorker.enqueueFromMixRefresh(applicationContext, userAsked = targetId > 0L) }
            .onFailure { Log.w(TAG, "art-backfill enqueue failed; refresh still succeeded", it) }

        // A mix that is shared by link has other songs now: its followers get them too, not only after the next sync.
        if (changedAMix) {
            runCatching { SharedMixPublishWorker.enqueue(applicationContext, delaySeconds = 30) }
                .onFailure { Log.w(TAG, "couldn't queue the shared mixes; the next start or sync sends them", it) }
        }

        // A full run (every mix, discovery queued) is what the cold-start one-shot repeats; stamp it so the next cold
        // start within the day skips it (StashMixRefreshStamp). A single-mix or re-link run doesn't count, and neither
        // does one whose network part didn't work (networkPartWorked): offline, the next online cold start runs it again.
        // Never fails the refresh, which already worked.
        if (targetId <= 0L && !materializeOnly) {
            if (networkPartWorked && (!lastFmConfigured || networkAvailable())) {
                runCatching { StashMixRefreshStamp(applicationContext).markFullRefresh() }
                    .onFailure { Log.w(TAG, "couldn't stamp the full refresh; the next cold start runs one again", it) }
            } else {
                Log.i(TAG, "full refresh not recorded: its network part didn't work, so the next cold start runs one")
            }
        }

        // Drain the discovery_queue we just FILLED. queueDiscoveryForRecipe
        // above only enqueues PENDING candidate rows — it does not turn them
        // into stream-only stubs; StashDiscoveryWorker does. Without this kick
        // a freshly-created/refreshed mix sits empty ("Building your mix…")
        // until the once-daily periodic sweep happens to run, because the
        // only other drain trigger — the parallel kick in MixBuilderViewModel
        // .save() — races this fill and usually runs before the PENDING rows
        // exist (the Last.fm tag queries here take seconds). Kicking the drain
        // at the END of the fill closes that race for every refresh path
        // (create, manual "Refresh this mix", periodic). Guarded + REPLACE:
        // a test-JVM WorkManager throws, and rapid double-fills coalesce.
        // Loop-break: in materialize-only mode (the post-drain re-link kicked
        // by StashDiscoveryWorker) we must NOT re-kick the drain. Doing so
        // formed a runaway refresh⇄drain cycle that continuously cleared +
        // reinserted every mix. The normal refresh path still kicks it so
        // freshly-queued candidates get drained once.
        // Without a connection there is nothing to drain with: the search that follows once there is one ends in a drain of its own.
        // The connection can also have gone while the search ran, and then it found less than there is.
        val cutOff = atOnce && (offline || !networkAvailable())
        if (cutOff && lastFmConfigured && active.single().discoveryRatio > 0f) {
            runCatching { enqueueLater(applicationContext, targetId, making) }
                .onFailure { Log.w(TAG, "couldn't queue the search for later; the daily refresh does it", it) }
        }
        if (!materializeOnly && !cutOff) {
            runCatching {
                StashDiscoveryWorker.enqueueOneTime(
                    applicationContext,
                    downloadNetworkPreference.current(),
                    expedited = true,
                    making = making,
                )
            }.onFailure { Log.w(TAG, "discovery drain enqueue failed; refresh still succeeded", it) }
        }

        return Result.success()
    }

    /**
     * Your record's taste for this run ([RecordMixTaste.current]): null with none, or when it can't be read (a mix is never held
     * up by the record).
     */
    private suspend fun readTaste(): MixTaste? {
        val taste = try {
            recordMixTaste.current()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "your record's taste couldn't be read; mixes without it", e)
            null
        }
        if (taste != null) {
            Log.i(TAG, "your record: ${taste.artists.size} seed artists, ${taste.avoid.size} songs kept out, ${taste.weights.size} weighted")
        }
        return taste
    }

    /**
     * Output of [materializeMix]. Carries the just-created/updated
     * playlist id (existing return) AND the discovery-survivor track ids
     * the materialization inserted, so [doWork]'s outer cross-mix dedup
     * loop can add them to its accumulating excludeIds set.
     */
    private data class MaterializeResult(
        val playlistId: Long,
        val discoveryIds: List<Long>,
        /** The listener's own songs in it. */
        val ownIds: List<Long>,
    )

    /** Whether [recipeId]'s own refresh is still on its way: its songs are being looked for. */
    private suspend fun refreshRuns(recipeId: Long): Boolean = try {
        WorkManager.getInstance(applicationContext).getWorkInfosForUniqueWorkFlow("${ONE_SHOT_WORK_NAME}_$recipeId").first().any { !it.state.isFinished }
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        false // no WorkManager (a unit test's JVM)
    }

    /**
     * Cross-mix track-dedup priority. Most-restrictive recipes go first
     * so they claim their natural picks; most-permissive last so it
     * picks up the leftovers.
     *
     *  - First Listen (1.0 discovery, library-blind) — has no opinion on
     *    the library pool; claims TAG_GRAPH survivors first.
     *  - Recommended by Last.fm (1.0 discovery, library-blind; issue #255)
     *    — same reasoning as First Listen: a pure-discovery recipe claims
     *    its TRACK_SIMILAR survivors before library-mixed recipes see them.
     *  - Deep Cuts (0.85 discovery) — claims TRACK_SIMILAR survivors and
     *    a sparse library slice next.
     *  - Daily Discover (0.85 discovery) — most permissive on the
     *    library slice; claims ARTIST_SIMILAR survivors last.
     *  - Non-builtins / unknown — last (99).
     *
     * Keyed by name rather than id because builtin id values aren't
     * stable across reseeds.
     */
    private fun recipeDedupPriority(recipe: StashMixRecipeEntity): Int = when (recipe.name) {
        "First Listen" -> 1
        LastFmRecommendationSource.RECIPE_NAME -> 2
        "Deep Cuts" -> 3
        "Daily Discover" -> 4
        else -> 99
    }

    /**
     * Find-or-create a playlist row for this recipe, then replace its
     * tracklist with [picked] in correct order. Returns a
     * [MaterializeResult] with the playlist_id and the discovery-survivor
     * track ids actually inserted, so the caller can fold those into the
     * cross-mix excludeIds accumulator for subsequent recipes.
     *
     * [keepFinds]: the mix is being made ([KEY_MAKING]), so the songs it has stay, the listener's own too ([withOwnSongsKept]).
     * [searching]: more finds for it may come, so the listener's own songs don't
     * take the places left for them yet.
     */
    private suspend fun materializeMix(
        recipe: StashMixRecipeEntity,
        picked: List<TrackEntity>,
        now: Long,
        excludeIds: Set<Long>,
        rotationSeed: Long,
        taste: MixTaste? = null,
        keepFinds: Boolean = false,
        searching: Boolean = false,
    ): MaterializeResult {
        // Existing playlist: verify it's still there (could have been
        // deleted by the user). If gone, fall through to re-create.
        // Else find the mix's row by source_id. Two cases leave the recipe
        // without the id of a row that exists: two runs that started together
        // (both read the recipe before either created the playlist; on first
        // launch the one-shot and the daily refresh do exactly that), and a
        // run that created the row but died before recipeDao.setPlaylistId.
        // Inserting it again would throw on the UNIQUE source_id index, and a
        // periodic run that throws is FAILED for good.
        val sourceId = "stash_mix_${recipe.id}"
        val existing = recipe.playlistId
            ?.let { playlistDao.getById(it) }
            ?.takeIf { it.type == PlaylistType.STASH_MIX }
            ?: playlistDao.findBySourceId(sourceId)?.takeIf { it.type == PlaylistType.STASH_MIX }
        val tracks = if (keepFinds && existing != null) withOwnSongsKept(existing.id, picked, recipe, taste) else picked

        // ── v0.9.42 idempotency backstop ──────────────────────────────────
        // Compute the discovery survivors (and therefore the FULL ordered
        // trackId list that WOULD be written) BEFORE touching the playlist.
        // This lets us short-circuit a no-op refresh: if the set we're about
        // to write equals what's already there (same ids, same order), we
        // skip the destructive clear + reinsert that causes the visible
        // "tracks vanish then repopulate" flash. This is a backstop for any
        // refresh that re-runs with an identical result (the primary fix is
        // gating the worker loop in DiscoveryDownloadWorker).
        //
        // The discovery computation below depends only on `librarySet` and
        // the recipe (the candidate query is keyed by recipe.id, not by the
        // playlist's current cross-refs), so it is safe to run before the
        // membership is rebuilt.
        // Re-link any Discovery-sourced tracks that this recipe has
        // already accepted on previous refreshes. Without this, every
        // weekly refresh wiped the Discovery slots when the playlist was
        // cleared above, the next orphan-sweep deleted the audio files,
        // and the mix silently degenerated to 100% library tracks — the
        // user's "Stash Discover" ended up being a random unplayed slice
        // of their own imports. See the audit in conversation 2026-04-21.
        //
        // Library tracks already own positions 0..tracks.size-1, so we
        // append discovery survivors after them. Dedup against the set
        // we just inserted in case generator + discovery both surface
        // the same track (possible if a Discovery download completed and
        // then showed up in the user's library in some other way).
        val librarySet = tracks.mapTo(HashSet(tracks.size)) { it.id }
        // v0.9.15: Filter out blocked identities. Without this, a track
        // that was discovered + downloaded + later blocked would re-link
        // into the mix on every refresh because the discovery queue's
        // DONE row is keyed by track id, not identity. `filter` doesn't
        // accept suspend lambdas, so the blocklist check is a manual
        // loop that calls the suspend guard sequentially.
        // v0.9.19 follow-up: cap discovery survivors at the recipe's stated
        // slot count (MixSlots: targetLength * discoveryRatio, rounded; the
        // library slice gets the rest, so the two add up to targetLength). DAO
        // query orders by completed_at DESC so newest-DONE survivors win when
        // we have to cut. Daily Discover is all recommendations: 40 places
        // here, an empty library slice, and no library backfill when the
        // backlog is short (MixGenerator Step 8 only fills recipes under 50%).
        //
        // v0.9.20: filter via excludeIds; over-fetch so post-filter still
        // fills the cap. Worst case: every excluded id was a survivor — we
        // still come back with `discoveryCap` distinct ids. Bounded — the
        // DAO's ORDER BY completed_at DESC + LIMIT means we just slide the
        // window further down the survivor list.
        // A mix that keeps its length has places for more when the listener's own songs don't fill theirs: a mix of 15 with
        // none of theirs that fit is 15 finds, not 8.
        val slots = MixSlots.of(recipe)
        val discoveryCap = if (recipe.keepsItsLength) slots.findsBeside(tracks.size) else slots.discovery
        // Generous over-fetch: in pathological pool-overlap cases (e.g. Deep
        // Cuts' TRACK_SIMILAR pool ~95% overlapping First Listen's TAG_GRAPH
        // pool because a user's top-tracks naturally share tags with the
        // wider taste graph) the older limit could exhaust before we found
        // discoveryCap survivors. Headroom is bounded by the total recipe
        // backlog — DAO query has its own LIMIT clause.
        //
        // v0.9.37: swap to playlistDao.getStreamableOrDoneTrackIdsForRecipe
        // so stream-only DONE rows (is_downloaded=0, is_streamable=1) also
        // make it into the Mix playlist. The new DAO method has NO limit
        // parameter (kept the query simple — the spec's Section 8 still
        // owns the per-recipe cap revisit). We trim post-fetch with .take
        // to preserve the over-fetch headroom semantics from above. ORDER
        // BY completed_at DESC inside the query means .take still slides
        // newest-first.
        // #287: consider the recipe's whole DONE backlog (bounded) instead of
        // a thin newest-first window — rotation needs breadth to rotate over.
        // distinct() before the cut: one song can have several DONE queue rows
        // for the recipe (seen on a phone: 60 repeats in the first 500), and a
        // repeat let the rotation pick it twice. The second insert was dropped
        // (same playlist + track), leaving a gap in the positions and a count
        // one higher than the rows (39 rows, "40 tracks"). distinct() keeps the
        // first, newest occurrence, so the order stays newest-first.
        val rawCandidateIds = playlistDao
            .getStreamableOrDoneTrackIdsForRecipe(recipe.id)
            .distinct()
            .take(SURVIVOR_POOL_LIMIT)
        // An artist left out of the mix later takes their finds out of it too.
        val leftOut = com.stash.core.data.mix.LeftOut.of(recipe)
        val theirs = if (leftOut.isEmpty || rawCandidateIds.isEmpty()) {
            emptySet()
        } else {
            trackDao.getByIds(rawCandidateIds).filter { it.artist in leftOut }.mapTo(HashSet()) { it.id }
        }
        val notInLibrary = rawCandidateIds.filter { it !in librarySet && it !in theirs }
        // Your record's taste: a find it keeps out (hidden on Spotify, always skipped) leaves before the window is cut, so the mix
        // still fills its places (stash-player discover/mix.ts `discoveryWindow`)
        val nonLibraryCandidates = if (taste == null || taste.avoid.isEmpty() || notInLibrary.isEmpty()) {
            notInLibrary
        } else {
            val out = trackDao.getByIds(notInLibrary).filter { taste.avoids(it.title, it.artist) }.mapTo(HashSet()) { it.id }
            Log.i(TAG, "'${recipe.name}': your record avoided ${out.size} of ${notInLibrary.size} finds")
            notInLibrary.filter { it !in out }
        }
        // v0.9.21: soft cross-mix dedup. Prefer survivors not already claimed
        // by an earlier-ordered mix; if dedup leaves us below the cap, backfill
        // from the shared pool rather than ship an empty discovery section.
        // Without this, recipes that draw from overlapping Last.fm pools
        // (TRACK_SIMILAR ∩ TAG_GRAPH ≈ everywhere) silently collapsed to
        // library-only when refreshed after their peers had already grabbed
        // the shared candidates. See conversation 2026-05-12: Deep Cuts had
        // 102 recipe-4 downloaded tracks but 0 discovery survivors.
        val candidates = nonLibraryCandidates.toHashSet()
        val kept = if (keepFinds && existing != null) {
            playlistDao.getOrderedTrackIdsForPlaylist(existing.id).filter { it in candidates }.take(discoveryCap)
        } else {
            emptyList()
        }
        val room = discoveryCap - kept.size
        val (preferredRaw, sharedIds) = (if (kept.isEmpty()) nonLibraryCandidates else nonLibraryCandidates - kept.toSet())
            .partition { it !in excludeIds }
        // #287: unheard discoveries outrank repeats — rotation exists to
        // serve NEW music, so the pool orders unplayed-first (each half
        // stays newest-first internally; the rotation's guaranteed head is
        // therefore the newest UNHEARD finds).
        val playedIds = if (preferredRaw.isEmpty()) {
            emptySet()
        } else {
            listeningEventDao.getPlayedTrackIdsAmong(preferredRaw).toHashSet()
        }
        val (unplayedPool, playedPool) = preferredRaw.partition { it !in playedIds }
        val preferredIds = unplayedPool + playedPool
        val survivorCandidates = if (preferredIds.size >= room) {
            rotateSurvivorWindow(preferredIds, room, rotationSeed)
        } else {
            val backfill = sharedIds.take(room - preferredIds.size)
            if (backfill.isNotEmpty()) {
                Log.i(
                    TAG,
                    "'${recipe.name}': dedup left ${preferredIds.size}/$room unique survivors; " +
                        "backfilled ${backfill.size} from cross-mix pool",
                )
            }
            preferredIds + backfill
        }
        // One song once: neither a find's radio edit beside it, nor another version of one of the listener's own songs here.
        val once = OneSong.Once().apply { tracks.forEach { add(it.artist, it.title) } }
        val songs = trackDao.getMixSongs(nonLibraryCandidates).associateBy { it.id }
        val discoveryTrackIds = buildList {
            // The rest stands behind the window: a blocked song, or one that is in already, leaves its place to the next one.
            for (trackId in LinkedHashSet(kept + survivorCandidates + preferredIds + sharedIds)) {
                if (size >= discoveryCap) break
                val song = songs[trackId]
                if (song != null && once.has(song.artist, song.title) || blocklistGuard.isBlockedByTrackId(trackId)) continue
                add(trackId)
                song?.let { once.add(it.artist, it.title) }
            }
        }
        Log.i(
            TAG,
            "'${recipe.name}' (id=${recipe.id}) link: raw=${rawCandidateIds.size} " +
                "nonLib=${nonLibraryCandidates.size} preferred=${preferredIds.size} " +
                "shared=${sharedIds.size} cap=$discoveryCap linked=${discoveryTrackIds.size} " +
                "excludeIds.size=${excludeIds.size}",
        )
        // The full ordered membership we are about to write: library slice
        // (generator order) followed by discovery survivors.
        // #287 follow-up: a discovery-led mix leads WITH its discoveries —
        // fresh finds own the top of the list, the cover mosaic (built from
        // the first 4 positions), and the first tap of Play. Under the old
        // library-first order a successful rotation was visually invisible:
        // same openers, same art, same count — users read Refresh as a no-op.
        // Library-led mixes keep their library-first order.
        val discoveryFirst = recipe.discoveryRatio >= 0.5f
        // distinct(): a song is one row in the playlist (a repeat insert is
        // dropped), so the list written, compared and counted holds it once.
        // The mix is as long as it was asked to be: a place no find came for goes to another of the listener's songs ([tracks] runs
        // past the library's places for that, MixGenerator Step 8), and the next find takes it over. While its songs are still
        // being looked for those places wait, so it only grows on the page that shows it being made, and in the queue.
        val ownPlaces = if (searching) slots.library else (recipe.targetLength - discoveryTrackIds.size).coerceAtLeast(slots.library)
        val own = tracks.map { it.id }.take(ownPlaces)
        val finalOrderedIds = if (discoveryFirst) {
            discoveryTrackIds + own
        } else {
            own + discoveryTrackIds
        }.distinct()
        val totalCount = finalOrderedIds.size

        // v0.9.42: idempotency short-circuit. If the playlist already exists
        // and its current ordered membership is identical to what we'd write,
        // skip the clear + reinsert entirely — no visible flash, no orphan
        // churn. We still leave the existing art/count alone in this branch
        // because membership (hence cover + count) is unchanged.
        if (existing != null) {
            val current = playlistDao.getOrderedTrackIdsForPlaylist(existing.id)
            if (current == finalOrderedIds) {
                Log.i(
                    TAG,
                    "'${recipe.name}' (id=${existing.id}) unchanged — skipping re-materialize",
                )
                // Name can still drift (e.g. a recipe rename) even when the
                // track set matches; keep that cheap, non-destructive update.
                playlistDao.updateName(existing.id, recipe.name)
                // The cover can too: discovery stubs get their art after they are
                // linked (ArtBackfillWorker), so a mix first built from art-less
                // stubs would keep a blank cover until its membership changed.
                playlistDao.refreshMixCover(existing.id)
                return MaterializeResult(existing.id, discoveryTrackIds, own)
            }
        }

        // Rewrite membership ATOMICALLY (audit: the old clear → reinsert →
        // count ran as separate autocommits, so a concurrent track delete —
        // user delete or the orphan sweep — hit insertCrossRef with FK 787
        // and left the mix a torn prefix, whose unlinked survivors the next
        // sweep then garbage-collected). Inside one transaction the same
        // race rolls the whole rewrite back: the mix keeps its previous
        // membership and the next refresh simply retries. totalCount ==
        // finalOrderedIds.size, so the count lands inside the txn too.
        val nowInstant = Instant.ofEpochMilli(now)
        val playlistId = if (existing != null) {
            playlistDao.replaceMixMembership(
                playlistId = existing.id,
                orderedTrackIds = finalOrderedIds,
                name = recipe.name,
                addedAt = nowInstant,
            )
            changedAMix = true
            existing.id
        } else {
            val firstArt = tracks.firstNotNullOfOrNull { it.albumArtUrl }
            val newPlaylist = PlaylistEntity(
                name = recipe.name,
                source = MusicSource.BOTH,
                sourceId = sourceId,
                type = PlaylistType.STASH_MIX,
                trackCount = tracks.size,
                artUrl = firstArt,
                syncEnabled = true,
                isActive = true,
            )
            playlistDao.createMixWithMembership(newPlaylist, finalOrderedIds, nowInstant)
        }

        // v0.9.40: build an album mosaic from the FULL linked track set
        // (library slice + stream-only discovery survivors), not just the
        // library `tracks` — otherwise 100%-discovery mixes (every custom mix
        // and First Listen) get a blank cover even though their stream-only
        // tracks carry album art. Up to 4 distinct arts, "|"-joined: the mix
        // card renders a tile mosaic, and single-image call sites take the
        // first (PlaylistMapper). Recomputed every refresh, so the mosaic
        // fills in once stub art is backfilled (ArtBackfillWorker also rebuilds
        // it after filling art). Cosmetic, so it deliberately stays OUTSIDE the
        // membership transaction, reading the committed rows.
        playlistDao.refreshMixCover(playlistId)
        return MaterializeResult(playlistId, discoveryTrackIds, own)
    }

    /**
     * [picked] with the listener's own songs that the mix already has put first. A mix fills up over several passes, and each
     * picks their songs anew: a song played since, or a tag read since, changed the pick, so songs left the mix while "Up next"
     * still played them. One that may not be in it any more (blocked, its artist left out, nothing to play) still goes.
     */
    private suspend fun withOwnSongsKept(
        playlistId: Long,
        picked: List<TrackEntity>,
        recipe: StashMixRecipeEntity,
        taste: MixTaste?,
    ): List<TrackEntity> {
        val finds = playlistDao.getStreamableOrDoneTrackIdsForRecipe(recipe.id).toHashSet()
        val there = playlistDao.getOrderedTrackIdsForPlaylist(playlistId).filter { it !in finds }
        if (there.isEmpty()) return picked
        val byId = picked.associateBy { it.id }
        val rows = byId + trackDao.getByIds(there.filter { it !in byId }).associateBy { it.id }
        val leftOut = com.stash.core.data.mix.LeftOut.of(recipe)
        val once = OneSong.Once()
        val stay = mutableListOf<TrackEntity>()
        for (track in there.mapNotNull { rows[it] }) {
            val gone = !(track.isDownloaded || track.isStreamable) || track.artist in leftOut ||
                taste?.avoids(track.title, track.artist) == true || blocklistGuard.isBlockedByTrackId(track.id)
            if (!gone && once.add(track.artist, track.title)) stay += track
        }
        val others = picked.filter { once.add(it.artist, it.title) }
        return (stay + others).take(maxOf(picked.size, stay.size))
    }

    /**
     * v0.9.16: Per-recipe candidate generation, dispatched by the
     * recipe's [StashMixRecipeEntity.seedStrategy]. Each strategy
     * inputs different signals from the user's personas + library;
     * [MixSeedGenerator] handles the Last.fm calls + rate limiting and
     * returns the candidate list, which we hand off to
     * [MixGenerator.queueDiscoveryCandidates] for blocklist + dedup
     * filtering before insertion.
     */
    private suspend fun queueDiscoveryForRecipe(
        recipe: StashMixRecipeEntity,
        personas: LastFmPersonas,
        taste: MixTaste? = null,
    ) {
        val strategy = MixSeedStrategy.fromStored(recipe.seedStrategy)
        if (strategy == MixSeedStrategy.NONE) return

        // TAG_GRAPH recipes seed from their OWN resolved tags (genres+moods+era),
        // not the user's global top tags — the custom-mix + retuned-Deep-Cuts path.
        // Other strategies keep the persona-seeded path below, unchanged.
        if (strategy == MixSeedStrategy.TAG_GRAPH) {
            if (recipe.algo >= 2) queueFittingDiscovery(recipe, taste) else queueTagSeededDiscovery(recipe, taste)
            return
        }

        val nowMs = System.currentTimeMillis()
        val since = nowMs - AFFINITY_LOOKBACK_DAYS * 24 * 60 * 60 * 1000
        val recentSince = nowMs - RECENT_LISTENING_LOOKBACK_MS

        // #287: yesterday's listening LEADS the seed chain — a "Daily"
        // discover should chase what the user actually played in the last
        // day or two, not a month-old persona. The older-taste tiers
        // (persona 1-month > local 180d > library-top) become the blend
        // backfill so a thin recent window never narrows discovery to a
        // single-artist echo chamber. Recent-first seeds also vary the
        // Last.fm query keys day to day, which keeps the proxy's edge cache
        // from pinning the candidate pools for its full TTL.
        val recentArtists = listeningEventDao
            .getTopArtistsSince(recentSince, TOP_ARTISTS_LIMIT)
            .map { it.artist }
        val seedArtists = if (taste != null && strategy == MixSeedStrategy.ARTIST_SIMILAR) {
            tasteSeeds(recipe, recentArtists, personas, since, taste)
        } else {
            val affinityArtists = personas.topArtistsByPeriod[LastFmPeriod.ONE_MONTH]
                ?.takeIf { it.isNotEmpty() }
                ?.take(TOP_ARTISTS_LIMIT)?.map { it.name }
                ?: listeningEventDao.getTopArtistsSince(since, TOP_ARTISTS_LIMIT)
                    .map { it.artist }
                    .ifEmpty { trackDao.getTopArtistsByTrackCount(TOP_ARTISTS_LIMIT) }
            blendRecentFirst(recentArtists, affinityArtists, TOP_ARTISTS_LIMIT)
        }

        // v0.9.20 PR 8: seedTracks gets the same fallback chain as
        // seedArtists (persona > local events > library top-by-LFM-playcount),
        // now likewise led by the recent-listening blend.
        val recentTracks = listeningEventDao
            .getTopTracksByLocalPlays(recentSince, 20)
            .map { it.artist to it.title }
        val affinityTracks: List<Pair<String, String>> = personas.topTracksByPeriod[LastFmPeriod.ONE_MONTH]
            ?.takeIf { it.isNotEmpty() }
            ?.take(20)?.map { it.artist to it.title }
            ?: listeningEventDao.getTopTracksByLocalPlays(since, 20)
                .map { it.artist to it.title }
                .ifEmpty {
                    trackDao.getTopTracksByLfmPlaycount(20)
                        .map { it.artist to it.title }
                }
        val seedTracks = blendRecentFirst(recentTracks, affinityTracks, 20)

        val topTags = mixGenerator.computeUserTopTags(limit = 10)

        val candidates = seedGenerator.generate(
            strategy = strategy,
            seedArtists = seedArtists,
            topTags = topTags,
            seedTracks = seedTracks,
            personas = personas,
        )
        if (candidates.isEmpty()) {
            // An empty Daily Discover hides its Home slot, so say why the run found nothing. Counts only:
            // artist names say what someone listens to.
            Log.i(
                TAG,
                "'${recipe.name}': 0 candidates via $strategy from ${seedArtists.size} seed artists, " +
                    "${seedTracks.size} seed tracks, ${topTags.size} tags (${recentArtists.size} recent artists)",
            )
            return
        }

        // v0.9.20: pre-filter against library + skip-ban so discovery_queue
        // PENDING rows represent genuinely-new music, not "rediscovery" hits.
        val libraryKeys = trackDao.getLibraryCanonicalKeys().toHashSet()
        val skipBannedKeys = trackSkipEventDao
            .getEarlySkipBannedCanonicalKeys(
                minSkips = DISCOVERY_SKIP_BAN_MIN_COUNT,
                sinceMs = System.currentTimeMillis() - DISCOVERY_SKIP_BAN_WINDOW_MS,
                maxPositionMs = DISCOVERY_SKIP_BAN_MAX_POSITION_MS,
            )
            .toHashSet()

        val filtered = candidates.filter { candidate ->
            val key = canonicalKey(candidate.artist, candidate.title)
            key !in libraryKeys && key !in skipBannedKeys
        }

        val final = if (filtered.size >= MIN_DISCOVERY_POOL_AFTER_FILTER) {
            filtered
        } else {
            // Fallback: top off with TAG_GRAPH candidates (different strategy
            // typically yields different artists, so library overlap is lower).
            // Same filters applied. withTimeout protects WorkManager's 10-minute
            // budget — mirrors the existing 30s persona-fetch timeout.
            val tagFallback = runCatching {
                withTimeout(SEED_FALLBACK_TIMEOUT_MS) {
                    seedGenerator.generate(
                        strategy = MixSeedStrategy.TAG_GRAPH,
                        seedArtists = emptyList(),
                        topTags = topTags,
                        seedTracks = emptyList(),
                        personas = personas,
                    )
                }
            }.getOrElse {
                Log.w(TAG, "'${recipe.name}': TAG_GRAPH fallback timed out / failed", it)
                emptyList()
            }.filter { candidate ->
                val key = canonicalKey(candidate.artist, candidate.title)
                key !in libraryKeys && key !in skipBannedKeys
            }
            Log.i(
                TAG,
                "'${recipe.name}': filtered pool (${filtered.size}) below floor; " +
                    "appending ${tagFallback.size} TAG_GRAPH fallback candidates",
            )
            filtered + tagFallback
        }

        if (final.isEmpty()) {
            Log.w(TAG, "'${recipe.name}': all candidates filtered out (library + skips); skipping queue")
            return
        }

        Log.i(
            TAG,
            "'${recipe.name}': ${final.size} candidates via $strategy " +
                "(${candidates.size - filtered.size} filtered as library/banned)",
        )
        mixGenerator.queueDiscoveryCandidates(recipe, final, taste)
    }

    /**
     * Daily Discover's seeds with Your record (stash-player `discover/mix.ts` `seedArtists`): this phone's own (the last 48 hours,
     * then the Last.fm month or the local 180 days, [blendRecentFirst] as ever), with the taste's seed artists not among them
     * keeping `max(3, 8 - own)` places ([MixTaste.blendSeeds]). No own seeds: the taste alone, before the library's top artists
     * (those are not "own": they are what the library holds, not what was played).
     */
    private suspend fun tasteSeeds(
        recipe: StashMixRecipeEntity,
        recentArtists: List<String>,
        personas: LastFmPersonas,
        since: Long,
        taste: MixTaste,
    ): List<String> {
        val longRun = personas.topArtistsByPeriod[LastFmPeriod.ONE_MONTH]
            ?.takeIf { it.isNotEmpty() }
            ?.take(TOP_ARTISTS_LIMIT)?.map { it.name }
            ?: listeningEventDao.getTopArtistsSince(since, TOP_ARTISTS_LIMIT).map { it.artist }
        val own = blendRecentFirst(recentArtists, longRun, TOP_ARTISTS_LIMIT)
        val blend = MixTaste.blendSeeds(own, taste.artists)
        val ownKept = blend.count { it in own }
        val seeds = if (blend.isNotEmpty()) {
            blend
        } else {
            blendRecentFirst(recentArtists, trackDao.getTopArtistsByTrackCount(TOP_ARTISTS_LIMIT), TOP_ARTISTS_LIMIT)
        }
        val from = if (own.isNotEmpty()) "plays" else if (blend.isNotEmpty()) "history" else "library"
        // Counts only: logs can go out with shared diagnostics, and artist names say what someone listens to
        Log.i(TAG, "'${recipe.name}': ${seeds.size} seeds from $from: $ownKept of ${own.size} own, ${blend.size - ownKept} from your record")
        return seeds
    }

    /**
     * A v2 mix's new songs ([MixPool]): only songs whose own tags carry every pick, and inside the years when the mix has them.
     * Nothing is relaxed when few fit: the mix is shorter, never padded with songs that don't fit.
     *
     * Every mix comes by here each day, but it only looks for more once the finds its listener hasn't heard run low ([MixStock]).
     * It used to read its genres' lists again from the top every week, some 600 questions to Last.fm, for the songs it already had.
     */
    private suspend fun queueFittingDiscovery(recipe: StashMixRecipeEntity, taste: MixTaste? = null, after: Deferred<Unit>? = null, making: Long? = null) {
        val picks = MixPicks.of(recipe)
        // How many finds it can hold: any place, when none of the listener's own songs fit.
        val stock = MixStock(MixSlots.of(recipe).let { if (recipe.keepsItsLength) it.findsBeside(0) else it.discovery })
        val unheard = unheardFinds(recipe, taste)
        val searches = MixSearches(applicationContext)
        if (stock.enough(unheard) || searches.rests(recipe.id, picks.key, byHand = after != null)) {
            Log.i(TAG, "'${recipe.name}': $unheard finds not heard yet for ${stock.places} places, nothing more to look for today")
            return
        }
        // What the mix has or had is no find: the search goes on past it, so another one brings other songs.
        val known = trackDao.getLibraryCanonicalKeys().toHashSet()
        known += trackSkipEventDao.getEarlySkipBannedCanonicalKeys(
            minSkips = DISCOVERY_SKIP_BAN_MIN_COUNT,
            sinceMs = System.currentTimeMillis() - DISCOVERY_SKIP_BAN_WINDOW_MS,
            maxPositionMs = DISCOVERY_SKIP_BAN_MAX_POSITION_MS,
        )
        val before = discoveryQueueDao.foundForRecipeSince(recipe.id, System.currentTimeMillis() - MixGenerator.FOUND_TTL_MS)
        // In every version: with the original in the library, its radio edit is no find ([OneSong]).
        known += known.flatMap { OneSong.keysOfStored(it) }
        before.forEach { known += OneSong.keys(it.artist, it.title) }
        val queued = OneSong.Once()
        // Best first, and no artist crowding the queue: a few songs each across the days the pool lasts.
        suspend fun queue(built: MixPool.Built, pass: String): Int {
            val pool = MixFit.spread(built.songs, { ArtistKey.of(it.artist) }, built.songs.size, perArtist = MixPool.PER_ACT)
                .filter { !OneSong.isKnown(known, it.artist, it.title) }
            // The search comes across the first songs again, now and then in another version.
            val new = pool.filter { queued.add(it.artist, it.title) }.map { MixGenerator.DiscoveryCandidate(it.artist, it.title, "mix:v2") }
            Log.i(TAG, "'${recipe.name}' $pass: ${built.fitting} songs fit of ${built.looked} read, ${built.withMood} with the mood; queueing ${new.size}")
            mixGenerator.queueDiscoveryCandidates(recipe, new, taste)
            return pool.size
        }
        // The first songs in seconds, and found at once (nobody watches a mix build for minutes); then the search, whose songs come
        // a few at a time until the mix has a find for every place, and all together after that, by the drain at the end of the refresh.
        // Only for a mix made or refreshed by hand ([after]): a background refresh of every mix has nobody waiting.
        suspend fun bring(few: MixPool.Built, pass: String) {
            queue(few, pass)
            after?.await()
            runCatching {
                StashDiscoveryWorker.enqueueOneTime(applicationContext, downloadNetworkPreference.current(), expedited = true, making = making)
            }
        }
        if (after != null) mixPool.firstFew(picks, note = { Log.i(TAG, "'${recipe.name}' $it") }, known = known) { bring(it, "first songs") }
        val missing = if (after != null) (stock.places - unheard).coerceAtLeast(0) else 0
        val built = mixPool.build(picks, want = stock.want, soon = missing, known = known, had = before.mapTo(HashSet()) { ArtistKey.of(it.artist) }) { bring(it, "more songs") }
        val found = queue(built, "search")
        if (built.answered) searches.searched(recipe.id, picks.key, poor = found < stock.want / 2)
    }

    /** The songs found for [recipe] that its listener hasn't heard: in it, waiting for their turn, or still to be looked up. */
    private suspend fun unheardFinds(recipe: StashMixRecipeEntity, taste: MixTaste?): Int {
        val found = playlistDao.getStreamableOrDoneTrackIdsForRecipe(recipe.id).distinct()
        val unheard = if (found.isEmpty()) found else found - listeningEventDao.getPlayedTrackIdsAmong(found).toSet()
        // The ones the mix leaves out don't count: an artist left out since, or a song your record keeps out.
        val leftOut = com.stash.core.data.mix.LeftOut.of(recipe)
        val left = if (unheard.isEmpty() || (leftOut.isEmpty && taste?.avoid.isNullOrEmpty())) unheard.size else {
            trackDao.getByIds(unheard).count { it.artist !in leftOut && taste?.avoids(it.title, it.artist) != true }
        }
        return left + discoveryQueueDao.countPendingForRecipe(recipe.id)
    }

    /**
     * Tag-seeded discovery for TAG_GRAPH recipes (custom mixes + Deep Cuts).
     * Pool comes from the recipe's resolved tags via [TagPoolBuilder] — NOT from
     * tracks similar to the user's library — which is what fixes Deep Cuts. Applies
     * the same library/skip pre-filter as the persona path, plus a relaxation
     * ladder (drop era -> drop moods) when the filtered pool is below the floor.
     */
    private suspend fun queueTagSeededDiscovery(recipe: StashMixRecipeEntity, taste: MixTaste? = null) {
        val userTopTags = mixGenerator.computeUserTopTags(limit = 10)
        val userTopArtists = trackDao.getTopArtistsByTrackCount(TOP_ARTISTS_LIMIT)
            .map { it.trim().lowercase() }.toHashSet()

        val libraryKeys = trackDao.getLibraryCanonicalKeys().toHashSet()
        val skipBannedKeys = trackSkipEventDao.getEarlySkipBannedCanonicalKeys(
            minSkips = DISCOVERY_SKIP_BAN_MIN_COUNT,
            sinceMs = System.currentTimeMillis() - DISCOVERY_SKIP_BAN_WINDOW_MS,
            maxPositionMs = DISCOVERY_SKIP_BAN_MAX_POSITION_MS,
        ).toHashSet()

        fun filterNew(c: List<MixGenerator.DiscoveryCandidate>) = c.filter {
            val key = canonicalKey(it.artist, it.title)
            key !in libraryKeys && key !in skipBannedKeys
        }

        val baseTags = RecipeTagResolver.resolve(recipe, userTopTags)
        val pool = filterNew(tagPoolBuilder.build(baseTags, recipe.tagSampleDepth, userTopArtists))
            .toMutableList()
        val seen = pool.mapTo(HashSet()) { canonicalKey(it.artist, it.title) }

        if (pool.size < MIN_DISCOVERY_POOL_AFTER_FILTER) {
            val rungs = buildList {
                if (recipe.eraStartYear != null) add(recipe.copy(eraStartYear = null, eraEndYear = null))
                if (recipe.moodKeysCsv.isNotEmpty()) {
                    add(recipe.copy(eraStartYear = null, eraEndYear = null, moodKeysCsv = ""))
                }
            }
            for (rung in rungs) {
                if (pool.size >= MIN_DISCOVERY_POOL_AFTER_FILTER) break
                val rungTags = RecipeTagResolver.resolve(rung, userTopTags)
                val more = filterNew(tagPoolBuilder.build(rungTags, rung.tagSampleDepth, userTopArtists))
                    .filter { seen.add(canonicalKey(it.artist, it.title)) }
                pool.addAll(more)
                Log.i(TAG, "'${recipe.name}': relaxed tag pool to ${pool.size} (dropped era/mood rung)")
            }
        }

        if (pool.isEmpty()) {
            Log.w(TAG, "'${recipe.name}': tag-seeded pool empty after filtering; skipping queue")
            return
        }
        Log.i(TAG, "'${recipe.name}': queueing ${pool.size} tag-seeded candidates")
        mixGenerator.queueDiscoveryCandidates(recipe, pool, taste)
    }

    /**
     * Canonical key used by the discovery pre-filter — must match the
     * format the DAOs store and return: TrackMatcher's normalization
     * applied to artist and title, joined with "|".
     *
     * The sync writer uses this same TrackMatcher instance to populate
     * tracks.canonical_artist / canonical_title, so the keys produced
     * here match the keys returned by getLibraryCanonicalKeys() and
     * getEarlySkipBannedCanonicalKeys().
     */
    private fun canonicalKey(artist: String, title: String): String =
        "${trackMatcher.canonicalArtist(artist)}|${trackMatcher.canonicalTitle(title)}"

    /**
     * v0.9.16: Snapshot the user's period-sliced top tracks/artists once
     * per refresh run so each recipe can pull whichever slice it needs
     * (Daily Discover → 1month, Throwback → overall − 3month, etc.)
     * without redundant network calls. Sequential with a small inter-call
     * delay to stay polite under Last.fm's rate ceiling. Wrapped by
     * [withTimeout] at the call site — failures here surface as the
     * cancelled-coroutine path which the caller turns into [LastFmPersonas.EMPTY]. Each call's own failure reads as an
     * empty slice, as before; [PersonaFetch.allCameBack] says whether every call came back.
     */
    private suspend fun fetchPersonas(username: String): PersonaFetch {
        val periods = listOf(
            LastFmPeriod.SEVEN_DAY,
            LastFmPeriod.ONE_MONTH,
            LastFmPeriod.THREE_MONTH,
            LastFmPeriod.SIX_MONTH,
            LastFmPeriod.OVERALL,
        )
        val tracks = mutableMapOf<LastFmPeriod, List<LastFmTopTrack>>()
        val artists = mutableMapOf<LastFmPeriod, List<LastFmTopArtist>>()
        var allCameBack = true
        for (period in periods) {
            val topTracks = lastFmApiClient.getUserTopTracks(username, period, limit = 100)
            val topArtists = lastFmApiClient.getUserTopArtists(username, period, limit = 50)
            if (topTracks.isFailure || topArtists.isFailure) allCameBack = false
            tracks[period] = topTracks.getOrNull().orEmpty()
            artists[period] = topArtists.getOrNull().orEmpty()
            delay(SIMILAR_REQUEST_INTERVAL_MS)
        }
        return PersonaFetch(LastFmPersonas(tracks, artists), allCameBack)
    }

    /** [fetchPersonas]' result, and whether every Last.fm call in it came back (offline, none does). */
    private class PersonaFetch(val personas: LastFmPersonas, val allCameBack: Boolean)
}

/** Whether the default network has internet and Android has validated it; true when it can't tell (no manager). */
private fun hasValidatedNetwork(context: Context): Boolean {
    val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? android.net.ConnectivityManager ?: return true
    val caps = cm.getNetworkCapabilities(cm.activeNetwork) ?: return false
    return caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
        caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_VALIDATED)
}
