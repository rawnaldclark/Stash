package com.stash.feature.settings.libraryhealth

import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.stash.core.data.library.duplicates.DuplicateCleanupState
import com.stash.core.data.library.duplicates.DuplicateKind
import com.stash.core.data.library.duplicates.DuplicatePair
import com.stash.core.data.library.duplicates.MergeRefusal
import com.stash.core.data.library.duplicates.PossibleDuplicates
import com.stash.core.data.mapper.toDomain
import com.stash.core.data.repository.MusicRepository
import com.stash.core.model.Track
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Library Health → Possible duplicates: the pairs [PossibleDuplicates] offers, the row the user
 * picks to keep in each, Merge (with the one "Remove the extra copy?" when both rows hold a file)
 * and "Not a duplicate". Also feeds Library Health's own "Possible duplicates" card (count and the
 * one-time cleanup's summary).
 *
 * All database and file work runs on [io], off the main thread; the list is read again after each
 * change, so a pair that a merge made stale never lingers.
 */
@HiltViewModel
class PossibleDuplicatesViewModel @Inject constructor(
    private val duplicates: PossibleDuplicates,
    private val cleanupState: DuplicateCleanupState,
    private val musicRepository: MusicRepository,
) : ViewModel() {

    private val _state = MutableStateFlow(PossibleDuplicatesState())
    val state: StateFlow<PossibleDuplicatesState> = _state.asStateFlow()

    init {
        reload()
        viewModelScope.launch {
            cleanupState.lastRun.collect { run -> _state.update { it.copy(lastRun = run) } }
        }
    }

    /** Reads the pairs again; the user's keeper choices survive for pairs still offered. */
    fun reload() {
        viewModelScope.launch {
            val pairs = withContext(io) {
                try {
                    duplicates.find()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w(TAG, "couldn't read possible duplicates", e)
                    null
                }
            }
            _state.update { s ->
                if (pairs == null) {
                    s.copy(loading = false)
                } else {
                    val chosen = s.pairs.associate { it.key to it.keepId }
                    val listed = pairs.map { p ->
                        val ui = PairUi(p)
                        chosen[ui.key]?.takeIf { id -> ui.mayKeep(id) }?.let { ui.copy(keepId = it) } ?: ui
                    }
                    val keys = listed.mapTo(HashSet()) { it.key }
                    s.copy(
                        loading = false,
                        pairs = listed,
                        // A fresh read settles what may have changed; a lasting failure stays on its card.
                        failures = s.failures.filter { (key, why) -> key in keys && !why.retry },
                    )
                }
            }
        }
    }

    /**
     * Reads the pairs again unless the first read is still under way: Library Health calls it each
     * time it comes back into view, so its count follows merges made on the Possible duplicates screen.
     */
    fun refresh() {
        if (!_state.value.loading) reload()
    }

    /**
     * The user picks [trackId] as the row to keep in pair [key]; ignored for a row that must go. A
     * failure of the pair's last merge was about the other choice, so it is cleared.
     */
    fun chooseKeeper(key: String, trackId: Long) {
        _state.update { s ->
            val pair = s.pairs.firstOrNull { it.key == key }
            if (pair == null || !pair.mayKeep(trackId) || pair.keepId == trackId) return@update s
            s.copy(
                pairs = s.pairs.map { if (it.key == key) it.copy(keepId = trackId) else it },
                failures = s.failures - key,
            )
        }
    }

    /** Merge pressed: asks the one confirmation first when a file would be removed, else merges. */
    fun merge(key: String) {
        if (_state.value.bulk != null) return
        val pair = _state.value.pairs.firstOrNull { it.key == key } ?: return
        if (pair.removesAFile) {
            _state.update { it.copy(confirming = pair) }
        } else {
            doMerge(pair, confirmed = false)
        }
    }

    /** "Remove the extra copy?" answered yes. */
    fun confirmMerge() {
        val pair = _state.value.confirming ?: return
        _state.update { it.copy(confirming = null) }
        doMerge(pair, confirmed = true)
    }

    fun cancelConfirm() = _state.update { it.copy(confirming = null) }

    /** "Not a duplicate": the pair is never offered again. */
    fun notADuplicate(key: String) {
        val pair = _state.value.pairs.firstOrNull { it.key == key } ?: return
        _state.update { s -> s.copy(pairs = s.pairs.filterNot { it.key == key }, message = DuplicatesMessage.DISMISSED) }
        viewModelScope.launch {
            withContext(io) {
                try {
                    duplicates.dismiss(pair.first.id, pair.second.id)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w(TAG, "couldn't remember the dismissal", e)
                }
            }
            reload()
        }
    }

    fun messageShown() = _state.update { it.copy(message = null) }

    fun bulkResultShown() = _state.update { it.copy(bulkResult = null) }

    /** "Merge all" pressed: asks first, naming how many pairs go. Does nothing when no pair is eligible. */
    fun mergeAll() {
        val s = _state.value
        if (s.bulk != null || s.mergeAllPairs.isEmpty()) return
        _state.update { it.copy(confirmingAll = true) }
    }

    fun cancelMergeAll() = _state.update { it.copy(confirmingAll = false) }

    /**
     * "Merge all" confirmed: merges each eligible pair ([PossibleDuplicatesState.mergeAllPairs]) the way
     * the single Merge does, one at a time on [io], keeping the row ticked in each. A pair that can't
     * be merged is skipped and the rest go on; its reason goes on its card ([PossibleDuplicatesState.failures])
     * and into the closing message, and a lasting one ([NotMerged.retry] false) keeps it out of the
     * next Merge all. Each merge is whole on its own, so stopping ([stopMergeAll]) between two pairs
     * leaves nothing half-done.
     */
    fun confirmMergeAll() {
        val s = _state.value
        if (s.bulk != null) return
        val todo = s.mergeAllPairs.filter { it.key !in s.working }
        _state.update { it.copy(confirmingAll = false) }
        if (todo.isEmpty()) return
        _state.update { it.copy(bulk = BulkProgress(done = 0, total = todo.size)) }
        bulkJob = viewModelScope.launch {
            var merged = 0
            val notMerged = ArrayList<NotMerged>()
            var stopped = false
            val gone = HashSet<Long>()
            try {
                for ((index, pair) in todo.withIndex()) {
                    _state.update { it.copy(bulk = BulkProgress(done = index, total = todo.size)) }
                    // A row an earlier merge already removed: the list is read again at the end and offers it anew.
                    if (pair.keepId in gone || pair.goId in gone) continue
                    when (val result = attempt(pair, confirmed = pair.removesAFile)) {
                        is PossibleDuplicates.MergeResult.Merged -> {
                            merged++
                            gone += result.removedId
                            if (result.removedFile) musicRepository.announceTrackGone(result.removedId)
                            _state.update { st -> st.copy(pairs = st.pairs.filterNot { it.key == pair.key }, failures = st.failures - pair.key) }
                        }
                        else -> {
                            val why = NotMerged.of(result)
                            notMerged += why
                            _state.update { st -> st.copy(failures = st.failures + (pair.key to why)) }
                        }
                    }
                }
            } catch (e: CancellationException) {
                stopped = true
                throw e
            } finally {
                val reasons = notMerged.groupingBy { it }.eachCount().entries.sortedByDescending { it.value }.map { it.key }
                _state.update { it.copy(bulk = null, bulkResult = BulkResult(merged, notMerged.size, stopped, reasons)) }
                bulkJob = null
                reload()
            }
        }
    }

    /** One merge on [io]; null when it failed with an error (logged). */
    private suspend fun attempt(pair: PairUi, confirmed: Boolean): PossibleDuplicates.MergeResult? = withContext(io) {
        try {
            duplicates.merge(keeperId = pair.keepId, otherId = pair.goId, confirmed = confirmed)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "merge failed", e)
            null
        }
    }

    /** "Stop" pressed while merging all: the pair in progress finishes or never starts, the rest stay. */
    fun stopMergeAll() {
        bulkJob?.cancel()
    }

    private var bulkJob: Job? = null

    /** [confirmed]: the user said yes to "Remove the extra copy?" for this pair. */
    private fun doMerge(pair: PairUi, confirmed: Boolean) {
        if (pair.key in _state.value.working) return
        _state.update { it.copy(working = it.working + pair.key) }
        viewModelScope.launch {
            val result = attempt(pair, confirmed)
            if (result == PossibleDuplicates.MergeResult.NeedsConfirmation) {
                // A download finished since the list was read: both are on the phone now. Ask.
                _state.update { it.copy(working = it.working - pair.key, confirming = pair) }
                reload()
                return@launch
            }
            if (result is PossibleDuplicates.MergeResult.Merged) {
                // The extra copy's file is gone: the player drops it like any deleted song.
                if (result.removedFile) musicRepository.announceTrackGone(result.removedId)
                val message = if (result.removedFile) DuplicatesMessage.MERGED_FILE_REMOVED else DuplicatesMessage.MERGED
                _state.update { it.copy(working = it.working - pair.key, failures = it.failures - pair.key, message = message) }
            } else {
                val why = NotMerged.of(result)
                val message = if (why == NotMerged.KEPT_FILE_MISSING) DuplicatesMessage.KEPT_FILE_MISSING else DuplicatesMessage.NOT_MERGED
                _state.update { it.copy(working = it.working - pair.key, failures = it.failures + (pair.key to why), message = message) }
            }
            reload()
        }
    }

    companion object {
        private const val TAG = "PossibleDuplicatesVM"

        /** Where the database and file work runs; a test points it at its Main test dispatcher. */
        internal var io: CoroutineDispatcher = Dispatchers.IO
    }
}

