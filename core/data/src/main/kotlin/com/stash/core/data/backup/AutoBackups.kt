package com.stash.core.data.backup

import android.content.Context
import android.net.Uri
import android.util.Log
import androidx.annotation.VisibleForTesting
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import com.stash.core.data.db.DatabaseBackupManager
import com.stash.core.data.sync.enqueueUniquePeriodicWorkReviving
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Backups that save themselves (Settings › Library & Storage › Automatic backups): the file "Export backup" makes for
 * "Everything", put in a folder the listener picked, every day or every week. Off until they turn it on.
 *
 * The newest [KEEP] stay. Only a file this install saved itself is ever deleted ([AutoBackupStore.files]): not one that merely
 * looks like a backup, not another phone's in the same folder, and not one saved by hand.
 */
@Singleton
class AutoBackups @Inject constructor(
    @ApplicationContext private val context: Context,
    private val store: AutoBackupStore,
    private val folders: BackupFolders,
    private val manager: DatabaseBackupManager,
) {
    /** How a run ended. */
    enum class Outcome { SAVED, OFF, FOLDER_GONE, NOT_SAVED }

    val state: Flow<AutoBackupState> = store.state

    /** Writes the backup into the empty file it is given, or throws. */
    @VisibleForTesting
    internal var write: suspend (Uri) -> Unit = { manager.exportDatabase(it).getOrThrow() }

    @VisibleForTesting
    internal var now: () -> Long = System::currentTimeMillis

    private val saving = Mutex()

    /**
     * Saves one every [every]. False, and nothing changes, while there is no folder to save to: the listener picks one first
     * ([setFolder]).
     */
    suspend fun turnOn(every: AutoBackupEvery): Boolean {
        val before = state.first()
        val folder = before.folder ?: return false
        if (withContext(Dispatchers.IO) { folders.at(folder) } == null) return false
        store.setEvery(every)
        // Another rhythm keeps counting from the last one; turned on, the first is saved right away.
        schedule(every, if (before.every == null) ExistingPeriodicWorkPolicy.CANCEL_AND_REENQUEUE else ExistingPeriodicWorkPolicy.UPDATE)
        return true
    }

    /** Backups go to [folder] from now on, [every] so often. The first one is saved there right away. */
    suspend fun setFolder(folder: Uri, every: AutoBackupEvery) {
        store.setFolder(folder, withContext(Dispatchers.IO) { folders.at(folder)?.name })
        store.setEvery(every)
        schedule(every, ExistingPeriodicWorkPolicy.CANCEL_AND_REENQUEUE)
    }

    /** No more new ones. Those already saved stay. */
    suspend fun turnOff() {
        store.setEvery(null)
        WorkManager.getInstance(context).cancelUniqueWork(UNIQUE_NAME)
    }

    /** At each start: the schedule is there when they are on, also after an update of Stash or a job that ended for good. */
    suspend fun ensureScheduled() {
        schedule(state.first().every ?: return, ExistingPeriodicWorkPolicy.KEEP)
    }

    private suspend fun schedule(every: AutoBackupEvery, policy: ExistingPeriodicWorkPolicy) {
        val request = PeriodicWorkRequestBuilder<AutoBackupWorker>(every.days, TimeUnit.DAYS)
            .setConstraints(Constraints.Builder().setRequiresBatteryNotLow(true).build())
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, RETRY_MINUTES, TimeUnit.MINUTES)
            .build()
        WorkManager.getInstance(context).enqueueUniquePeriodicWorkReviving(UNIQUE_NAME, policy, request)
    }

    /** Saves one now, then deletes the oldest beyond [KEEP]. */
    suspend fun save(): Outcome = saving.withLock {
        withContext(Dispatchers.IO) {
            val state = store.state.first()
            if (state.every == null) return@withContext Outcome.OFF
            val folder = state.folder?.let(folders::at) ?: return@withContext problem(AutoBackupProblem.FOLDER)
            val at = now()
            val file = folder.create(fileName(at)) ?: return@withContext problem(AutoBackupProblem.NOT_SAVED)
            var saved = false
            try {
                write(file)
                saved = true
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "an automatic backup didn't save", e)
                return@withContext problem(AutoBackupProblem.NOT_SAVED)
            } finally {
                // Never half a backup: it would look like one to come back to.
                if (!saved) withContext(NonCancellable) { folder.delete(file) }
            }
            val files = store.files() + file
            // The new one is on record before an old one goes.
            store.saved(at, files)
            val old = files.dropLast(KEEP)
            if (old.isNotEmpty()) {
                old.forEach(folder::delete)
                store.saved(at, files.takeLast(KEEP))
            }
            Outcome.SAVED
        }
    }

    private suspend fun problem(problem: AutoBackupProblem): Outcome {
        store.setProblem(problem)
        return when (problem) {
            AutoBackupProblem.FOLDER -> Outcome.FOLDER_GONE
            AutoBackupProblem.NOT_SAVED -> Outcome.NOT_SAVED
        }
    }

    companion object {
        private const val TAG = "AutoBackup"
        internal const val UNIQUE_NAME = "stash_auto_backup"
        private const val RETRY_MINUTES = 30L

        /** How many stay in the folder. */
        const val KEEP = 7

        private val STAMP = DateTimeFormatter.ofPattern("yyyy-MM-dd-HHmm", Locale.ROOT)

        /** "stash-backup-2026-12-26-0312.zip", in the phone's own time: sorted by name, they are sorted by age. */
        internal fun fileName(at: Long, zone: ZoneId = ZoneId.systemDefault()): String =
            "stash-backup-${STAMP.format(Instant.ofEpochMilli(at).atZone(zone))}.zip"
    }
}
