package com.stash.app.navigation

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.stash.core.data.discovery.HomeDiscoveryRepository
import com.stash.core.data.prefs.HomeDiscoveryPreference
import com.stash.core.media.streaming.ConnectivityMonitor
import com.stash.core.model.discovery.QobuzDiscoveryStatus
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.stateIn
import javax.inject.Inject

/** The "No internet connection" bar above the tab bar, on every tab. */
@HiltViewModel
class QobuzStatusViewModel @Inject constructor(
    homeDiscoveryRepository: HomeDiscoveryRepository,
    homeDiscoveryPreference: HomeDiscoveryPreference,
    connectivityMonitor: ConnectivityMonitor,
) : ViewModel() {
    val bannerStatus: StateFlow<QobuzDiscoveryStatus> =
        noInternetBar(homeDiscoveryRepository, homeDiscoveryPreference.enabled, connectivityMonitor.connectedChanges())
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), QobuzDiscoveryStatus.OK)
}

/**
 * The bar shows after Home's rows failed to load for want of internet, for as long as the phone is offline. It goes as soon
 * as [connected] says the phone is back online, on whichever tab, and [repository] is told, so Home loads the rows it
 * missed. (It used to wait for Home's next load, so it stayed on the other tabs until Home was opened.)
 */
internal fun noInternetBar(
    repository: HomeDiscoveryRepository,
    enabled: Flow<Boolean>,
    connected: Flow<Boolean>,
): Flow<QobuzDiscoveryStatus> = combine(
    repository.status,
    enabled,
    connected.onEach { if (it) repository.connectionBack() },
) { status, isEnabled, isConnected ->
    if (isEnabled && !isConnected) status else QobuzDiscoveryStatus.OK
}