/** What Possible duplicates shows. */
data class PossibleDuplicatesState(
    val loading: Boolean = true,
    val pairs: List<PairUi> = emptyList(),
    /** The one-time cleanup's last run, for the summary line; null before it ran. */
    val lastRun: DuplicateCleanupState.LastRun? = null,
    /** A pair waiting for "Remove the extra copy?". */
    val confirming: PairUi? = null,
    /** Pairs being merged now. */
    val working: Set<String> = emptySet(),
    val message: DuplicatesMessage? = null,
    /** "Merge all" is waiting for its confirmation. */
    val confirmingAll: Boolean = false,
    /** Set while "Merge all" runs. */
    val bulk: BulkProgress? = null,
    /** How the last "Merge all" ended, until the screen has said so. */
    val bulkResult: BulkResult? = null,
    /** Pairs whose last merge on this visit failed, by [PairUi.key], and why. */
    val failures: Map<String, NotMerged> = emptyMap(),
) {
    /**
     * The pairs "Merge all" covers. Left out: [DuplicateKind.VERSION_WORDS], a guess only the user can
     * settle ("Song" vs "Song (Live)"); a pair the list says can't be merged now ([PairUi.blocked]; a
     * passing reason such as a running download clears at the next read); and a pair that failed on
     * this visit for a reason that won't clear by itself. So the count on the button is what Merge
     * all can do, never pairs that would fail again.
     */
    val mergeAllPairs: List<PairUi>
        get() = pairs.filter { it.kind != DuplicateKind.VERSION_WORDS && it.blocked == null && failures[it.key]?.retry != false }

    /** Why [pair] is listed but not merging, for its card: its last failure on this visit, else what the list says; null when nothing is in the way. */
    fun whyNotMerged(pair: PairUi): NotMerged? = failures[pair.key] ?: pair.blocked
}

