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

/**
 * Drives the "Bluetooth codec" row on Audio & Quality and the screen it opens:
 * the controller's state (the connected headphones, what they are on right now,
 * how the last restore went) and the settings saved per headphones.
 *
 * Its own small ViewModel, like [HiResOutputViewModel]: nothing else on the
 * Audio & Quality screen needs the Bluetooth stack. Both the row and the screen
 * hold a lifecycle reference to the controller, so the current codec shows as soon as
 * Settings is opened, without the playback service having run.
 *
 * "Use current" and "Apply now" only make sense for the headphones that are
 * connected now, so they take no address: the connected one's, from
 * [BluetoothCodecUiState.device]. Editing and forgetting work on any saved
 * headphones, so they name one.
 */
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

    init {
        controller.start()
    }

    /**
     * Lets go of the A2DP proxy when the last of this screen and the row is gone. The playback
     * service starts and stops the same singleton controller,
     * so this relies on the controller retaining the proxy until the last owner stops.
     */
    override fun onCleared() {
        controller.stop()
    }

    fun setEnabled(enabled: Boolean) {
        viewModelScope.launch { controller.setEnabled(enabled) }
    }

    /** Saves what the connected headphones are on right now as their settings. Nothing when none is connected. */
    fun saveCurrent() {
        val address = state.value.device?.address ?: return
        viewModelScope.launch { controller.saveCurrent(address) }
    }

    /** Re-applies the connected headphones' saved settings now. Nothing when none is connected. */
    fun applyNow() {
        val address = state.value.device?.address ?: return
        viewModelScope.launch { controller.applyNow(address) }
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

    fun saveProfile(address: String, profile: BluetoothCodecProfile) {
        viewModelScope.launch { controller.saveProfile(address, profile) }
    }

    /**
     * Asks the controller to look at the Bluetooth stack again: after the
     * Bluetooth permission was granted, or on coming back from the system
     * settings. This does not take a new lifecycle reference.
     */
    fun refresh() {
        controller.refreshDevices()
    }

    /** True when Stash may talk to the Bluetooth stack: granted at install before Android 12, asked for since. */
    fun hasBluetoothPermission(context: Context): Boolean {
        val permission = requiredPermission ?: return true
        return ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED
    }
}
