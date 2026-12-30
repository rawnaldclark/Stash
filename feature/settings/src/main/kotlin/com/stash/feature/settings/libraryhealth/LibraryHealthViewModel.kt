package com.stash.feature.settings.libraryhealth

import android.content.Context
import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.stash.core.data.audio.AudioDurationExtractor
import com.stash.core.data.db.dao.LibraryHealthBucket
import com.stash.core.data.db.dao.TrackDao
import com.stash.core.data.sync.workers.QualityInfoBackfillWorker
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Backs the Library Health screen.
 *
 * Two responsibilities:
 *  1. Surface the current downloaded-library breakdown (format × kbps band)
 *     so the user can see what they have at a glance and measure format-141
 *     yield empirically when running the MAX-tier experiment.
 *  2. Run a one-time on-device backfill that ffprobes (via
 *     `MediaMetadataRetriever`) every track still sitting at the historical
 *     `file_format = "opus"` / `quality_kbps = 0` defaults, writing the
 *     real values back. After the backfill the breakdown reflects truth.
 */
@HiltViewModel
class LibraryHealthViewModel @Inject constructor(
    @ApplicationContext private val appContext: Context,
    private val trackDao: TrackDao,
    private val downloadQueueDao: com.stash.core.data.db.dao.DownloadQueueDao,
    private val metadataExtractor: AudioDurationExtractor,
    private val fileExistenceSessionFactory: com.stash.core.data.library.FileExistenceSessionFactory,
    private val reconciliationUseCase: com.stash.core.data.library.LibraryReconciliationUseCase,
    private val adoptExistingFilesUseCase: com.stash.data.download.files.AdoptExistingFilesUseCase,
    private val musicRepository: com.stash.core.data.repository.MusicRepository,
    /** Reads file sizes for pass 2 of [runBackfill], SAF `content://` paths included. */
    private val localFileOps: com.stash.core.data.files.LocalFileOps,
) : ViewModel() {

    private val _state = MutableStateFlow(LibraryHealthState())
    val state: StateFlow<LibraryHealthState> = _state.asStateFlow()

    init {
        refresh()
    }

    fun refresh() {
        viewModelScope.launch {
            val buckets = withContext(io) {
                runCatching { trackDao.getLibraryHealthBuckets() }
                    .onFailure { Log.w(TAG, "getLibraryHealthBuckets failed", it) }
                    .getOrDefault(emptyList())
            }
            val restorable = withContext(io) {
                runCatching { trackDao.countRestorableDownloads() }
                    .onFailure { Log.w(TAG, "countRestorableDownloads failed", it) }
                    .getOrDefault(0)
            }
            _state.update { it.copy(buckets = buckets, restorableDownloads = restorable) }
        }
    }

    /**
     * Queues every download this device lost so they come back.
     *
     * Rows are marked `user_requested`, which is what lets the download
     * worker pick up a track that is not inside a sync-enabled playlist. The
     * automatic requeue deliberately will not touch those (#368), and on a
     * restored 861-track library that left 825 of them unreachable — known,
     * listed, and with no way to ask for them.
     *
     * Requires the source services to be connected: a restored backup cannot
     * carry logins, because the token keyset is sealed by an Android Keystore
     * key that uninstalling destroys. Reconnect first, then run this.
     */
    fun restoreMissingDownloads() {
        viewModelScope.launch {
            val queued = withContext(io) {
                runCatching {
                    val ids = trackDao.restorableDownloadIds()
                    if (ids.isEmpty()) return@runCatching 0
                    downloadQueueDao.insertAll(
                        ids.map { id ->
                            com.stash.core.data.db.entity.DownloadQueueEntity(
                                trackId = id,
                                userRequested = true,
                            )
                        },
                    )
                    // The ones no playlist holds join Your Downloads (#761): asked back by the
                    // user, they must not land as songs in no playlist, which Refresh deletes.
                    // A failed link still leaves them queued (their mark spares them meanwhile).
                    try {
                        musicRepository.keepUnlistedInYourDownloads(ids)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Log.w(TAG, "Your Downloads link for the re-downloads failed", e)
                    }
                    ids.size
                }.onFailure { Log.w(TAG, "restoreMissingDownloads failed", it) }.getOrDefault(0)
            }
            // Start them now, as a tap (#474): a bare TrackDownloadWorker, with no
            // sync to run, failed at once and left them waiting for a later run.
            if (queued > 0) {
                try {
                    musicRepository.resumeWaitingDownloads(tap = true)
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w(TAG, "starting the re-downloads failed", e)
                }
            }
            _state.update { it.copy(restoreQueued = queued) }
            refresh()
        }
    }

    fun dismissRestoreResult() = _state.update { it.copy(restoreQueued = null) }

    /**
     * Walks every downloaded track that's still at default format/kbps,
     * reads the file's actual codec/bitrate, and writes them to the DB.
     * Idempotent — safe to re-run; rows already populated are skipped by
     * the SQL filter, not by per-row checks.
     */
    fun runBackfill() {
        if (_state.value.backfill is BackfillStatus.Running) return
        viewModelScope.launch {
            withContext(io) {
                // Two passes back-to-back. Pass 1 (format/bitrate) reads from
                // MMR; pass 2 (file size) reads from disk via File.length().
                // Both deduplicated at the DAO level — re-running is idempotent.
                val formatRows = runCatching { trackDao.getRowsNeedingFormatBackfill() }
                    .onFailure { Log.w(TAG, "getRowsNeedingFormatBackfill failed", it) }
                    .getOrDefault(emptyList())
                val sizeRows = runCatching { trackDao.getRowsNeedingSizeBackfill() }
                    .onFailure { Log.w(TAG, "getRowsNeedingSizeBackfill failed", it) }
                    .getOrDefault(emptyList())

                val total = formatRows.size + sizeRows.size
                if (total == 0) {
                    _state.update { it.copy(backfill = BackfillStatus.Done(processed = 0, total = 0)) }
                    return@withContext
                }

                _state.update { it.copy(backfill = BackfillStatus.Running(processed = 0, total = total)) }

                var processed = 0
                var written = 0

                // ── Pass 1: format + bitrate via MMR ────────────────────
                for (row in formatRows) {
                    // Leaving the screen cancels the run. The blocking MMR read
                    // below never checks, and the runCatching that used to wrap
                    // the writes swallowed the CancellationException, so a closed
                    // screen kept opening every file of a large library.
                    ensureActive()
                    val meta = metadataExtractor.extract(row.filePath)
                    // Mirror the v0.9.1 download-path fix: write the format
                    // whenever it's known, even when MMR couldn't compute a
                    // bitrate. FLAC is variable-bitrate and MMR routinely
                    // returns 0 for it, so the prior gate `bitrateKbps > 0`
                    // skipped every misclassified-FLAC row — the exact
                    // scenario this backfill exists to fix. Library Health's
                    // bucket UI already renders qualityKbps=0 as `—`.
                    if (meta != null && meta.format != "unknown") {
                        try {
                            trackDao.setFormatAndQuality(
                                trackId = row.id,
                                fileFormat = meta.format,
                                qualityKbps = meta.bitrateKbps,
                            )
                            written++
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            Log.w(TAG, "setFormatAndQuality failed for trackId=${row.id}", e)
                        }
                    }
                    processed++
                    if (processed % 25 == 0) {
                        _state.update {
                            it.copy(backfill = BackfillStatus.Running(processed = processed, total = total))
                        }
                    }
                }

                // ── Pass 2: file_size_bytes via File.length() ───────────
                // Many older download paths didn't populate this column.
                // Without a real size SUM(file_size_bytes) understates the
                // Home "Storage" stat — typically by ~70-80% when most of
                // the library is legacy rows. Reading directly from disk
                // is cheap (~ microseconds per file) and exact. Through
                // LocalFileOps: File.length() is 0 for a SAF `content://` path,
                // so a SAF library never got sizes and was re-scanned every run.
                for (row in sizeRows) {
                    ensureActive()
                    val sizeBytes = localFileOps.sizeBytes(row.filePath)
                    if (sizeBytes > 0) {
                        try {
                            trackDao.setFileSize(trackId = row.id, sizeBytes = sizeBytes)
                            written++
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            Log.w(TAG, "setFileSize failed for trackId=${row.id}", e)
                        }
                    }
                    processed++
                    if (processed % 25 == 0) {
                        _state.update {
                            it.copy(backfill = BackfillStatus.Running(processed = processed, total = total))
                        }
                    }
                }

                Log.i(TAG, "backfill complete: processed=$processed written=$written (format=${formatRows.size}, size=${sizeRows.size})")
                _state.update { it.copy(backfill = BackfillStatus.Done(processed = written, total = total)) }
            }
            refresh()
        }
    }

    /**
     * Reconciles the download queue against the library — sweeps orphaned
     * queue rows and leftover downloads nobody asked for, resets exhausted/stale
     * retries — then refreshes disk-truth size stats. The same pass
     * [com.stash.core.data.sync.workers.TrackDownloadWorker] runs at the start of
     * every sync, exposed here as a standalone action so the user can rebuild
     * queue/stat state without a full sync.
     *
     * It never queues a download (#532): with no sync run, its rows were taken
     * only by the background drain, which downloaded them unasked, Stream-only
     * included. In Download mode the next sync queues what is missing, with its
     * own id. Songs whose files went missing are offered under Missing downloads
     * ("Download N again").
     *
     * ViewModel-scoped like [runBackfill] rather than WorkManager-backed:
     * this is DB housekeeping (no network, no per-file MMR reads), so it's
     * expected to finish in well under a minute even on a large library. If
     * that assumption turns out wrong in practice, promote this to a Worker
     * the way runQualityInfoBackfill already is.
     */
    fun runVerification() {
        if (_state.value.verification is LibraryVerificationStatus.Running) return
        viewModelScope.launch {
            _state.update {
                it.copy(
                    verification = LibraryVerificationStatus.Running(
                        step = 0,
                        // +1 for the adoption pass, which runs after the
                        // TOTAL_STEPS reconciliation steps complete.
                        total = com.stash.core.data.library.LibraryReconciliationUseCase.TOTAL_STEPS + 1,
                    ),
                )
            }
            try {
                val reconciliation = withContext(io) {
                    reconciliationUseCase.reconcile(
                        onProgress = { step, _ ->
                            _state.update {
                                it.copy(
                                    verification = LibraryVerificationStatus.Running(
                                        step = step,
                                        total = com.stash.core.data.library.LibraryReconciliationUseCase.TOTAL_STEPS + 1,
                                    ),
                                )
                            }
                        },
                        checkFileExists = fileExistenceSessionFactory.open()::exists,
                    )
                }
                Log.i(TAG, "reconciliation: swept=${reconciliation.orphansSwept} " +
                    "staleResumed=${reconciliation.staleResumed} filesMissing=${reconciliation.filesMissing} " +
                    "requeued=${reconciliation.unqueuedRequeued}")

                // Adoption pass: files already on disk that the DB doesn't
                // know about yet (fresh install pointed at a pre-populated
                // folder). Local-only, no auth required — see
                // AdoptExistingFilesUseCase's KDoc for why this is separate
                // from the network-capable reconcile() pass above.
                _state.update {
                    it.copy(
                        verification = LibraryVerificationStatus.Running(
                            step = com.stash.core.data.library.LibraryReconciliationUseCase.TOTAL_STEPS,
                            total = com.stash.core.data.library.LibraryReconciliationUseCase.TOTAL_STEPS + 1,
                        ),
                    )
                }
                val adoption = withContext(io) { adoptExistingFilesUseCase.adopt() }
                Log.i(TAG, "adoption: scanned=${adoption.scanned} adopted=${adoption.adopted}")
                // A recognised file came with no sample rate or bit depth: read them from the file.
                if (adoption.adopted > 0) {
                    runCatching { runQualityInfoBackfill() }.onFailure { Log.w(TAG, "quality sweep not asked for", it) }
                }

                _state.update {
                    it.copy(
                        verification = LibraryVerificationStatus.Done(
                            reconciliation = reconciliation,
                            adoption = adoption,
                        ),
                    )
                }
                // Adoption/reconciliation both touch is_downloaded and
                // file_size_bytes — the Library Health buckets and any
                // cached storage totals are now stale.
                refresh()
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "runVerification failed", e)
                _state.update { it.copy(verification = LibraryVerificationStatus.Failed(e.message ?: "Unknown error")) }
            }
        }
    }

    /**
     * Enqueues [QualityInfoBackfillWorker] without WorkManager constraints
     * — the user explicitly opted in by tapping the row, so we don't gate
     * on battery state. The worker self-re-enqueues if the library has
     * more than 500 lossless rows missing quality info.
     */
    fun runQualityInfoBackfill() {
        QualityInfoBackfillWorker.enqueue(appContext)
    }

    companion object {
        private const val TAG = "LibraryHealthVM"

        /**
         * Where the database and file work runs. A test points it at its Main test dispatcher, so
         * the work finishes inside the test instead of resuming onto Main after the test has reset
         * it (which surfaced as an uncaught exception in whichever test class ran next).
         */
        internal var io: CoroutineDispatcher = Dispatchers.IO
    }
}

