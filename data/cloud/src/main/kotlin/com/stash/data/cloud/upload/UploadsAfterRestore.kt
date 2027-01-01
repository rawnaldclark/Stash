package com.stash.data.cloud.upload

import android.util.Log
import com.stash.core.data.db.dao.CloudDao
import com.stash.core.data.db.entity.CloudAccountEntity
import com.stash.core.data.db.entity.CloudUploadState
import com.stash.core.model.CloudProvider
import com.stash.data.cloud.LibraryAtStart
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import javax.inject.Inject
import javax.inject.Singleton

/**
 * What a restore means for saving to Google Drive. A restore that replaces the library brings back the accounts, the songs and
 * the upload queue of the day the backup was made, or another phone's, while the choices ("Back up my downloads", which account
 * saves go to) stay on this phone. Stash never starts sending songs because of that:
 *
 *  - A choice goes to the same account in the restored library, found by Google's own id for it. When it isn't there, the choice
 *    is off.
 *  - What was queued on the day of the backup, or part-way through an upload, is only counted.
 *  - Every download that is in the restored library is only counted ("Back up N existing"). From then on new ones are sent.
 *
 * Worked out once each time the app starts, before anything is queued or sent: [CloudUploads] and [CloudUploadWorker] both wait
 * for [settle].
 */
@Singleton
class UploadsAfterRestore @Inject constructor(
    private val dao: CloudDao,
    private val settings: CloudUploadSettings,
    private val library: LibraryAtStart,
) {
    private val lock = Mutex()

    @Volatile private var settled = false

    /**
     * Returns once the queue and the choices are about the library the app started with. Throws when the database or the
     * settings couldn't be read or written: nothing may be queued or sent then, and the next call tries again.
     */
    suspend fun settle() {
        if (settled) return
        lock.withLock {
            if (settled) return
            settleNow()
            settled = true
        }
    }

    private suspend fun settleNow() {
        val kept = settings.kept()
        val backupRow = kept.backup?.let { dao.getAccount(it.rowId) }
        val saveRow = kept.save?.let { dao.getAccount(it.rowId) }
        // The count says so. So does a number that is another account's now, should a restore ever go uncounted.
        val restored = kept.library != library.count || kept.backup.isNowAnother(backupRow) || kept.save.isNowAnother(saveRow)
        if (!restored) {
            // Choices of 0.9.128 and older don't say which account they meant: the one that has the number.
            if (kept.backup.isNoted(backupRow) && kept.save.isNoted(saveRow)) return
            settings.settle(backupRow?.takeIf { it.isDrive() }, saveRow?.takeIf { it.isDrive() }, restoredAt = null)
            return
        }
        val now = System.currentTimeMillis()
        val waiting = dao.unqueueAllUploads(now)
        val backup = kept.backup?.let { sameAccount(it) }
        val save = kept.save?.let { sameAccount(it) }
        if (backup != null) dao.insertUploadsForRestored(backup.id, CloudUploadState.EXISTING.name, now)
        // Last, and in one go: cut short before it, all of this happens again at the next start.
        settings.settle(backup, save, restoredAt = now)
        Log.i(TAG, "library restored: $waiting uploads wait to be asked for, backup is ${if (backup != null) "on" else "off"}")
    }

    private suspend fun sameAccount(choice: KeptAccount): CloudAccountEntity? =
        choice.remoteId?.let { dao.findAccount(CloudProvider.GOOGLE_DRIVE.id, it) }

    private fun CloudAccountEntity.isDrive() = provider == CloudProvider.GOOGLE_DRIVE.id

    /** [row] has this choice's number, and is another account. */
    private fun KeptAccount?.isNowAnother(row: CloudAccountEntity?): Boolean =
        this?.remoteId != null && row != null && !(row.isDrive() && row.remoteId == remoteId)

    /** Nothing to write down for this choice: none was made, or it says which account it meant and [row] is still there. */
    private fun KeptAccount?.isNoted(row: CloudAccountEntity?): Boolean = this == null || (remoteId != null && row != null)

    private companion object {
        const val TAG = "CloudUploads"
    }
}
