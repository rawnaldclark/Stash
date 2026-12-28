package com.stash.core.data.prefs

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.stash.core.model.bluetooth.BluetoothCodecProfile
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import javax.inject.Inject
import javax.inject.Singleton

// A corrupt file (a crash mid-write) comes back as the defaults instead of throwing on every read.
private val Context.bluetoothCodecDataStore: DataStore<Preferences> by preferencesDataStore(
    name = "bluetooth_codec_preferences",
    corruptionHandler = ReplaceFileCorruptionHandler { emptyPreferences() },
)

/**
 * DataStore-backed [BluetoothCodecPreference]: the master switch (off by default) and the map of
 * device address to [BluetoothCodecProfile] as JSON under one string key.
 */
@Singleton
class BluetoothCodecPreferencesManager @Inject constructor(
    @ApplicationContext private val context: Context,
) : BluetoothCodecPreference {

    private val enabledKey = booleanPreferencesKey("enabled")
    private val devicesKey = stringPreferencesKey("devices")

    override val enabled: Flow<Boolean> = context.bluetoothCodecDataStore.data
        .map { prefs -> prefs[enabledKey] ?: false }

    override val devices: Flow<Map<String, BluetoothCodecProfile>> = context.bluetoothCodecDataStore.data
        .map { prefs -> decodeDevices(prefs[devicesKey]) }

    override suspend fun setEnabled(enabled: Boolean) {
        context.bluetoothCodecDataStore.edit { prefs ->
            prefs[enabledKey] = enabled
        }
    }

    override suspend fun save(address: String, profile: BluetoothCodecProfile) {
        context.bluetoothCodecDataStore.edit { prefs ->
            val devices = decodeDevices(prefs[devicesKey]).withoutAddress(address)
            prefs[devicesKey] = encodeDevices(devices + (address.uppercase() to profile))
        }
    }

    override suspend fun forget(address: String) {
        context.bluetoothCodecDataStore.edit { prefs ->
            val devices = decodeDevices(prefs[devicesKey])
            val remaining = devices.withoutAddress(address)
            if (remaining != devices) prefs[devicesKey] = encodeDevices(remaining)
        }
    }

    companion object {
        /** Unknown fields (saved by a newer Stash) are ignored rather than losing every device's settings. */
        private val json = Json { ignoreUnknownKeys = true }
        private val devicesSerializer = MapSerializer(String.serializer(), BluetoothCodecProfile.serializer())

        internal fun encodeDevices(devices: Map<String, BluetoothCodecProfile>): String =
            json.encodeToString(devicesSerializer, devices)

        /** The stored map, or empty when nothing is stored or the text is not the map it should be. */
        internal fun decodeDevices(text: String?): Map<String, BluetoothCodecProfile> =
            if (text.isNullOrBlank()) {
                emptyMap()
            } else {
                runCatching { json.decodeFromString(devicesSerializer, text) }.getOrDefault(emptyMap())
            }

        /** The map without the entry for [address], whatever its case (keys are stored uppercase). */
        private fun Map<String, BluetoothCodecProfile>.withoutAddress(address: String): Map<String, BluetoothCodecProfile> =
            filterKeys { !it.equals(address, ignoreCase = true) }
    }
}
