package com.stash.feature.settings

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.stash.core.data.prefs.OwnFilesPreference
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

/** Backs "Play my own files first" on Audio & Quality. Kept separate from [SettingsViewModel]. */
@HiltViewModel
class OwnFilesSettingsViewModel @Inject constructor(private val preference: OwnFilesPreference) : ViewModel() {

    val playFirst: StateFlow<Boolean> = preference.playFirst
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000L), false)

    fun setPlayFirst(on: Boolean) {
        viewModelScope.launch { preference.setPlayFirst(on) }
    }
}
