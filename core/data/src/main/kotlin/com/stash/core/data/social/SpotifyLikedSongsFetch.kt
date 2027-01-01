package com.stash.core.data.social

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.longPreferencesKey
import com.stash.core.data.db.LibraryBoundStore
import com.stash.core.data.db.LibrarySwaps
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.first

/**
 * When the listener's Spotify Liked Songs were last fetched in full: the only copy that can say a song is NOT liked there
 * ([ServiceLikedThereCheck]). The playlist's own last-synced time moves on every sync, a partial fetch included (a page that
 * errored, a cap), so it can't say that. Written by DiffWorker for each Spotify Liked Songs it reads: the time when the fetch
 * was complete, nothing (cleared) when it wasn't. A restore that replaces the library brings an older copy of Liked Songs, which
 * that fetch says nothing about: nothing then either ([LibraryBoundStore]).
 */
@Singleton
class SpotifyLikedSongsFetch internal constructor(store: DataStore<Preferences>, swaps: () -> Long = { 0L }) {

    @Inject constructor(@ApplicationContext context: Context) : this(context.likeMirrorDataStore, { LibrarySwaps.count(context) })

    private val store = LibraryBoundStore(store, swaps)

    /** A fetch of Spotify Liked Songs landed at [at]; [complete] when every song came (not partial, not an empty failure). */
    suspend fun fetched(complete: Boolean, at: Long) {
        store.edit { if (complete) it[COMPLETE_AT] = at else it.remove(COMPLETE_AT) }
    }

    /** When the last fetch landed, if it was complete; null when it wasn't (or none ever was). */
    suspend fun completeAt(): Long? = store.data.first()[COMPLETE_AT]

    internal companion object {
        val COMPLETE_AT = longPreferencesKey("spotify_liked_complete_at_v1")
    }
}
