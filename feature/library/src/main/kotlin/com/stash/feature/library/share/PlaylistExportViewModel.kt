package com.stash.feature.library.share

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.stash.core.common.extensions.pluralize
import com.stash.core.data.playlistfile.PlaylistFileExport
import com.stash.core.data.playlistfile.PlaylistFileExportResult
import com.stash.core.data.playlistfile.PlaylistTextExport
import com.stash.core.data.repository.MusicRepository
import com.stash.data.ytmusic.YouTubeExportSong
import com.stash.data.ytmusic.YouTubeMusicExportResult
import com.stash.data.ytmusic.YouTubeMusicPlaylistExport
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** The share sheet's "Save as text file" (issue #1111). [message]: what the last save did; [isError] when it failed. */
data class PlaylistExportUiState(val working: Boolean = false, val message: String? = null, val isError: Boolean = false)

/**
 * The share sheet's "Add to YouTube Music" (issue #1111). [available]: Stash holds a YouTube sign-in. While [working], [done]
 * of [total] songs have been looked up. [playlistUrl]: the playlist made, to open. [notFound]: songs with no match, as
 * "Artist - Title".
 */
data class YouTubeExportUiState(
    val available: Boolean = false,
    val working: Boolean = false,
    val done: Int = 0,
    val total: Int = 0,
    val message: String? = null,
    val isError: Boolean = false,
    val playlistUrl: String? = null,
    val notFound: List<String> = emptyList(),
)

@HiltViewModel
class PlaylistExportViewModel @Inject constructor(
    private val export: PlaylistFileExport,
    private val youTube: YouTubeMusicPlaylistExport,
    private val musicRepository: MusicRepository,
) : ViewModel() {
    private val _state = MutableStateFlow(PlaylistExportUiState())
    val state: StateFlow<PlaylistExportUiState> = _state

    private val _youTube = MutableStateFlow(YouTubeExportUiState())
    val youTubeState: StateFlow<YouTubeExportUiState> = _youTube

    /** Looks once whether YouTube Music export can be offered (a YouTube sign-in in Stash). */
    fun checkYouTube() {
        viewModelScope.launch {
            val on = try {
                youTube.canExport()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                false
            }
            _youTube.update { it.copy(available = on) }
        }
    }

    /** The name the file picker offers for playlist [playlistName]. */
    fun fileName(playlistName: String): String = PlaylistTextExport.fileName(playlistName)

    /** Writes playlist [playlistId] into [uri], the document the picker made; null [uri]: the picker was closed. */
    fun save(playlistId: Long, uri: String?) {
        if (uri == null || _state.value.working) return
        _state.value = PlaylistExportUiState(working = true)
        viewModelScope.launch {
            _state.value = when (val r = export.writeText(playlistId, uri)) {
                is PlaylistFileExportResult.Saved -> PlaylistExportUiState(message = "Saved ${pluralize(r.songs, "song")}.")
                PlaylistFileExportResult.Empty -> PlaylistExportUiState(message = "This playlist has no songs to save.", isError = true)
                PlaylistFileExportResult.Failed -> PlaylistExportUiState(message = "Couldn't save the file.", isError = true)
            }
        }
    }

    /** Makes playlist [playlistId] a private playlist named [playlistName] on YouTube Music. */
    fun addToYouTubeMusic(playlistId: Long, playlistName: String) {
        if (_youTube.value.working) return
        _youTube.value = YouTubeExportUiState(available = true, working = true)
        viewModelScope.launch {
            val result = try {
                val songs = musicRepository.getSongsByPlaylist(playlistId).first()
                    .map { YouTubeExportSong(it.artist, it.title, it.youtubeId, it.explicit) }
                if (songs.isEmpty()) null
                else youTube.export(playlistName, songs) { done, total -> _youTube.update { it.copy(done = done, total = total) } }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                YouTubeMusicExportResult.Failed
            }
            _youTube.value = stateFor(result)
        }
    }

    private fun stateFor(result: YouTubeMusicExportResult?): YouTubeExportUiState {
        val base = YouTubeExportUiState(available = true)
        return when (result) {
            null -> base.copy(message = "This playlist has no songs to add.", isError = true)
            is YouTubeMusicExportResult.Created -> {
                val refused = if (result.notAdded > 0) " YouTube Music didn't take ${pluralize(result.notAdded, "other song")}." else ""
                base.copy(
                    message = "Added ${pluralize(result.added, "song")} to a private playlist on YouTube Music.$refused",
                    playlistUrl = result.url,
                    notFound = result.notFound.map(::line),
                )
            }
            YouTubeMusicExportResult.NotSignedIn ->
                YouTubeExportUiState(message = "Sign in to YouTube in Stash's settings to add playlists there.", isError = true)
            is YouTubeMusicExportResult.NothingMatched -> base.copy(
                message = if (result.offline) "Couldn't reach YouTube Music. Check your connection and try again."
                else "None of these songs were found on YouTube Music, so no playlist was made.",
                isError = true,
                notFound = if (result.offline) emptyList() else result.notFound.map(::line),
            )
            YouTubeMusicExportResult.Failed ->
                base.copy(message = "YouTube Music didn't make the playlist. Try again later.", isError = true)
        }
    }

    private fun line(song: YouTubeExportSong) = if (song.artist.isBlank()) song.title else "${song.artist} - ${song.title}"
}