/**
 * UI state for the Library Health screen. [buckets] is the histogram
 * served by the DAO (already grouped by format + kbps band, sorted by
 * count desc). [backfill] tracks the one-time fixup pass for legacy rows.
 */
data class LibraryHealthState(
    val buckets: List<LibraryHealthBucket> = emptyList(),
    val backfill: BackfillStatus = BackfillStatus.Idle,
    val verification: LibraryVerificationStatus = LibraryVerificationStatus.Idle,
    /**
     * Tracks this library had downloaded whose files are gone — what a backup
     * restored onto a fresh install looks like once the sweep has run. Zero on
     * a healthy device.
     */
    val restorableDownloads: Int = 0,
    val restoreQueued: Int? = null,
)

/**
 * Lifecycle of the metadata-backfill action. [Running.processed] /
 * [Running.total] drive the progress indicator; [Done.processed] is the
 * count of rows that actually got new values written (some files are
 * missing on disk and are skipped without erroring).
 */
sealed interface BackfillStatus {
    data object Idle : BackfillStatus
    data class Running(val processed: Int, val total: Int) : BackfillStatus
    data class Done(val processed: Int, val total: Int) : BackfillStatus
}

/**
 * Lifecycle of the standalone library-reconciliation action. Mirrors
 * [BackfillStatus]'s shape; [Running] uses step/total (housekeeping
 * steps) rather than processed/total (rows) since reconciliation has no
 * natural per-row unit to report.
 */
sealed interface LibraryVerificationStatus {
    data object Idle : LibraryVerificationStatus
    data class Running(val step: Int, val total: Int) : LibraryVerificationStatus
    data class Done(
        val reconciliation: com.stash.core.data.library.ReconciliationResult,
        val adoption: com.stash.data.download.files.AdoptionResult,
    ) : LibraryVerificationStatus
    data class Failed(val message: String) : LibraryVerificationStatus
}
