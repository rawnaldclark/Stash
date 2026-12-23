package com.stash.core.data.social

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.stash.core.data.db.LibrarySwaps
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

/**
 * The like-mirroring file: the outbox ([LikeOutbox]), the likes a service already had ([LikeOwnership]) and when Spotify's Liked
 * Songs last came in full ([SpotifyLikedSongsFetch]). Its own file, so a corrupt outbox can never take the switches in
 * `like_preferences` with it. One instance per process (DataStore's rule). Read and written only through [LikeMirrorFile].
 */
internal val Context.likeMirrorDataStore: DataStore<Preferences> by preferencesDataStore(
    name = "like_mirror",
    corruptionHandler = ReplaceFileCorruptionHandler { emptyPreferences() },
)

/**
 * The like-mirroring file ([store]), and which library it is about. It knows songs by their row numbers, and a restore that
 * replaces the library gives those out again, to other songs ([LibrarySwaps]): a heart still waiting for the network would then
 * like a song on Spotify the listener never hearted, and an un-heart would take away a like of their own. So the file keeps the
 * number of restores it was written after ([swaps]). After any other number it reads as empty, and the first write starts it
 * afresh.
 */
internal class LikeMirrorFile(
    private val store: DataStore<Preferences>,
    private val swaps: () -> Long,
) : DataStore<Preferences> {

    /**
     * The library this app started with: read at once, not when first needed, which could be after a restore. What is written here
     * is about that one, also by an app that is still running when a restore swaps it: the song numbers it holds are from before.
     */
    private val library: Long = swaps()

    /** A restore has swapped the library since this app started: a song number from before it is another song's now. */
    fun swapped(): Boolean = swaps() != library

    override val data: Flow<Preferences> = store.data.map { if (swapped()) emptyPreferences() else ofThisLibrary(it) }

    override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences =
        store.updateData { transform(ofThisLibrary(it)).toMutablePreferences().apply { this[LIBRARY] = library } }

    /** Builds up to 0.9.128 didn't say which library they wrote about: the one from before any restore. */
    private fun ofThisLibrary(kept: Preferences): Preferences =
        if ((kept[LIBRARY] ?: 0L) == library) kept else emptyPreferences()

    private companion object {
        val LIBRARY = longPreferencesKey("library")
    }
}
