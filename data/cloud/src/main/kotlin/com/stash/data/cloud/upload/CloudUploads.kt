package com.stash.data.cloud.upload

import android.util.Log
import com.stash.core.data.db.dao.CloudDao
import com.stash.core.data.db.entity.CloudUploadOrigin
import com.stash.core.data.db.entity.CloudUploadState
import com.stash.core.model.CloudProvider
import com.stash.data.cloud.CloudConfig
import com.stash.data.cloud.auth.CloudTokenManager
import dagger.Lazy
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import javax.inject.Inject
import javax.inject.Singleton

/**
 * What a "Save to Google Drive" tap did, for the toast.
 *
 * @property to The account the songs went to, named only when there's more than one to go to.
 * @property elsewhere Songs of this save that stayed on another account. They count in [queued] and
 *   [alreadyQueued] too; [CloudUploads.message] leaves them out of "Saving N songs to ...".
 */
data class SaveRequest(
    val queued: Int,
    val alreadyQueued: Int,
    val notDownloaded: Int,
    val to: String? = null,
    val elsewhere: List<SavedElsewhere> = emptyList(),
)

/**
 * Songs of a save that stayed on another account, however the save asked: a song lives in one Drive,
 * and a song part-way through an upload there finishes there.
 *
 * @property account Which account, by its email or else its name.
 * @property waiting Songs with no file linked in that Drive yet (part-way through an upload there, or
 *   sent there before and being checked again): they wait on that account's sign-in and space.
 * @property inDrive Songs with a file there: only checked again.
 */
data class SavedElsewhere(val account: String, val waiting: Int, val inDrive: Int)

/** The Google Drive card's upload status. */
data class UploadStatus(
    val backupOn: Boolean,
    val saved: Int,
    val queued: Int,
    val existing: Int,
    val failed: Int,
    val driveFull: Boolean,
    val running: Boolean,
    val wifiOnly: Boolean,
) {
    /** One line for the card: "Backed up 124 songs · uploading 3", "Waiting for Wi-Fi"... null = nothing to say. */
    val line: String?
        get() {
            if (driveFull) return "Your Google Drive is full. Free up space, then try again."
            val parts = mutableListOf<String>()
            if (saved > 0) parts += if (backupOn) "Backed up ${songs(saved)}" else "Saved ${songs(saved)}"
            if (queued > 0) parts += if (running) "uploading $queued" else if (wifiOnly) "waiting for Wi-Fi" else "waiting for a connection"
            if (failed > 0) parts += "$failed couldn't be saved"
            return parts.joinToString(" · ").replaceFirstChar { it.uppercase() }.ifEmpty { null }
        }

    private fun songs(n: Int) = if (n == 1) "1 song" else "$n songs"
}

/**
 * Saving downloads to Google Drive, as the UI sees it: the song/album/playlist "Save to Google
 * Drive" item, the card's "Back up my downloads" switch and "Back up N existing downloads", and
 * the card's status line. The work itself is [CloudUploadWorker]'s.
 *
 * Backup: turning it on files every download that exists now as EXISTING (counted, not sent);
 * from then on, a download that appears without an upload row is queued and sent
 * ([start] watches for them). Turning it off sends what it queued back to EXISTING; songs the
 * user saved by hand still go.
 *
 * A download linked to a file in a Drive (saved there before, relinked by a scan after a
 * reconnect, or picked there as the same bytes) is in that Drive: its row is DONE there and counts
 * under "Backed up N songs", never under "Back up N existing". When the link goes (the copy trashed,
 * the folder or account removed) the row waits again ([CloudDao.removeItems]).
 *
 * Several Drive accounts: one of them takes saves and backup ([saveAccountId]). A song lives in one
 * Drive. Each account has its own queue state: one signed out or full never holds up another's
 * songs ([CloudUploadRun]), and each has its own status line.
 *
 * A restored backup brings back other accounts and another queue: everything here first waits until
 * that is settled ([UploadsAfterRestore]).
 */
