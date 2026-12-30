package com.stash.feature.library

import android.content.res.Resources
import androidx.annotation.StringRes

internal enum class EmptyTab {
    SONGS,
    LIKED_SONGS,
    PLAYLISTS,
    ARTISTS,
    ALBUMS,
}

/**
 * The on-screen name of an active Songs source filter ("FLAC ×" above the list, "No FLAC
 * songs…" when it empties it); null for [SourceFilter.ALL], which filters nothing.
 *
 * @param flacRate The sample rate the FLAC filter is narrowed to, said with it ("96 kHz FLAC").
 */
internal fun sourceFilterLabel(
    filter: SourceFilter,
    resources: Resources,
    flacRate: Int? = null,
): String? = when (filter) {
    SourceFilter.ALL -> null
    SourceFilter.YOUTUBE -> resources.getString(R.string.library_filter_youtube)
    SourceFilter.SPOTIFY -> resources.getString(R.string.library_filter_spotify)
    SourceFilter.FLAC -> when (flacRate) {
        null -> resources.getString(R.string.library_filter_flac)
        UNKNOWN_FLAC_RATE -> resources.getString(R.string.library_filter_flac_unknown)
        else -> resources.getString(R.string.library_filter_flac_rate, flacRateLabel(flacRate))
    }
    SourceFilter.NON_FLAC -> resources.getString(R.string.library_filter_non_flac)
    SourceFilter.DOWNLOADED -> resources.getString(R.string.library_filter_downloaded)
    // "Online" until 2026-11-01, when the mode itself took that name (Online / Offline).
    SourceFilter.ONLINE -> resources.getString(R.string.library_filter_not_downloaded)
    SourceFilter.CLOUD -> resources.getString(R.string.library_filter_cloud)
}

/**
 * The chip above a Songs list narrowed by [filter] ("Showing FLAC only", tap to clear); null for
 * [SourceFilter.ALL]. "Not downloaded" is a phrase, not a name, so it reads as one there.
 */
internal fun activeFilterChipLabel(
    filter: SourceFilter,
    resources: Resources,
    flacRate: Int? = null,
): String? = when (filter) {
    SourceFilter.ONLINE -> resources.getString(R.string.library_chip_showing_not_downloaded)
    SourceFilter.FLAC ->
        if (flacRate == UNKNOWN_FLAC_RATE) resources.getString(R.string.library_chip_showing_flac_unknown)
        else resources.getString(
            R.string.library_chip_showing_filter,
            sourceFilterLabel(filter, resources, flacRate),
        )
    else -> sourceFilterLabel(filter, resources)?.let {
        resources.getString(R.string.library_chip_showing_filter, it)
    }
}

/**
 * The empty-state line for a Library tab emptied by the user's own search [query] or source
 * [filter], rather than by an empty library; null when neither is active, so the tab keeps its
 * "Sync your library…" / "Connect a service…" line.
 *
 * Without it, a FLAC filter persisted from days ago (or a search that matched nothing) blamed
 * sync or a missing connection for an empty list the user could fix with one tap.
 */
internal fun noMatchMessage(
    tab: EmptyTab,
    query: String,
    resources: Resources,
    filter: SourceFilter = SourceFilter.ALL,
    flacRate: Int? = null,
): String? {
    val q = query.trim()
    // "No Not downloaded songs…" doesn't read: this filter is said as a phrase.
    if (filter == SourceFilter.ONLINE) {
        return if (q.isNotEmpty()) resources.getString(R.string.library_no_match_songs_online_query, q)
        else resources.getString(R.string.library_no_match_songs_online)
    }
    val label = sourceFilterLabel(filter, resources, flacRate)
    return when {
        q.isNotEmpty() && label != null -> resources.getString(R.string.library_no_match_songs_filter_query, label, q)
        label != null -> resources.getString(R.string.library_no_match_songs_filter, label)
        q.isNotEmpty() -> {
            val resId = when (tab) {
                EmptyTab.SONGS -> R.string.library_no_match_songs_query
                EmptyTab.LIKED_SONGS -> R.string.library_no_match_liked_songs_query
                EmptyTab.PLAYLISTS -> R.string.library_no_match_playlists_query
                EmptyTab.ARTISTS -> R.string.library_no_match_artists_query
                EmptyTab.ALBUMS -> R.string.library_no_match_albums_query
            }
            resources.getString(resId, q)
        }
        else -> null
    }
}

/**
 * What the Songs tab says with no songs at all (LibraryEmptyState in LibraryScreen):
 * the body copy and where its main button leads. The three ways music arrives are always named
 * (sync, Search, import from the phone); the main button is Sync once a service is connected and
 * connecting one before that, because Sync now with nothing connected has nothing to fetch.
 *
 * @property connectFirst True: the main button opens Settings › Accounts. False: the Sync tab.
 */
internal data class EmptyLibraryPrompt(
    @StringRes val body: Int,
    @StringRes val primaryLabel: Int,
    val connectFirst: Boolean,
)

internal fun emptyLibraryPrompt(anyServiceConnected: Boolean): EmptyLibraryPrompt =
    if (anyServiceConnected) {
        EmptyLibraryPrompt(
            // Not "songs you download": in Stream only this tab lists every synced song.
            body = R.string.library_empty_body_connected,
            primaryLabel = R.string.library_empty_sync,
            connectFirst = false,
        )
    } else {
        EmptyLibraryPrompt(
            body = R.string.library_empty_body_not_connected,
            primaryLabel = R.string.library_empty_connect,
            connectFirst = true,
        )
    }

/**
 * What Library › Albums says with no album to list. Albums lists saved albums only (owner,
 * 2026-11-02), so it says how one gets there. In Download mode (fully offline) an album is listed
 * once all its songs are on the phone, which is the likelier reason it's empty there.
 */
internal fun albumsEmptyMessage(downloadMode: Boolean): String =
    if (downloadMode) {
        "Albums show here once every song is on your phone. Save an album and download it, or switch to Online to see them all."
    } else {
        "Albums you save show here, every song in order. Tap Save on any album, or sync your saved albums from YouTube Music."
    }
