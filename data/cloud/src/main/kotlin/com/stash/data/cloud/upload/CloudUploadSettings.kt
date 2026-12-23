package com.stash.data.cloud.upload

import android.content.Context
import android.content.SharedPreferences
import com.stash.core.data.db.entity.CloudAccountEntity
import com.stash.data.cloud.LibraryAtStart
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import javax.inject.Inject
import javax.inject.Singleton

/**
 * The upload side's small state: whether "Back up my downloads" is on (and for which Drive
 * account), which account saves go to, which accounts are paused because their Drive is full, and
 * the remembered Stash folder ids ([DriveFolderCache]). Nothing secret: ids and switches.
 *
 * All of it goes by an account's row number, and a restore that replaces the library gives those
 * numbers out again. So a choice also says which account it meant by Google's own id, and all of it
 * says after how many restores it was written. After another one it reads as nothing chosen, until
 * [UploadsAfterRestore] has found the same account in the restored library ([settle]).
 */
interface CloudUploadSettings : DriveFolderCache {
    /** The Drive account backup uploads to; null = backup is off. */
    val backupAccountId: StateFlow<Long?>
    suspend fun setBackupAccount(account: CloudAccountEntity?)

    /** The Drive account the user chose for saves and backup; null = never chose ([CloudUploads.saveAccountId] decides). */
    val saveAccountId: StateFlow<Long?>
    suspend fun setSaveAccount(account: CloudAccountEntity?)

    /** The accounts whose Drive said it's full: their uploads wait until the user tries again. */
    val fullAccounts: StateFlow<Set<Long>>
    suspend fun setDriveFull(accountId: Long, full: Boolean)

    /** The choices as they were made, whichever library that was in: for [UploadsAfterRestore] alone. */
    suspend fun kept(): KeptChoices

    /**
     * Writes in one go which accounts the choices are in this library. With a [restoredAt], what was
     * noted for the accounts of the library before (a full Drive, the folder ids) is forgotten.
     */
    suspend fun settle(backup: CloudAccountEntity?, save: CloudAccountEntity?, restoredAt: Long?)

    /** When Stash first started with the library a restore brought back; null when there was none to notice. */
    val restoredAt: StateFlow<Long?>
}

/** A choice as it was made: the account's row number then, and the account by Google's own id (null = 0.9.128 or older made it). */
data class KeptAccount(val rowId: Long, val remoteId: String?)

/** @property library How many restores there had been when they were made ([LibraryAtStart.count]). */
data class KeptChoices(val backup: KeptAccount?, val save: KeptAccount?, val library: Long)

