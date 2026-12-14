package com.stash.core.data.prefs

import com.stash.core.model.bluetooth.BluetoothCodecProfile
import kotlinx.coroutines.flow.Flow

/** Settings › Audio & Quality › Output › Bluetooth codec: the master switch and the settings kept per headphones. */
interface BluetoothCodecPreference {
    /** Master switch, off by default. */
    val enabled: Flow<Boolean>
    /** Saved settings per device address (uppercase MAC). */
    val devices: Flow<Map<String, BluetoothCodecProfile>>
    suspend fun setEnabled(enabled: Boolean)
    /** Keeps [profile] for the headphones at [address] (any case; stored uppercase), replacing what was kept. */
    suspend fun save(address: String, profile: BluetoothCodecProfile)
    /** Drops the settings kept for the headphones at [address]; nothing when there are none. */
    suspend fun forget(address: String)
}
