package com.stash.feature.library.share

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.stash.core.common.extensions.pluralize
import com.stash.core.data.playlistfile.PlaylistFileExport
import com.stash.core.data.playlistfile.PlaylistFileExportResult
import com.stash.core.data.playlistfile.PlaylistTextExport
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

/** The share sheet's "Save as text file" (issue #1111). [message]: what the last save did; [isError] when it failed. */
data class PlaylistExportUiState(val working: Boolean = false, val message: String? = null, val isError: Boolean = false)

@HiltViewModel
class PlaylistExportViewModel @Inject constructor(
    private val export: PlaylistFileExport,
) : ViewModel() {
    private val _state = MutableStateFlow(PlaylistExportUiState())
    val state: StateFlow<PlaylistExportUiState> = _state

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
}