@Singleton
class CloudUploads @Inject constructor(
    private val dao: CloudDao,
    private val settings: CloudUploadSettings,
    private val scheduler: CloudUploadRunner,
    private val config: CloudConfig,
    private val restore: UploadsAfterRestore,
    private val files: LocalAudioFiles,
    /** Lazy: only [start] needs it, off the main thread, and it brings every provider's sign-in code along. */
    private val signIns: Lazy<CloudTokenManager>,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var watcher: Job? = null

    val available: Boolean get() = config.isEnabled(CloudProvider.GOOGLE_DRIVE)

    /**
     * The Drive account that takes saves and backup: the one the user chose, else the one backup
     * already runs on, else the first connected. Null while no Drive account is connected.
     */
    suspend fun saveAccountId(): Long? {
        restore.settle()
        return pickSaveAccount(
            settings.saveAccountId.value,
            settings.backupAccountId.value,
            dao.getAccounts().filter { it.provider == CloudProvider.GOOGLE_DRIVE.id }.map { it.id },
        )
    }

    /** [saveAccountId] as it changes, for the Drive cards. */
    val saveAccount: Flow<Long?>
        get() = combine(settings.saveAccountId, settings.backupAccountId, dao.observeAccounts()) { chosen, backup, accounts ->
            pickSaveAccount(chosen, backup, accounts.filter { it.provider == CloudProvider.GOOGLE_DRIVE.id }.map { it.id })
        }.distinctUntilChanged()

    private fun pickSaveAccount(chosen: Long?, backup: Long?, drives: List<Long>): Long? =
        listOfNotNull(chosen, backup).firstOrNull { it in drives } ?: drives.firstOrNull()

    /**
     * Queues [trackIds] for [accountId] (or the [saveAccountId]). Only downloads can go; the rest
     * are counted in [SaveRequest.notDownloaded]. A song still waiting on another account moves here
     * ([CloudDao.queueUploads]). Clears that account's "Drive full" pause: the user is trying again.
     */
    suspend fun save(trackIds: List<Long>, accountId: Long? = null): SaveRequest {
        restore.settle()
        val account = accountId ?: saveAccountId() ?: return SaveRequest(0, 0, trackIds.size)
        val ids = trackIds.distinct()
        val uploadable = ids.chunked(CloudDao.BIND_CHUNK).flatMap { dao.uploadableTrackIds(it) }
        val queued = dao.queueUploads(uploadable, account, CloudUploadOrigin.MANUAL.name, System.currentTimeMillis())
        clearFull(account)
        if (uploadable.isNotEmpty()) scheduler.kick()
        val drives = dao.getAccounts().filter { it.provider == CloudProvider.GOOGLE_DRIVE.id }
        if (drives.size < 2) return SaveRequest(queued, uploadable.size - queued, ids.size - uploadable.size)
        fun nameOf(id: Long) = drives.firstOrNull { it.id == id }?.let { it.email?.takeIf(String::isNotBlank) ?: it.displayName }
        val elsewhere = uploadable.chunked(CloudDao.BIND_CHUNK).flatMap { dao.uploadsElsewhere(it, account) }
        return SaveRequest(
            queued, uploadable.size - queued, ids.size - uploadable.size, nameOf(account),
            elsewhere.groupBy { it.accountId }.mapNotNull { (id, parts) ->
                nameOf(id)?.let { name -> SavedElsewhere(name, parts.sumOf { it.songs - it.inDrive }, parts.sumOf { it.inDrive }) }
            },
        )
    }

    /**
     * The "Save and back up to" choice. If backup is on, it moves along: its waiting songs follow
     * ([CloudDao.moveWaitingBackups]); what is already in the old Drive stays there.
     */
    suspend fun setSaveAccount(accountId: Long) = withContext(NonCancellable) {
        restore.settle()
        val account = dao.getAccount(accountId) ?: return@withContext
        // All of it even if the screen closes meanwhile: backup and saves stay on one account.
        settings.setSaveAccount(account)
        if (settings.backupAccountId.value != null) setBackup(accountId, on = true)
    }

    /** True while "Back up my downloads" runs on [accountId]. */
    fun isBackupAccount(accountId: Long): Boolean = settings.backupAccountId.value == accountId

    /**
     * "Back up my downloads" on or off for [accountId]. On also makes it the account saves go to:
     * there is one of those. Off applies only to the account backup runs on. Runs to the end even if
     * the screen closes meanwhile: a run it stopped must start again.
     */
    suspend fun setBackup(accountId: Long, on: Boolean) = withContext(NonCancellable) {
        restore.settle()
        val now = System.currentTimeMillis()
        val current = settings.backupAccountId.value
        if (on) {
            if (current == accountId) return@withContext
            val account = dao.getAccount(accountId) ?: return@withContext
            // A run may be in the middle of a song that is about to move, even with backup off till
            // now (switched off and on again during one big upload): stop it, then start over.
            scheduler.cancel()
            dao.moveWaitingBackups(accountId, now)
            // Today's downloads are only counted ("Back up N existing"); new ones are sent. One
            // already in a Drive (relinked after a reconnect) is counted as backed up there.
            dao.insertUploadsForDownloads(accountId, CloudUploadState.EXISTING.name, now)
            dao.markLinkedUploadsDone(now)
            settings.setSaveAccount(account)
            settings.setBackupAccount(account)
            kickIfQueued()
        } else {
            if (current != accountId) return@withContext
            settings.setBackupAccount(null)
            dao.unqueueBackupUploads(accountId, now)
        }
    }

    /**
     * "Back up N existing downloads" for [accountId]. A song found in a Drive since it was counted
     * is backed up already, never sent again.
     */
    suspend fun backUpExisting(accountId: Long): Int {
        restore.settle()
        val now = System.currentTimeMillis()
        dao.markLinkedUploadsDone(now)
        val n = dao.queueExistingUploads(accountId, now, onPhoneOnly = settings.restoredAt.value != null)
        clearFull(accountId)
        if (n > 0) scheduler.kick()
        return n
    }

    /** "Try again" after [accountId]'s Drive was full, or after a reconnect: runs whatever can go. */
    suspend fun resume(accountId: Long) {
        restore.settle()
        clearFull(accountId)
        kickIfQueued()
    }

    /**
     * Disconnects [accountId] from uploads around [remove], which deletes the account row (its
     * upload rows go with it): the run stops first, since it may be in the middle of one of this
     * account's songs, and starts again after for the accounts that remain. Backup on the removed
     * account turns off rather than moving: Stash never starts sending the user's songs to another
     * account on its own.
     */
    suspend fun <T> removingAccount(accountId: Long, remove: suspend () -> T): T {
        restore.settle()
        var removed = false
        try {
            scheduler.cancel()
            val result = remove()
            removed = true
            // Only now: a removal that fails leaves the account as it was, backup included.
            if (settings.backupAccountId.value == accountId) settings.setBackupAccount(null)
            if (settings.saveAccountId.value == accountId) settings.setSaveAccount(null)
            settings.setDriveFull(accountId, false)
            settings.clear(accountId)
            return result
        } finally {
            // Also when the screen that asked is closed meanwhile: the other accounts' songs must
            // not wait for the next app start.
            withContext(NonCancellable) {
                if (removed) countRemovedDownloads()
                try {
                    kickIfQueued()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w(TAG, "uploads not restarted after a disconnect: ${e.javaClass.simpleName}")
                }
            }
        }
    }

    /**
     * Downloads that just stopped being cloud songs (their folder or account was removed) have no
     * upload row, which reads as "new downloads" while backup is on: count them instead, like any
     * download from before backup, so a removal never starts a surprise upload. A song the removal
     * only unlinked already has a row, on the account it left: that one goes back to backup too.
     */
    suspend fun countRemovedDownloads() {
        try {
            restore.settle()
            settings.backupAccountId.value?.let {
                dao.insertUploadsForDownloads(it, CloudUploadState.EXISTING.name, System.currentTimeMillis())
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "removed downloads not counted: ${e.javaClass.simpleName}")
        }
        moveUnlinkedBackups()
    }

    /**
     * A song linked to another account waits for backup on that account. Once the link goes (its copy
     * trashed in that Drive, its picked folder removed) it has no cloud copy, and no card counts a row
     * on an account that isn't the backup one, so it would drop out of backup with nothing said.
     */
    private suspend fun moveUnlinkedBackups() {
        try {
            settings.backupAccountId.value?.let { dao.moveWaitingBackups(it, System.currentTimeMillis()) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "unlinked downloads not moved to backup: ${e.javaClass.simpleName}")
        }
    }

    private suspend fun clearFull(accountId: Long) {
        if (accountId in settings.fullAccounts.value) settings.setDriveFull(accountId, false)
    }

    /** Starts a run if any account that isn't full has songs waiting. */
    private suspend fun kickIfQueued() {
        if (dao.countQueuedUploads(settings.fullAccounts.value.toList()) > 0) scheduler.kick()
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    fun status(accountId: Long): Flow<UploadStatus> = combine(
        // A restored library also waits with songs it lost: the card says how many a tap would send.
        settings.restoredAt.flatMapLatest { dao.observeUploadCounts(accountId, onPhoneOnly = it != null) },
        settings.backupAccountId,
        settings.fullAccounts,
        scheduler.running,
        scheduler.wifiOnly,
    ) { counts, backup, full, running, wifiOnly ->
        fun n(state: CloudUploadState) = counts.firstOrNull { it.state == state.name }?.count ?: 0
        UploadStatus(
            backupOn = backup == accountId, saved = n(CloudUploadState.DONE), queued = n(CloudUploadState.QUEUED),
            existing = n(CloudUploadState.EXISTING), failed = n(CloudUploadState.FAILED),
            driveFull = accountId in full, running = running, wifiOnly = wifiOnly,
        )
    }

    /**
     * Starts watching for new downloads while backup is on (once, at app start). A download that
     * lands without an upload row is queued for the backup account and the worker is kicked.
     * Also resumes a queue left from before the process died. A restored library is settled first:
     * its downloads are not new, and its queue is of the day the backup was made.
     *
     * This is all of cloud storage that runs as the app starts, so the sign-ins an older version kept
     * get their owner here too, for every provider.
     */
    @OptIn(ExperimentalCoroutinesApi::class, FlowPreview::class)
    fun start() {
        if (config.anyEnabled) scope.launch { nameSignIns() }
        if (!available || watcher != null) return
        watcher = scope.launch {
            while (!settled()) delay(WATCH_RESTART_MS)
            // Rows counted as waiting for songs that are in a Drive (left by an older build, or by a
            // reconnect whose scan relinked them after backup counted them) say "Backed up".
            try {
                dao.markLinkedUploadsDone(System.currentTimeMillis())
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "linked downloads not marked as backed up: ${e.javaClass.simpleName}")
            }
            // A scan finds a trashed copy with nothing here looking: this is where it comes back.
            // Before the kick, so a queued song isn't sent to the account it left.
            moveUnlinkedBackups()
            try {
                kickIfQueued()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "upload queue not resumed: ${e.javaClass.simpleName}")
            }
            // A database hiccup must not end backup until the next app start: watch again.
            while (true) {
                try {
                    settings.backupAccountId
                        .flatMapLatest { account ->
                            // No distinctUntilChanged: if queueing failed, the next change to the
                            // library tries again even when the count is the same.
                            if (account == null) emptyFlow()
                            else dao.observeDownloadsWithoutUpload().filter { it > 0 }.map { account }
                        }
                        // A playlist download lands song by song: one pass a few seconds after the last.
                        .debounce(WATCH_DEBOUNCE_MS)
                        .collect { account -> queueNewDownloads(account) }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w(TAG, "backup watcher restarting: ${e.javaClass.simpleName}")
                    delay(WATCH_RESTART_MS)
                }
            }
        }
    }

    /** The next start tries again when this fails, as long as there was no restore. */
    private suspend fun nameSignIns() {
        try {
            signIns.get().nameSignIns()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "cloud sign-ins not named: ${e.javaClass.simpleName}")
        }
    }

    /** False on a database hiccup: nothing may be queued or sent until [UploadsAfterRestore.settle] has gone through. */
    private suspend fun settled(): Boolean = try {
        restore.settle()
        true
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.w(TAG, "uploads not checked for a restore, trying again: ${e.javaClass.simpleName}")
        false
    }

    /** For tests: [start]'s watcher outlives the database otherwise. */
    internal fun stopWatching() {
        watcher?.cancel()
        watcher = null
    }

    private suspend fun queueNewDownloads(accountId: Long) {
        try {
            // The account may have been disconnected meanwhile: then the switch is off already.
            if (dao.getAccount(accountId) == null) return
            val now = System.currentTimeMillis()
            val restoredAt = settings.restoredAt.value
            if (restoredAt == null) dao.insertUploadsForDownloads(accountId, CloudUploadState.QUEUED.name, now)
            else queueDownloadsSince(restoredAt, accountId, now)
            // Not a plain kick: a pass that was waiting out its delay may find them already counted.
            kickIfQueued()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "new downloads not queued for backup: ${e.javaClass.simpleName}")
        }
    }

    /**
     * After a restore a sync also finds songs again whose files were in the listener's music folder all along: downloaded
     * since the backup was made, so the restored library didn't know them. Nobody asked for those to be sent, so they are
     * counted like the downloads it did know. A file whose age can't be told is taken for one of them.
     */
    private suspend fun queueDownloadsSince(restoredAt: Long, accountId: Long, now: Long) {
        val (new, foundAgain) = dao.downloadsWithoutUpload().partition { (files.writtenAt(it.filePath) ?: 0L) >= restoredAt }
        for ((songs, state) in listOf(foundAgain to CloudUploadState.EXISTING, new to CloudUploadState.QUEUED)) {
            songs.map { it.id }.chunked(CloudDao.BIND_CHUNK).forEach { dao.insertUploadsForDownloads(it, accountId, state.name, now) }
        }
    }

    companion object {
        private const val TAG = "CloudUploads"
        private const val WATCH_DEBOUNCE_MS = 3_000L
        private const val WATCH_RESTART_MS = 30_000L

        /**
         * The toast after a "Save to Google Drive" tap on a song, album or playlist, up to where the
         * songs that stayed on another account are concerned ([SaveRequest.elsewhere]): the screen
         * adds those. Empty when that is all there is to say.
         *
         * A toast shows two lines from Android 12. When the screen has more to add, the first clause
         * leaves out the address, so "3 songs are waiting on ron@gmail.com." isn't the part cut off.
         */
        fun message(r: SaveRequest): String {
            val elsewhere = r.elsewhere.sumOf { it.waiting + it.inDrive }
            val sending = r.queued + r.alreadyQueued - elsewhere
            val to = if (elsewhere > 0) "" else " to ${r.to ?: "Google Drive"}"
            return buildString {
                when {
                    sending == 1 -> append("Saving 1 song$to.")
                    sending > 1 -> append("Saving $sending songs$to.")
                    elsewhere == 0 -> append("Nothing to save yet.")
                }
                when {
                    r.notDownloaded == 1 -> append(" 1 song isn't downloaded yet.")
                    r.notDownloaded > 1 -> append(" ${r.notDownloaded} songs aren't downloaded yet.")
                }
                if (sending == 0 && elsewhere == 0 && r.notDownloaded > 0) {
                    // "Nothing to save yet. 3 songs aren't downloaded yet." reads oddly: say it plainly.
                    clear()
                    append(if (r.notDownloaded == 1) "Download this song first to save it to Google Drive." else "Download these songs first to save them to Google Drive.")
                }
            }.trim()
        }
    }
}
