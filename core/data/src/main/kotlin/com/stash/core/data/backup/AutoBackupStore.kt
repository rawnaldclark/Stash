package com.stash.core.data.backup

import android.content.Context
import android.net.Uri
import androidx.datastore.core.DataStore
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import javax.inject.Inject
import javax.inject.Singleton

/** How often an automatic backup is saved. */
enum class AutoBackupEvery(val days: Long) { DAY(1), WEEK(7) }

/** Why the last automatic backup isn't there. */
enum class AutoBackupProblem {
    /** The folder is gone, or Stash may not write to it any more: only picking one again helps. */
    FOLDER,

    /** It didn't save (no space, a card taken out half-way): the next try may. */
    NOT_SAVED,
}

/**
 * What Settings shows of the automatic backups.
 *
 * @property every     How often; null while they are off.
 * @property folder    The folder they go to. Kept while they are off, so turning them on again asks for nothing.
 * @property lastSavedAt When the newest one was saved, in epoch milliseconds; null before the first.
 */
data class AutoBackupState(
    val every: AutoBackupEvery? = null,
    val folder: Uri? = null,
    val folderName: String? = null,
    val lastSavedAt: Long? = null,
    val problem: AutoBackupProblem? = null,
)

private val Context.autoBackupDataStore: DataStore<Preferences> by preferencesDataStore(
    name = "auto_backup",
    corruptionHandler = ReplaceFileCorruptionHandler { emptyPreferences() },
)

/**
 * The automatic backups' settings. A backup doesn't carry them (`DatabaseBackupManager.NEVER_BACKED_UP`): Android lets this
 * install alone write to the folder, and the files listed here are the ones this install saved.
 */
@Singleton
class AutoBackupStore internal constructor(private val store: DataStore<Preferences>) {
    @Inject constructor(@ApplicationContext context: Context) : this(context.autoBackupDataStore)

    private val everyKey = stringPreferencesKey("every")
    private val folderKey = stringPreferencesKey("folder")
    private val folderNameKey = stringPreferencesKey("folder_name")
    private val savedAtKey = longPreferencesKey("last_saved_at")
    private val problemKey = stringPreferencesKey("problem")

    /** The backups Stash saved and still keeps, oldest first, one address a line. */
    private val filesKey = stringPreferencesKey("files")

    val state: Flow<AutoBackupState> = store.data.map { p ->
        AutoBackupState(
            every = p[everyKey]?.let { name -> AutoBackupEvery.entries.firstOrNull { it.name == name } },
            folder = p[folderKey]?.let(Uri::parse),
            folderName = p[folderNameKey],
            lastSavedAt = p[savedAtKey],
            problem = p[problemKey]?.let { name -> AutoBackupProblem.entries.firstOrNull { it.name == name } },
        )
    }

    suspend fun files(): List<Uri> = store.data.first()[filesKey].orEmpty().lines().filter { it.isNotBlank() }.map(Uri::parse)

    suspend fun setEvery(every: AutoBackupEvery?) {
        store.edit { p -> if (every == null) p.remove(everyKey) else p[everyKey] = every.name }
    }

    /** Another folder starts anew: what is in the one before stays there, and is no longer Stash's to tidy up. */
    suspend fun setFolder(folder: Uri, name: String?) {
        store.edit { p ->
            if (p[folderKey] != folder.toString()) {
                p.remove(filesKey)
                p.remove(savedAtKey)
            }
            p[folderKey] = folder.toString()
            if (name == null) p.remove(folderNameKey) else p[folderNameKey] = name
            p.remove(problemKey)
        }
    }

    suspend fun saved(at: Long, files: List<Uri>) {
        store.edit { p ->
            p[savedAtKey] = at
            p[filesKey] = files.joinToString("\n")
            p.remove(problemKey)
        }
    }

    suspend fun setProblem(problem: AutoBackupProblem) {
        store.edit { it[problemKey] = problem.name }
    }
}
