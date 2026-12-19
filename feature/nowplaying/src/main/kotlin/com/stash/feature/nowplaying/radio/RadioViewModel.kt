package com.stash.feature.nowplaying.radio

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.stash.core.data.db.dao.TrackDao
import com.stash.core.data.prefs.StreamingPreference
import com.stash.core.data.repository.MusicRepository
import com.stash.core.data.social.LikeCoordinator
import com.stash.core.media.PlayerRepository
import com.stash.core.media.StreamRoutingResult
import com.stash.core.media.radio.InternetStation
import com.stash.core.media.radio.RadioFavourites
import com.stash.core.media.radio.RadioPick
import com.stash.core.media.radio.StationDirectory
import com.stash.core.media.radio.StationFilter
import com.stash.core.media.streaming.ConnectivityMonitor
import com.stash.core.model.MusicSource
import com.stash.core.model.Track
import com.stash.core.model.share.toSharedTrackWithArt
import com.stash.data.ytmusic.YTMusicApiClient
import com.stash.data.ytmusic.model.TrackSummary
import com.stash.feature.nowplaying.R
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.launch

// Radio Browser mixes genres with places and other free-form tags. Keep station count order
// within each group, with common formats first and all other returned tags still available.
private val commonFormats = setOf(
    "pop", "rock", "dance", "classical", "jazz", "electronic", "metal", "country", "hip hop", "hip-hop",
    "r&b", "oldies", "reggae", "indie", "alternative", "blues", "soul", "folk", "house", "techno", "ambient",
    "news", "sports", "talk",
)

internal sealed interface RadioSave {
    data object Liked : RadioSave
    data class Playlist(val id: Long) : RadioSave
    data class NewPlaylist(val name: String) : RadioSave
}

@HiltViewModel
class RadioViewModel @Inject constructor(
    private val music: MusicRepository,
    private val tracks: TrackDao,
    private val player: PlayerRepository,
    private val likes: LikeCoordinator,
    private val api: YTMusicApiClient,
    private val connectivity: ConnectivityMonitor,
    private val directory: StationDirectory,
    private val favouriteStore: RadioFavourites,
    private val streaming: StreamingPreference,
) : ViewModel() {
    private val _library = MutableStateFlow<RadioLibrary?>(null)
    internal val library = _library.asStateFlow()
    private val _messages = MutableSharedFlow<Int>(extraBufferCapacity = 1)
    internal val messages = _messages.asSharedFlow()
    internal val favourites = favouriteStore.stations.catch {
        _messages.emit(R.string.radio_favourites_failed)
        emit(emptyList())
    }
    internal val online = streaming.enabled
    internal val currentStation get() = player.currentStation
    private var loading: Job? = null
    private var tuning: Job? = null

    internal fun refresh() {
        loading?.cancel()
        loading = viewModelScope.launch { _library.value = radioLibrary(music, tracks) }
    }

    internal fun pick(pick: RadioPick) = player.requestRadio(pick)

    internal suspend fun search(text: String): RadioSearchState =
        if (!connectivity.isConnected()) RadioSearchState.Offline else searchRadioPicks(api, connectivity, text)

    internal suspend fun choices(filter: StationFilter) = quietly {
        if (!streaming.current()) return@quietly emptyList()
        val values = directory.choices(filter)
        if (filter == StationFilter.GENRE) values.sortedBy { it.lowercase() !in commonFormats } else values
    }

    internal suspend fun stations(filter: StationFilter, query: String) = quietly {
        if (streaming.current()) directory.search(filter, query) else emptyList()
    }

    internal fun setFavourite(station: InternetStation, favourite: Boolean) {
        viewModelScope.launch {
            quietly { favouriteStore.setFavourite(station, favourite) }
                ?: _messages.emit(R.string.radio_favourites_failed)
        }
    }

    internal fun tuneIn(station: InternetStation) {
        tuning?.cancel()
        tuning = viewModelScope.launch {
            val problem = when (quietly { player.tuneIn(station) }) {
                is StreamRoutingResult.Item -> return@launch
                StreamRoutingResult.NoConnectivity -> R.string.radio_offline
                StreamRoutingResult.CellularRefused -> R.string.radio_cellular
                StreamRoutingResult.DownloadMode -> com.stash.core.media.R.string.radio_failed_download_mode
                else -> R.string.radio_local_only
            }
            _messages.emit(problem)
        }
    }

    internal suspend fun findSong(text: String): List<Track>? = quietly {
        api.searchSongs(text).filter { it.videoId.isNotBlank() && it.title.isNotBlank() && it.artist.isNotBlank() }
            .distinctBy { it.videoId }.take(SEARCH_SONGS).map { it.recording() }
    }

    // Keep the actual selection while the picker is open. Never re-read the player after the song changes.
    internal fun save(song: Track, destination: RadioSave) {
        viewModelScope.launch {
            val message = quietly {
                // A match from Find song must keep its specific recording, even with a cover of the same name in the library.
                val id = if (song.id == 0L && !song.youtubeId.isNullOrBlank()) {
                    music.ensureExactTrackPersisted(song.toSharedTrackWithArt())
                } else music.ensureTrackPersisted(song)
                when (destination) {
                    RadioSave.Liked -> likes.setLiked(id, liked = true)
                    is RadioSave.Playlist -> music.addTrackToPlaylist(id, destination.id)
                    is RadioSave.NewPlaylist -> music.addTrackToPlaylist(id, music.createPlaylist(destination.name))
                }
                refresh()
                if (destination == RadioSave.Liked) R.string.radio_liked else R.string.radio_saved
            }
            _messages.emit(message ?: R.string.radio_save_failed)
        }
    }
}

private fun TrackSummary.recording() = Track(
    title = title, artist = artist, album = album.orEmpty(), youtubeId = videoId,
    durationMs = (durationSeconds * 1000).toLong(), albumArtUrl = thumbnailUrl,
    isrc = isrc, source = MusicSource.YOUTUBE, isStreamable = true,
)