/** "Merge all" under way: [done] of [total] pairs handled. */
data class BulkProgress(val done: Int, val total: Int)

/**
 * How a "Merge all" ended; [stopped] when the user pressed Stop. [reasons]: why the [failed] pairs
 * didn't merge, each once, the most common first.
 */
data class BulkResult(val merged: Int, val failed: Int, val stopped: Boolean, val reasons: List<NotMerged> = emptyList())

/**
 * Why a listed pair isn't merging, as the screen words it: the merge rule's [MergeRefusal], grouped
 * into what the listener can act on, or a merge that failed with an error.
 */
enum class NotMerged(
    /** False when trying again would fail the same way until something changes: Merge all leaves the pair out. */
    val retry: Boolean,
) {
    /** Both rows are backed up to Google Drive as separate files ([MergeRefusal.BOTH_BACKED_UP]). */
    BACKED_UP_TWICE(retry = false),

    /** The kept row's file isn't on the phone; keeping the other works ([MergeRefusal.KEPT_FILE_MISSING]). */
    KEPT_FILE_MISSING(retry = false),

    /** A download is running for the row that would go ([MergeRefusal.DOWNLOAD_RUNNING]); clears by itself. */
    DOWNLOADING(retry = true),

    /**
     * The rows changed since the list was read: one is gone, flagged, or now holds a file. The list
     * never offers such a pair, so only a change gets here, and the next read settles it.
     */
    CHANGED(retry = true),

    /** The merge failed with an error. Merge all leaves it out on this visit; its own Merge can still try. */
    ERROR(retry = false),
    ;

    companion object {
        /** Why [result] (anything but a merge) didn't merge; null result = an error. */
        fun of(result: PossibleDuplicates.MergeResult?): NotMerged = when (result) {
            is PossibleDuplicates.MergeResult.Refused -> of(result.reason)
            // A download landed since the list was read: the next read offers the pair with both files.
            PossibleDuplicates.MergeResult.NeedsConfirmation -> CHANGED
            is PossibleDuplicates.MergeResult.Merged, null -> ERROR
        }

        fun of(reason: MergeRefusal): NotMerged = when (reason) {
            MergeRefusal.BOTH_BACKED_UP -> BACKED_UP_TWICE
            MergeRefusal.KEPT_FILE_MISSING -> KEPT_FILE_MISSING
            MergeRefusal.DOWNLOAD_RUNNING -> DOWNLOADING
            MergeRefusal.SAME_ROW, MergeRefusal.MISSING_ROW, MergeRefusal.FLAGGED, MergeRefusal.LOCAL_FILE,
            MergeRefusal.CLOUD_SONG, MergeRefusal.SOUNDCLOUD, MergeRefusal.EXPLICIT_VS_CLEAN, MergeRefusal.ONLY_FILE,
            -> CHANGED
        }
    }
}

