package com.stash.feature.library.share

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.stash.core.data.playlistfile.PlaylistFileExport
import com.stash.core.data.playlistfile.PlaylistFileExportResult
import com.stash.core.data.playlistfile.PlaylistTextExport
import com.stash.data.ytmusic.YouTubeMusicPlaylistExport
import com.stash.feature.library.R
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

/** The share sheet's "Save as text file" (issue #1111). [message]: what the last save did; [isError] when it failed. */
data class PlaylistExportUiState(val working: Boolean = false, val message: String? = null, val isError: Boolean = false)

@HiltViewModel
class PlaylistExportViewModel @Inject constructor(
    private val export: PlaylistFileExport,
    private val youTube: YouTubeMusicPlaylistExport,
    private val youTubeExports: PlaylistYouTubeExports,
    @param:ApplicationContext private val context: Context,
) : ViewModel() {
    private val _state = MutableStateFlow(PlaylistExportUiState())
    val state: StateFlow<PlaylistExportUiState> = _state

    /** Stash holds a YouTube sign-in ([checkYouTube]). */
    private val signedIn = MutableStateFlow(false)

    /** Playlist [playlistId]'s export to YouTube Music: under way, how it ended, or only whether one can be offered. */
    fun youTubeState(playlistId: Long): Flow<YouTubeExportUiState> =
        combine(signedIn, youTubeExports.of(playlistId)) { on, run ->
            // One that ended for want of a sign-in says nothing any more once there is one.
            if (run == null || (on && !run.available)) YouTubeExportUiState(available = on) else run
        }

    /** Looks once whether YouTube Music export can be offered (a YouTube sign-in in Stash). */
    fun checkYouTube() {
        viewModelScope.launch {
            signedIn.value = try {
                youTube.canExport()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                false
            }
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
                is PlaylistFileExportResult.Saved -> PlaylistExportUiState(
                    message = context.resources.getQuantityString(R.plurals.playlist_export_saved, r.songs, r.songs),
                )
                PlaylistFileExportResult.Empty -> PlaylistExportUiState(
                    message = context.getString(R.string.playlist_export_empty),
                    isError = true,
                )
                PlaylistFileExportResult.Failed -> PlaylistExportUiState(
                    message = context.getString(R.string.playlist_export_failed),
                    isError = true,
                )
            }
        }
    }

    /** Makes playlist [playlistId] a private playlist named [playlistName] on YouTube Music ([PlaylistYouTubeExports]). */
    fun addToYouTubeMusic(playlistId: Long, playlistName: String) = youTubeExports.start(playlistId, playlistName)
}