/** [CloudUploadSettings] in private app preferences. */
@Singleton
class PrefsCloudUploadSettings @Inject constructor(
    @ApplicationContext private val context: Context,
    private val library: LibraryAtStart,
) : CloudUploadSettings {
    private val prefs by lazy { context.getSharedPreferences(PREFS, Context.MODE_PRIVATE) }

    private val backup by lazy { MutableStateFlow(if (ofThisLibrary()) choice(KEY_BACKUP)?.rowId else null) }
    private val save by lazy { MutableStateFlow(if (ofThisLibrary()) choice(KEY_SAVE)?.rowId else null) }
    private val full by lazy { MutableStateFlow(if (ofThisLibrary()) loadFull() else emptySet()) }
    private val restored by lazy { MutableStateFlow(prefs.getLong(KEY_RESTORED_AT, -1L).takeIf { it > 0 }) }

    override val backupAccountId: StateFlow<Long?> get() = backup.asStateFlow()
    override val saveAccountId: StateFlow<Long?> get() = save.asStateFlow()
    override val fullAccounts: StateFlow<Set<Long>> get() = full.asStateFlow()
    override val restoredAt: StateFlow<Long?> get() = restored.asStateFlow()

    override suspend fun setBackupAccount(account: CloudAccountEntity?) = withContext(Dispatchers.IO) {
        prefs.edit().choose(KEY_BACKUP, account).commit()
        backup.value = account?.id
    }

    override suspend fun setSaveAccount(account: CloudAccountEntity?) = withContext(Dispatchers.IO) {
        prefs.edit().choose(KEY_SAVE, account).commit()
        save.value = account?.id
    }

    /** The number is only right in this library ([LibraryAtStart.count]); the id finds the account in another one. */
    private fun SharedPreferences.Editor.choose(key: String, account: CloudAccountEntity?): SharedPreferences.Editor =
        putLong(key, account?.id ?: -1L).putString(key + REMOTE_ID, account?.remoteId).putLong(KEY_LIBRARY, library.count)

    private fun choice(key: String): KeptAccount? =
        prefs.getLong(key, -1L).takeIf { it > 0 }?.let { KeptAccount(it, prefs.getString(key + REMOTE_ID, null)) }

    /** 0.9.128 and older didn't write down a count: theirs is the one this version first started with. */
    private fun keptLibrary(): Long = prefs.getLong(KEY_LIBRARY, library.first)

    private fun ofThisLibrary(): Boolean = keptLibrary() == library.count

    override suspend fun kept(): KeptChoices = withContext(Dispatchers.IO) {
        KeptChoices(choice(KEY_BACKUP), choice(KEY_SAVE), keptLibrary())
    }

    override suspend fun settle(backup: CloudAccountEntity?, save: CloudAccountEntity?, restoredAt: Long?) = withContext(Dispatchers.IO) {
        prefs.edit().apply {
            if (restoredAt != null) {
                prefs.all.keys.filter { it.startsWith(FULL_PREFIX) || it.startsWith(FOLDER_PREFIX) }.forEach(::remove)
                putLong(KEY_RESTORED_AT, restoredAt)
            }
            choose(KEY_BACKUP, backup)
            choose(KEY_SAVE, save)
        }.commit()
        this@PrefsCloudUploadSettings.backup.value = backup?.id
        this@PrefsCloudUploadSettings.save.value = save?.id
        if (restoredAt != null) {
            full.value = emptySet()
            restored.value = restoredAt
        }
    }

    override suspend fun setDriveFull(accountId: Long, full: Boolean) = withContext(Dispatchers.IO) {
        val key = "$FULL_PREFIX$accountId"
        prefs.edit().apply { if (full) putBoolean(key, true) else remove(key) }.commit()
        this@PrefsCloudUploadSettings.full.update { if (full) it + accountId else it - accountId }
    }

    /**
     * The per-account flags. The old one-for-all `drive_full` flag says nothing about which account
     * it meant, so it goes: if that Drive is still full, its next upload says so again and sets the
     * account's own flag, at the cost of one request.
     */
    private fun loadFull(): Set<Long> {
        if (prefs.contains(KEY_LEGACY_FULL)) prefs.edit().remove(KEY_LEGACY_FULL).apply()
        return prefs.all.keys.mapNotNull { key -> key.takeIf { it.startsWith(FULL_PREFIX) }?.removePrefix(FULL_PREFIX)?.toLongOrNull() }.toSet()
    }

    override suspend fun get(accountId: Long, path: String): String? = withContext(Dispatchers.IO) {
        if (ofThisLibrary()) prefs.getString(folderKey(accountId, path), null) else null
    }

    override suspend fun put(accountId: Long, path: String, id: String) {
        withContext(Dispatchers.IO) { prefs.edit().putString(folderKey(accountId, path), id).apply() }
    }

    /** Forgets [path] and every folder remembered below it. */
    override suspend fun remove(accountId: Long, path: String) {
        withContext(Dispatchers.IO) {
            val key = folderKey(accountId, path)
            val doomed = prefs.all.keys.filter { it == key || it.startsWith("$key/") }
            if (doomed.isNotEmpty()) prefs.edit().apply { doomed.forEach(::remove) }.apply()
        }
    }

    override suspend fun clear(accountId: Long) {
        withContext(Dispatchers.IO) {
            val prefix = "$FOLDER_PREFIX$accountId:"
            val doomed = prefs.all.keys.filter { it.startsWith(prefix) }
            if (doomed.isNotEmpty()) prefs.edit().apply { doomed.forEach(::remove) }.apply()
        }
    }

    private fun folderKey(accountId: Long, path: String) = "$FOLDER_PREFIX$accountId:$path"

    private companion object {
        const val PREFS = "cloud_gdrive_uploads"
        const val KEY_BACKUP = "backup_account"
        const val KEY_SAVE = "save_account"

        /** After [KEY_BACKUP] and [KEY_SAVE]: the chosen account by Google's own id. */
        const val REMOTE_ID = "_remote_id"
        const val KEY_LIBRARY = "library"
        const val KEY_RESTORED_AT = "restored_at"
        const val KEY_LEGACY_FULL = "drive_full"
        const val FULL_PREFIX = "drive_full:"
        const val FOLDER_PREFIX = "folder:"
    }
}
