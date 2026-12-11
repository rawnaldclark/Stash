package com.stash.feature.settings.libraryhealth

import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.stash.core.data.library.duplicates.DuplicateCleanupState
import com.stash.core.data.library.duplicates.DuplicateKind
import com.stash.core.data.library.duplicates.DuplicatePair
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
                    s.copy(
                        loading = false,
                        pairs = pairs.map { p ->
                            val ui = PairUi(p)
                            chosen[ui.key]?.takeIf { id -> ui.mayKeep(id) }?.let { ui.copy(keepId = it) } ?: ui
                        },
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

    /** The user picks [trackId] as the row to keep in pair [key]; ignored for a row that must go. */
    fun chooseKeeper(key: String, trackId: Long) {
        _state.update { s ->
            s.copy(pairs = s.pairs.map { if (it.key == key && it.mayKeep(trackId)) it.copy(keepId = trackId) else it })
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
     * be merged is counted and skipped; the rest go on. Each merge is whole on its own, so stopping
     * ([stopMergeAll]) between two pairs leaves nothing half-done.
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
            var failed = 0
            var stopped = false
            val gone = HashSet<Long>()
            try {
                for ((index, pair) in todo.withIndex()) {
                    _state.update { it.copy(bulk = BulkProgress(done = index, total = todo.size)) }
                    // A row an earlier merge already removed: the list is read again at the end and offers it anew.
                    if (pair.keepId in gone || pair.goId in gone) continue
                    val result = withContext(io) {
                        try {
                            duplicates.merge(keeperId = pair.keepId, otherId = pair.goId, confirmed = pair.removesAFile)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            Log.w(TAG, "merge all: a pair failed", e)
                            PossibleDuplicates.MergeResult.Refused
                        }
                    }
                    if (result is PossibleDuplicates.MergeResult.Merged) {
                        merged++
                        gone += result.removedId
                        if (result.removedFile) musicRepository.announceTrackGone(result.removedId)
                        _state.update { st -> st.copy(pairs = st.pairs.filterNot { it.key == pair.key }) }
                    } else {
                        failed++
                    }
                }
            } catch (e: CancellationException) {
                stopped = true
                throw e
            } finally {
                _state.update { it.copy(bulk = null, bulkResult = BulkResult(merged, failed, stopped)) }
                bulkJob = null
                reload()
            }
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
            val result = withContext(io) {
                try {
                    duplicates.merge(keeperId = pair.keepId, otherId = pair.goId, confirmed = confirmed)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w(TAG, "merge failed", e)
                    PossibleDuplicates.MergeResult.Refused
                }
            }
            if (result == PossibleDuplicates.MergeResult.NeedsConfirmation) {
                // A download finished since the list was read: both are on the phone now. Ask.
                _state.update { it.copy(working = it.working - pair.key, confirming = pair) }
                reload()
                return@launch
            }
            val message = when (result) {
                is PossibleDuplicates.MergeResult.Merged -> {
                    // The extra copy's file is gone: the player drops it like any deleted song.
                    if (result.removedFile) musicRepository.announceTrackGone(result.removedId)
                    if (result.removedFile) DuplicatesMessage.MERGED_FILE_REMOVED else DuplicatesMessage.MERGED
                }
                PossibleDuplicates.MergeResult.KeptFileMissing -> DuplicatesMessage.KEPT_FILE_MISSING
                PossibleDuplicates.MergeResult.Refused, PossibleDuplicates.MergeResult.NeedsConfirmation -> DuplicatesMessage.NOT_MERGED
            }
            _state.update { it.copy(working = it.working - pair.key, message = message) }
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
) {
    /**
     * The pairs "Merge all" covers: everything but [DuplicateKind.VERSION_WORDS], which is a guess
     * only the user can settle ("Song" vs "Song (Live)"). The other kinds are one song by every rule.
     */
    val mergeAllPairs: List<PairUi> get() = pairs.filter { it.kind != DuplicateKind.VERSION_WORDS }
}

/** "Merge all" under way: [done] of [total] pairs handled. */
data class BulkProgress(val done: Int, val total: Int)

/** How a "Merge all" ended; [stopped] when the user pressed Stop. */
data class BulkResult(val merged: Int, val failed: Int, val stopped: Boolean)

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
