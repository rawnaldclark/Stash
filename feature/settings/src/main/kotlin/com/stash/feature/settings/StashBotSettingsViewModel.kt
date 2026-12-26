package com.stash.feature.settings

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.stash.core.data.prefs.StashBotPreference
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

/**
 * Settings › Library & Storage › Stash Bot. It only turns off here: turning it on is a yes to what it sends, and the page that
 * says what that is asks for it (Stash Bot's own, which the switch opens).
 */
@HiltViewModel
class StashBotSettingsViewModel @Inject constructor(private val preference: StashBotPreference) : ViewModel() {
    val on: StateFlow<Boolean> = preference.enabled.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), false)

    fun turnOff() {
        viewModelScope.launch { preference.setEnabled(false) }
    }
}
