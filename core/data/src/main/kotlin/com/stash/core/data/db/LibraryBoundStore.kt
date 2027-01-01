package com.stash.core.data.db

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.longPreferencesKey
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

/**
 * A preferences file ([store]), and which library it is about. It knows songs and playlists by their row numbers, and a restore
 * that replaces the library gives those out again, to others ([LibrarySwaps]): a heart still waiting for the network would then
 * like a song on Spotify the listener never hearted, an un-heart would take away a like of their own, and the queue that was
 * playing would come back as other songs. So the file keeps the number of restores it was written after. After any other number
 * it reads as empty, and the first write starts it afresh.
 *
 * A restore of the settings alone isn't counted, and would put back a file like this as any other. So each also belongs on the
 * list of those a backup never carries (NEVER_BACKED_UP, above [DatabaseBackupManager]).
 *
 * @param swaps how many restores there have been by now
 * @param library the library this app started with: known at once, not when first needed, which could be after a restore. What is
 *   written here is about that one, also by an app that is still running when a restore swaps it: the row numbers it holds are
 *   from before.
 * @param unmarked the library a file that doesn't say is about: an older version wrote it.
 */
class LibraryBoundStore internal constructor(
    private val store: DataStore<Preferences>,
    private val swaps: () -> Long,
    private val library: Long = swaps(),
    private val unmarked: Long = 0L,
) : DataStore<Preferences> {

    /** As the app opens it: about the right library also when that is only after a restore, by the app that restored. */
    constructor(store: DataStore<Preferences>, context: Context) :
        this(store, { LibrarySwaps.count(context) }, LibrarySwaps.startedWith(context), LibrarySwaps.unmarked(context))

    /** A restore has swapped the library since this app started: a row number from before it is another song's or playlist's now. */
    internal fun swapped(): Boolean = swaps() != library

    override val data: Flow<Preferences> = store.data.map { if (swapped()) emptyPreferences() else ofThisLibrary(it) }

    override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences =
        store.updateData { transform(ofThisLibrary(it)).toMutablePreferences().apply { this[LIBRARY] = library } }

    private fun ofThisLibrary(kept: Preferences): Preferences =
        if ((kept[LIBRARY] ?: unmarked) == library) kept else emptyPreferences()

    private companion object {
        val LIBRARY = longPreferencesKey("library")
    }
}
