package com.stash.feature.nowplaying.radio

import com.stash.core.media.radio.RadioPick
import com.stash.data.ytmusic.model.ArtistSummary
import com.stash.data.ytmusic.model.SearchAllResults
import com.stash.data.ytmusic.model.SearchResultSection
import com.stash.data.ytmusic.model.TopResultItem
import com.stash.data.ytmusic.model.TrackSummary

/** The most songs and artists an online search offers in the add picker. */
internal const val SEARCH_SONGS = 12
internal const val SEARCH_ARTISTS = 6

/** What the Search tab's songs search returned, as picks a station can start from. Rows without a title, artist or id are left out. */
internal fun List<TrackSummary>.toSongPicks(): List<RadioPick.Song> =
    asSequence()
        .filter { it.videoId.isNotBlank() && it.title.isNotBlank() && it.artist.isNotBlank() }
        .map { RadioPick.Song(it.title, it.artist, it.videoId, it.thumbnailUrl) }
        .distinctBy { it.key }
        .take(SEARCH_SONGS)
        .toList()

/** The artists a search answered with (its top result when that is an artist, then its Artists shelf), as picks. */
internal fun SearchAllResults.toArtistPicks(): List<RadioPick.Artist> {
    val found = ArrayList<ArtistSummary>()
    for (section in sections) when (section) {
        is SearchResultSection.Top -> (section.item as? TopResultItem.ArtistTop)?.let { found += it.artist }
        is SearchResultSection.Artists -> found += section.artists
        else -> Unit
    }
    return found.asSequence()
        .filter { it.name.isNotBlank() }
        .map { RadioPick.Artist(it.name, it.id.takeIf { id -> id.isNotBlank() }, it.avatarUrl) }
        .distinctBy { it.key }
        .take(SEARCH_ARTISTS)
        .toList()
}
