package com.stash.feature.settings

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.stash.core.data.prefs.CatalogueTagsPreference
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

/** Drives the "Fill in missing tags from Apple's music catalogue" switch (Audio & Quality, Downloads). */
@HiltViewModel
class CatalogueTagsViewModel @Inject constructor(
    private val preference: CatalogueTagsPreference,
) : ViewModel() {

    val enabled: StateFlow<Boolean> = preference.enabled
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), CatalogueTagsPreference.DEFAULT_ENABLED)

    fun setEnabled(value: Boolean) {
        viewModelScope.launch { preference.setEnabled(value) }
    }
}
