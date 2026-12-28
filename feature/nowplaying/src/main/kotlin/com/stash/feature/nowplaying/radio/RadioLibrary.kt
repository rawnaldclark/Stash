package com.stash.feature.nowplaying.radio

import com.stash.core.data.db.dao.TrackDao
import com.stash.core.data.mapper.toDomain
import com.stash.core.data.recs.ArtistKey
import com.stash.core.data.repository.MusicRepository
import com.stash.core.media.radio.RadioPick
import com.stash.core.media.streaming.ConnectivityMonitor
import com.stash.core.model.Playlist
import com.stash.data.ytmusic.YTMusicApiClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first

/** The tab and the station builder offer the same starting points, even when one source is unavailable. */
internal data class RadioLibrary(
    val recent: List<RadioPick.Song>,
    val artists: List<RadioPick.Artist>,
    val sources: List<Playlist>,
    val artistKeys: Set<String>,
) {
    val playlists = sources.map { RadioPick.Playlist(it.id, it.name, it.artUrl) }
}

internal suspend fun radioLibrary(music: MusicRepository, trackDao: TrackDao): RadioLibrary {
    val recent = quietly { trackDao.getRecentlyPlayed(StartRadioViewModel.RECENT_SONGS).map { it.toDomain() } }.orEmpty()
        .filter { it.title.isNotBlank() && it.artist.isNotBlank() }
        .map { RadioPick.Song(it.title, it.artist, it.youtubeId, it.albumArtPath ?: it.albumArtUrl) }
        .distinctBy { it.key }
    val playlists = quietly { music.getAllPlaylists().first() }.orEmpty()
        .filter { it.isActive && !it.userHidden && it.trackCount > 0 }
    val artists = quietly { music.getAllArtists().first() }.orEmpty()
    return RadioLibrary(
        recent,
        artists.sortedByDescending { it.trackCount }.filter { it.artist.isNotBlank() }
            .map { RadioPick.Artist(it.artist, artUrl = it.artUrl) }
            .distinctBy { it.key }.take(StartRadioViewModel.ARTISTS),
        playlists,
        artists.map { ArtistKey.of(it.artist) }.toSet(),
    )
}

internal suspend fun searchRadioPicks(
    api: YTMusicApiClient,
    connectivity: ConnectivityMonitor,
    text: String,
): RadioSearchState = coroutineScope {
    val songs = async { quietly { api.searchSongs(text) } }
    val all = async { quietly { api.searchAll(text) } }
    val tracks = songs.await()
    val results = all.await()
    if (tracks == null && results == null) {
        if (connectivity.isConnected()) RadioSearchState.Failed else RadioSearchState.Offline
    } else {
        RadioSearchState.Results(tracks.orEmpty().toSongPicks(), results?.toArtistPicks().orEmpty())
    }
}

internal suspend inline fun <T> quietly(block: () -> T): T? = try {
    block()
} catch (e: CancellationException) {
    throw e
} catch (e: Exception) {
    null
}
