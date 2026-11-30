package com.stash.feature.settings

import android.content.Context
import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.stash.core.data.prefs.CatalogueTagsPreference
import com.stash.data.download.backfill.TagLookupPass
import com.stash.data.download.files.OwedTagLookups
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

/** Drives the "Fill in missing tags from Apple's music catalogue" switch (Audio & Quality, Downloads). */
@HiltViewModel
class CatalogueTagsViewModel @Inject constructor(
    private val preference: CatalogueTagsPreference,
    private val owed: OwedTagLookups,
    @ApplicationContext private val context: Context,
) : ViewModel() {

    val enabled: StateFlow<Boolean> = preference.enabled
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), CatalogueTagsPreference.DEFAULT_ENABLED)

    fun setEnabled(value: Boolean) {
        viewModelScope.launch {
            preference.setEnabled(value)
            // Back on: the songs a busy sync left without their lookup are filled in now.
            if (value) {
                try {
                    TagLookupPass.scheduleIfOwed(context, owed)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w("CatalogueTags", "tag lookup pass not queued: ${e.message}")
                }
            }
        }
    }
}
