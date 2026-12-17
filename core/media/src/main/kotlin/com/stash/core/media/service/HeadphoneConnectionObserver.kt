package com.stash.core.media.service

import android.content.Context
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import com.stash.core.data.prefs.HeadphonePreference
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/**
 * Monitors audio output routing to notify when headphones reconnect.
 *
 * Specifically:
 * - Ignores devices that were already connected when the observer started.
 * - Filters for genuine media headphones (Bluetooth A2DP, BLE headset, wired, USB headset or DAC).
 *   Wired headsets arrive here too, so no ACTION_HEADSET_PLUG receiver is needed.
 * - Debounces rapid multi-profile events into a single callback.
 * - Calls [onHeadphonesConnected] back only while the "Resume when headphones reconnect" setting is on.
 * - Tells [onBluetoothA2dpConnected] when a Bluetooth A2DP output connects, after the same debounce
 *   but whatever the resume setting says: the codec restore is its own feature.
 *
 * @param scope a main-thread scope (the service's): [onHeadphonesConnected] and
 *   [onBluetoothA2dpConnected] run in it, so the callback reads the player in the
 *   same main-thread moment as the setting.
 * @param onBluetoothA2dpConnected optional: an A2DP output that was not connected before has
 *   appeared. Before [onHeadphonesConnected] in the
 *   parameter list so a trailing lambda still is the resume callback.
 */
class HeadphoneConnectionObserver(
    context: Context,
    private val scope: CoroutineScope,
    private val headphonePreference: HeadphonePreference,
    private val onBluetoothA2dpConnected: (() -> Unit)? = null,
    private val onHeadphonesConnected: () -> Unit,
) {
    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
    private val mainHandler = Handler(Looper.getMainLooper())
    private val knownDeviceIds = mutableSetOf<Int>()
    private var debounceJob: Job? = null
    private var isStarted = false

    /**
     * An A2DP output is among the additions the running debounce has collected. A headset's profiles
     * land one by one and each restarts the debounce, so the fact is kept here until the callbacks
     * fire instead of being passed per event: a later non-A2DP profile would otherwise drop it.
     */
    private var pendingA2dp = false

    private val audioDeviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>?) {
            val newHeadphones = addedDevices?.filter {
                isHeadphone(it) && !knownDeviceIds.contains(it.id)
            }
            // Only sinks get this far (isHeadphone): so this is an A2DP output that was not connected before.
            val newA2dp = newHeadphones?.any { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP } == true
            addedDevices?.forEach { knownDeviceIds.add(it.id) }
            if (!newHeadphones.isNullOrEmpty()) {
                notifyHeadphonesConnected(newA2dp)
            }
        }

        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>?) {
            removedDevices?.forEach { knownDeviceIds.remove(it.id) }
        }
    }

    fun start() {
        if (isStarted) return
        isStarted = true

        // Snapshot existing devices so we only react to newly connected devices. Registering
        // reports every connected device as "added" straight away; this set makes that a no-op.
        audioManager?.getDevices(AudioManager.GET_DEVICES_OUTPUTS)?.forEach {
            knownDeviceIds.add(it.id)
        }

        audioManager?.registerAudioDeviceCallback(audioDeviceCallback, mainHandler)
    }

    fun release() {
        if (!isStarted) return
        isStarted = false

        debounceJob?.cancel()
        debounceJob = null
        pendingA2dp = false
        knownDeviceIds.clear()

        try {
            audioManager?.unregisterAudioDeviceCallback(audioDeviceCallback)
        } catch (_: Exception) {}
    }

    private fun notifyHeadphonesConnected(bluetoothA2dp: Boolean) {
        if (bluetoothA2dp) pendingA2dp = true
        debounceJob?.cancel()
        debounceJob = scope.launch {
            // Debounce multiple events (e.g. A2DP connection + route registration) into a single resume
            delay(DEBOUNCE_MS)
            val a2dp = pendingA2dp
            pendingA2dp = false
            // Before the setting is read (a suspend): the codec restore does not depend on it.
            if (a2dp) onBluetoothA2dpConnected?.invoke()
            if (headphonePreference.resumeOnReconnect.first()) {
                onHeadphonesConnected()
            }
        }
    }

    companion object {
        /** A Bluetooth headset's profiles (A2DP, SCO, LE) land as separate adds within this window. */
        internal const val DEBOUNCE_MS = 400L

        fun isHeadphone(device: AudioDeviceInfo): Boolean {
            if (!device.isSink) return false
            return when (device.type) {
                AudioDeviceInfo.TYPE_WIRED_HEADSET,
                AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
                AudioDeviceInfo.TYPE_USB_HEADSET,
                // A USB DAC dongle: unplugging one pauses (becoming noisy), so plugging it back resumes.
                AudioDeviceInfo.TYPE_USB_DEVICE,
                AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
                AudioDeviceInfo.TYPE_BLE_HEADSET -> true
                else -> false
            }
        }
    }
}