/** A one-off line for the screen's snackbar. */
enum class DuplicatesMessage { MERGED, MERGED_FILE_REMOVED, NOT_MERGED, KEPT_FILE_MISSING, DISMISSED }

/**
 * One offered pair as the screen shows it. [first] is the suggested keeper and [second] the other;
 * [keepId] is the row the user keeps (the suggestion until they pick the other).
 */
data class PairUi(
    val pair: DuplicatePair,
    val keepId: Long = pair.keeper.id,
) {
    val key: String = "${pair.keeper.id}-${pair.other.id}"
    val kind: DuplicateKind get() = pair.kind
    val first: Track = pair.keeper.toDomain()
    val second: Track = pair.other.toDomain()

    /** The row that goes if the user merges now. */
    val goId: Long get() = if (keepId == first.id) second.id else first.id

    /** Both rows hold a different file: merging deletes one, after the one confirmation. */
    val removesAFile: Boolean get() = pair.removesAFile

    /** Why keeping [keepId] can't work now, as the list was read ([DuplicatePair.refusal]); null when it can. */
    val blocked: NotMerged? get() = pair.refusal(keepId)?.let(NotMerged::of)

    /** Whether the user may keep [trackId]: when only one row holds a file, that row stays. */
    fun mayKeep(trackId: Long): Boolean = when (trackId) {
        pair.keeper.id -> pair.mayKeep(pair.keeper)
        pair.other.id -> pair.mayKeep(pair.other)
        else -> false
    }

    /** The row that goes, as the confirmation names it. */
    val going: Track get() = if (goId == first.id) first else second

    /** The row that stays. */
    val kept: Track get() = if (keepId == first.id) first else second
}
