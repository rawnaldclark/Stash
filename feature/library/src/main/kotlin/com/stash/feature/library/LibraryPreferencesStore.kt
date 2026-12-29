package com.stash.feature.library

import android.content.Context
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.first
import javax.inject.Inject
import javax.inject.Singleton

private val Context.libraryPrefsDataStore by preferencesDataStore("library_prefs")

/**
 * Persists the Library screen's sorts + source filter across app
 * restarts. Mirrors [com.stash.core.media.PlaybackStateStore]'s shape —
 * a tiny Preferences DataStore, read once at ViewModel init and written
 * on every user change.
 */
@Singleton
class LibraryPreferencesStore @Inject constructor(
    @ApplicationContext private val context: Context,
) {
    private object Keys {
        val SORT_ORDER = stringPreferencesKey("sort_order")
        val SOURCE_FILTER = stringPreferencesKey("source_filter")
        val FLAC_RATE = intPreferencesKey("flac_rate_hz")
    }

    /**
     * The one sort every Library list shared before each had its own (2026-12). Nothing writes it
     * any more: it is each list's sort until one is picked for that list ([SortList.fromShared]).
     */
    suspend fun getSortOrder(): SortOrder {
        val stored = context.libraryPrefsDataStore.data.first()[Keys.SORT_ORDER]
        return stored?.let { runCatching { SortOrder.valueOf(it) }.getOrNull() } ?: SortOrder.RECENT
    }

    /** The sort picked for [list], or null when none has been (see [loadLibrarySorts]). */
    suspend fun getSortOrder(list: SortList): SortOrder? {
        val stored = context.libraryPrefsDataStore.data.first()[stringPreferencesKey(list.key)]
        return stored?.let { runCatching { SortOrder.valueOf(it) }.getOrNull() }
    }

    /** The sort picked for one playlist's page, or null for the playlist's own order. */
    suspend fun getPlaylistSort(sourceId: String): SortOrder? {
        val stored = context.libraryPrefsDataStore.data.first()[playlistSortKey(sourceId)]
        return stored?.let { runCatching { SortOrder.valueOf(it) }.getOrNull() }
    }

    /** The playlist's own order is the absence of a choice, so picking it keeps nothing. */
    suspend fun setPlaylistSort(sourceId: String, order: SortOrder) {
        context.libraryPrefsDataStore.edit {
            if (order == SortOrder.PLAYLIST_ORDER) it.remove(playlistSortKey(sourceId)) else it[playlistSortKey(sourceId)] = order.name
        }
    }

    /** By the playlist's source id, not its row's number: a restored backup can give that number to another playlist. */
    private fun playlistSortKey(sourceId: String) = stringPreferencesKey("${SortList.PLAYLIST_PAGE.key}:$sourceId")

    suspend fun getSourceFilter(): SourceFilter {
        val stored = context.libraryPrefsDataStore.data.first()[Keys.SOURCE_FILTER]
        return stored?.let { runCatching { SourceFilter.valueOf(it) }.getOrNull() } ?: SourceFilter.ALL
    }

    /** The sample rate the FLAC filter is narrowed to, in Hz (see FlacRates.kt); null = any. */
    suspend fun getFlacRate(): Int? = context.libraryPrefsDataStore.data.first()[Keys.FLAC_RATE]

    suspend fun setSortOrder(list: SortList, order: SortOrder) {
        context.libraryPrefsDataStore.edit { it[stringPreferencesKey(list.key)] = order.name }
    }

    /** Saves [filter], and [flacRate] with it: the rate means nothing without the FLAC filter. */
    suspend fun setSourceFilter(filter: SourceFilter, flacRate: Int? = null) {
        context.libraryPrefsDataStore.edit {
            it[Keys.SOURCE_FILTER] = filter.name
            if (flacRate == null) it.remove(Keys.FLAC_RATE) else it[Keys.FLAC_RATE] = flacRate
        }
    }
}

/**
 * Every Library list's sort: the one picked for that list, or, while none has been, the order the
 * list showed under the old shared sort ([SortList.fromShared]), so nobody's order changes when sorts
 * become per list. Not a member: a test's mock store answers only the reads it stubs, and an
 * unstubbed per-list read (null) means "none picked" here.
 */
internal suspend fun LibraryPreferencesStore.loadLibrarySorts(): LibrarySorts {
    val shared = getSortOrder()
    suspend fun sortOf(tab: LibraryTab): SortOrder = tab.sortList.resolve(getSortOrder(tab.sortList), shared)
    return LibrarySorts(
        songs = sortOf(LibraryTab.TRACKS),
        liked = sortOf(LibraryTab.LIKED),
        playlists = sortOf(LibraryTab.PLAYLISTS),
        artists = sortOf(LibraryTab.ARTISTS),
        albums = sortOf(LibraryTab.ALBUMS),
        device = sortOf(LibraryTab.DEVICE),
    )
}
