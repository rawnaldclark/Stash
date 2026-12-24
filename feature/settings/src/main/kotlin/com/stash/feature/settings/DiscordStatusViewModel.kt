package com.stash.feature.settings

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.stash.core.data.prefs.DiscordStatusLine
import com.stash.core.data.prefs.DiscordStatusOptions
import com.stash.core.data.prefs.DiscordStatusPreference
import com.stash.core.data.prefs.DiscordStatusVerb
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

/** Settings > Accounts & Sync > Discord, once connected: how the status reads. */
@HiltViewModel
class DiscordStatusViewModel @Inject constructor(
    private val preference: DiscordStatusPreference,
) : ViewModel() {

    val options: StateFlow<DiscordStatusOptions> =
        preference.options.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), DiscordStatusOptions())

    fun setVerb(value: DiscordStatusVerb) {
        viewModelScope.launch { preference.setVerb(value) }
    }

    fun setLine(value: DiscordStatusLine) {
        viewModelScope.launch { preference.setLine(value) }
    }

    fun setTitle(value: String) {
        viewModelScope.launch { preference.setTitle(value) }
    }
}
