package com.stash.feature.settings

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.stash.core.data.prefs.BluetoothCodecPreference
import com.stash.core.media.bluetooth.BluetoothCodecController
import com.stash.core.media.bluetooth.BluetoothCodecUiState
import com.stash.core.model.bluetooth.BluetoothCodecProfile
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

@HiltViewModel
class BluetoothCodecViewModel @Inject constructor(
    private val controller: BluetoothCodecController,
    preference: BluetoothCodecPreference,
) : ViewModel() {

    val state: StateFlow<BluetoothCodecUiState> = controller.state

    /**
     * The settings saved per headphones, by address. The controller's state only
     * carries the connected headphones' ([BluetoothCodecUiState.saved]); the list
     * of every headphones Stash keeps settings for comes from the store itself.
     */
    val devices: StateFlow<Map<String, BluetoothCodecProfile>> = preference.devices
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyMap())

    /**
     * The permission to ask for at runtime, or null where there is none to ask:
     * on Android 11 and below `BLUETOOTH` is a normal permission Stash is granted
     * at install.
     */
    val requiredPermission: String? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) Manifest.permission.BLUETOOTH_CONNECT else null

    // Each settings owner holds one controller reference only while restore is enabled.
    private var started = false

    init {
        viewModelScope.launch {
            preference.enabled.collect { enabled ->
                if (enabled != started) {
                    if (enabled) controller.start() else controller.stop()
                    started = enabled
                }
            }
        }
    }

    override fun onCleared() {
        if (started) controller.stop()
    }

    fun setEnabled(enabled: Boolean) {
        viewModelScope.launch { controller.setEnabled(enabled) }
    }

    /** Saves what the connected headphones are on right now as their settings. Nothing when none is connected. */
    fun saveCurrent() {
        val address = state.value.device?.address ?: return
        viewModelScope.launch { controller.saveCurrent(address) }
    }

    fun forget(address: String) {
        viewModelScope.launch { controller.forget(address) }
    }

    /**
     * Starts the system confirmation (Android 14+); the controller's state then says whether it
     * worked. The confirmation is launched from an [Activity], so without one there is nothing to do.
     */
    fun requestAssociation(activity: Activity?) {
        if (activity == null) return
        viewModelScope.launch { controller.requestAssociation(activity) }
    }

    /**
     * Asks the controller to look at the Bluetooth stack again: after the
     * Bluetooth permission was granted, or on coming back from the system
     * settings. This does not take a new lifecycle reference.
     */
    fun refresh() {
        if (started) controller.refreshDevices()
    }

    /** True when Stash may talk to the Bluetooth stack: granted at install before Android 12, asked for since. */
    fun hasBluetoothPermission(context: Context): Boolean {
        val permission = requiredPermission ?: return true
        return ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED
    }
}
