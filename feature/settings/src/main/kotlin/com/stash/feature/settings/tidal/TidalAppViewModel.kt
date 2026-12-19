package com.stash.feature.settings.tidal

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.stash.core.data.repository.MusicRepository
import com.stash.core.media.tidal.TidalApp
import com.stash.core.media.tidal.TidalAppSetup
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

/** Settings › Audio & Quality › Play in your Tidal app: how far it is set up, and its switch. */
@HiltViewModel
class TidalAppViewModel @Inject constructor(
    private val tidal: TidalApp,
    music: MusicRepository,
) : ViewModel() {
    val setup: StateFlow<TidalAppSetup> = tidal.setup

    /** The listener's own covers, as the account screens' wall shows them. */
    val covers: StateFlow<List<String>> = music.getAllAlbums()
        .map { albums -> albums.mapNotNull { it.artPath?.takeIf(String::isNotBlank) ?: it.artUrl?.takeIf(String::isNotBlank) }.distinct().take(MAX_COVERS) }
        .catch { emit(emptyList()) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    fun refresh() = tidal.refresh()
    fun accessScreen() = tidal.accessScreen()
    fun setEnabled(enabled: Boolean) {
        viewModelScope.launch { tidal.setEnabled(enabled) }
    }

    private companion object {
        const val MAX_COVERS = 28
    }
}
