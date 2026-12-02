package com.stash.feature.settings.libraryhealth

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.stash.core.data.prefs.AlbumCoverStoragePreference
import com.stash.core.model.AlbumCoverStorageMode
import com.stash.data.download.files.CoverCleanupState
import com.stash.data.download.files.DownloadedCoverCleanupManager
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.stateIn
import javax.inject.Inject

/**
 * Library Health's "Delete stored cover copies" rows (#928 storage modes):
 * the cleanup run's live progress (a @Singleton manager, so the run
 * outlives this screen and the storage picker stays locked while it
 * works) and the current Album cover storage choice, which is what makes
 * the cleanup offerable at all — only "Read from audio files" sheds its
 * stored copies.
 */
@HiltViewModel
class CoverCleanupViewModel @Inject constructor(
    private val manager: DownloadedCoverCleanupManager,
    preference: AlbumCoverStoragePreference,
) : ViewModel() {

    val state: StateFlow<CoverCleanupState> = manager.state

    val mode: StateFlow<AlbumCoverStorageMode> = preference.mode.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = AlbumCoverStorageMode.PERMANENT,
    )

    fun startCleanup() = manager.start()
}
