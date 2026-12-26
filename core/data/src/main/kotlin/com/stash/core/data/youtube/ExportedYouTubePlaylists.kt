package com.stash.core.data.youtube

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.stringSetPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.stash.core.data.db.chunkedForBind
import com.stash.core.data.db.dao.PlaylistDao
import com.stash.core.data.weblink.mirror.RoomMirrorLibrary
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.first
import javax.inject.Inject
import javax.inject.Singleton

/** Dedicated DataStore for the playlists Stash made on YouTube Music. */
private val Context.exportedYouTubePlaylistsDataStore: DataStore<Preferences> by preferencesDataStore(
    name = "exported_youtube_playlists",
    corruptionHandler = ReplaceFileCorruptionHandler { emptyPreferences() },
)

/**
 * The playlists "Add to YouTube Music" made (issue #1111), each with the playlist it was made from.
 *
 * The YouTube sync reads every playlist of the account, so it would bring each of them back beside its original. It leaves
 * them out ([doubles]) while the original is in Stash; once that is gone, the one on YouTube Music syncs like any other.
 *
 * The original is remembered by its source id: a restored backup gives its row another number, never another source id.
 */
@Singleton
class ExportedYouTubePlaylists internal constructor(
    private val store: DataStore<Preferences>,
    private val playlistDao: PlaylistDao,
) {
    @Inject constructor(@ApplicationContext context: Context, playlistDao: PlaylistDao) :
        this(context.exportedYouTubePlaylistsDataStore, playlistDao)

    /** Each as "<YouTube playlist id> <source id of the original>". One playlist can have been exported several times. */
    private val madeKey = stringSetPreferencesKey("made")

    /** YouTube Music playlist [youTubeId] was made from Stash's playlist [playlistId]. */
    suspend fun remember(youTubeId: String, playlistId: Long) {
        val original = lasting(playlistDao.getById(playlistId)?.sourceId ?: return)
        store.edit { it[madeKey] = it[madeKey].orEmpty() + "${youTubeId.removePrefix("VL")} $original" }
    }

    /**
     * [sourceId], or the lasting one of a playlist from another device that goes by another until the first sync after a restored
     * backup is through ([RoomMirrorLibrary.release]).
     */
    private fun lasting(sourceId: String): String =
        RoomMirrorLibrary.releasedFrom(sourceId)?.let { RoomMirrorLibrary.SOURCE_PREFIX + it } ?: sourceId

    /** The YouTube ids, without "VL", of those whose original is still in Stash. */
    suspend fun doubles(): Set<String> {
        val made = store.data.first()[madeKey].orEmpty().map { it.substringBefore(' ') to it.substringAfter(' ') }
        val here = made.map { (_, original) -> original }.distinct()
            .chunkedForBind { playlistDao.findBySourceIds(it) }
            .filter { it.isActive }.mapTo(HashSet()) { it.sourceId }
        // One from another device that goes by another source id for now ([lasting]) is in Stash all the while.
        if (made.any { (_, original) -> original !in here && original.startsWith(RoomMirrorLibrary.SOURCE_PREFIX) }) {
            playlistDao.getAllForBackupMerge().filter { it.isActive }.mapTo(here) { lasting(it.sourceId) }
        }
        return made.filter { (_, original) -> original in here }.mapTo(HashSet()) { (youTubeId, _) -> youTubeId }
    }
}
