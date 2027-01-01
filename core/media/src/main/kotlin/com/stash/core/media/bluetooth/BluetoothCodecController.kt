package com.stash.core.media.bluetooth

import android.app.Activity
import android.bluetooth.BluetoothA2dp
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothProfile
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.SystemClock
import android.util.Log
import androidx.annotation.VisibleForTesting
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import com.stash.core.data.prefs.BluetoothCodecPreference
import com.stash.core.model.bluetooth.BluetoothCodecProfile
import dagger.hilt.android.qualifiers.ApplicationContext
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.resume

/** What the Bluetooth codec screen shows: the switch, the connected headphones, what they are on and what Stash keeps for them. */
data class BluetoothCodecUiState(
    val enabled: Boolean = false,
    val access: CodecAccessState = CodecAccessState.NO_DEVICE,
    val device: ConnectedCodecDevice? = null,
    val status: CodecStatusInfo? = null,
    val saved: BluetoothCodecProfile? = null,
    val busy: Boolean = false,
    /** Last restore outcome for the connected device, for the settings row. */
    val lastResult: RestoreResult? = null,
)

enum class RestoreResult { APPLIED, ALREADY_SET, NOT_APPLICABLE, FAILED_NO_ASSOCIATION, FAILED }

/** Service startup and A2DP connections restore once. Settings and codec changes only read status. */
@Singleton
class BluetoothCodecController @VisibleForTesting internal constructor(
    @ApplicationContext private val context: Context,
    private val preference: BluetoothCodecPreference,
    private val access: BluetoothCodecAccess,
    private val association: CompanionDeviceAssociation,
    private val scope: CoroutineScope,
    /** Where the (blocking) calls into the Bluetooth stack run from coroutines; never the main thread. */
    private val accessDispatcher: CoroutineDispatcher = Dispatchers.Default,
    private val settleMs: Long = SETTLE_MS,
    private val statusTimeoutMs: Long = STATUS_TIMEOUT_MS,
    private val statusPollMs: Long = STATUS_POLL_MS,
    private val verifyPollMs: Long = VERIFY_POLL_MS,
    private val verifyTimeoutMs: Long = VERIFY_TIMEOUT_MS,
    private val sdk: Int = Build.VERSION.SDK_INT,
    /** Monotonic milliseconds; a fake in tests. */
    private val clock: () -> Long = SystemClock::elapsedRealtime,
) {
    @Inject
    constructor(
        @ApplicationContext context: Context,
        preference: BluetoothCodecPreference,
        access: BluetoothCodecAccess,
        association: CompanionDeviceAssociation,
    ) : this(
        context, preference, access, association,
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate),
    )

    private data class Internal(
        val access: CodecAccessState = CodecAccessState.NO_DEVICE,
        val device: ConnectedCodecDevice? = null,
        val status: CodecStatusInfo? = null,
        val busy: Boolean = false,
        val lastResult: RestoreResult? = null,
    )

    private val internal = MutableStateFlow(Internal())

    val state: StateFlow<BluetoothCodecUiState> =
        combine(preference.enabled, preference.devices, internal) { enabled, devices, current ->
            val saved = current.device?.let { devices.savedFor(it.address) }
            BluetoothCodecUiState(
                enabled = enabled,
                access = current.access,
                device = current.device,
                status = current.status,
                saved = saved,
                busy = current.busy,
                lastResult = current.lastResult?.stillTrueFor(saved, current.status?.current),
            )
        }.stateIn(scope, SharingStarted.Eagerly, BluetoothCodecUiState())

    /** How many callers of [start] have not called [stop]: the proxy and the receiver belong to the first and the last. */
    private val startCount = AtomicInteger(0)

    @Volatile private var receiver: BroadcastReceiver? = null

    /** The restore a reconnect started; a reconnect during a restore cancels and replaces it. */
    @Volatile private var reconnectJob: Job? = null

    /**
     * What [reconnectJob] is for: the uppercase addresses that connected since the last restore ended, or
     * [WHATEVER_IS_IN_USE]. A second device connecting (a car, a speaker) is no reconnect of the headphones in
     * use, whose codec may be the listener's own choice since; nor does it end a restore they are waiting for.
     */
    private val reconnected = mutableSetOf<String>()

    /** The switch, as last heard; null before. The receiver outlives the last [stop] while it is on (see [start]). */
    private var switchedOn: Boolean? = null

    /** Whether every connection has been heard of since the service's first start in this process, or the switch. */
    private var followed = false

    private var refreshJob: Job? = null
    private val restoreLock = Mutex()

    /** The last codec change sent, until the headphones it went to disconnect: whose, and when ([clock] time). */
    private var lastWrite: Pair<String, Long>? = null

    /**
     * How many times in a row each pair of headphones dropped the connection right after a codec change, by
     * uppercase address. At [MAX_DROPS] Stash leaves their codec alone until the listener saves it again or
     * Stash restarts: otherwise each reconnect would send the change that drops them, over and over.
     */
    private val dropsAfterWrite = mutableMapOf<String, Int>()

    private val connectionReceiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, intent: Intent) {
            if (intent.action == ACTION_CODEC_CONFIG_CHANGED) {
                refreshDevices()
                return
            }
            if (intent.action != BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED) return
            val address = IntentCompat.getParcelableExtra(intent, BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)?.address
            when (intent.getIntExtra(BluetoothProfile.EXTRA_STATE, -1)) {
                BluetoothProfile.STATE_CONNECTED -> onBluetoothAudioDeviceConnected(address)
                BluetoothProfile.STATE_DISCONNECTED -> onBluetoothAudioDeviceDisconnected(address)
            }
        }
    }

    init {
        scope.launch {
            preference.enabled.collect { enabled ->
                // Switched on just now: it is for connections from here on, not for the headphones in use.
                if (enabled && switchedOn == false) followed = true
                switchedOn = enabled
                if (!enabled && startCount.get() == 0) unfollow()
            }
        }
    }

    /**
     * Service and settings share a receiver. Opening settings must not reapply a saved codec.
     *
     * The service ([restore]) comes and goes while the same headphones stay connected: a pause of five minutes
     * stops it. Only its first start in a process restores for headphones that may have been there for long.
     * After that the receiver has stayed, so without a new connection the codec they are on is left alone: it
     * may be the listener's own choice.
     */
    fun start(restore: Boolean = false) {
        startCount.incrementAndGet()
        registerConnectionReceiver()
        when {
            !restore -> refreshDevices()
            !followed || receiver == null -> {
                followed = true
                onBluetoothAudioDeviceConnected()
            }
            reconnected.isNotEmpty() -> launchRestore()
            else -> refreshDevices()
        }
    }

    /** Rechecks Bluetooth after a permission change without acquiring another lifecycle reference. */
    fun refreshDevices() {
        if (startCount.get() == 0) return
        refreshJob?.cancel()
        refreshJob = scope.launch {
            if (preference.enabled.first()) refresh()
        }
    }

    /**
     * The counterpart of [start]: the proxy is released only when the last caller stops (the counter never
     * goes below zero, so a stop without a start is simply ignored). While the switch is on the receiver
     * stays and only notes who connects, for the next [start].
     */
    fun stop() {
        if (!releaseStart()) return
        reconnectJob?.cancel() // what it was for stays in [reconnected]
        reconnectJob = null
        refreshJob?.cancel()
        refreshJob = null
        access.release()
        internal.update { Internal() }
        if (switchedOn == false) unfollow()
    }

    /** The switch is off and nobody runs the feature: nothing is listened for or remembered. */
    private fun unfollow() {
        unregisterConnectionReceiver()
        followed = false
        reconnected.clear()
        lastWrite = null
        dropsAfterWrite.clear()
    }

    /** True when this call took the count back to zero: the last one out. */
    private fun releaseStart(): Boolean {
        while (true) {
            val n = startCount.get()
            if (n == 0) return false
            if (startCount.compareAndSet(n, n - 1)) return n == 1
        }
    }

    /**
     * A2DP broadcasts are the sole reconnect trigger. [address] is what connected; null (the service starting)
     * stands for whichever headphones are in use.
     */
    fun onBluetoothAudioDeviceConnected(address: String? = null) {
        reconnected += address?.uppercase() ?: WHATEVER_IS_IN_USE
        if (startCount.get() > 0) launchRestore() // otherwise nobody is running the feature: it waits for [start]
    }

    private fun launchRestore() {
        reconnectJob?.cancel()
        reconnectJob = scope.launch {
            restoreAfterReconnect()
            reconnected.clear()
        }
    }

    /** The headphones at [address] left; see [dropsAfterWrite] for what is counted. */
    fun onBluetoothAudioDeviceDisconnected(address: String?) {
        if (address != null) reconnected -= address.uppercase()
        if (internal.value.device?.address.isAddress(address)) reconnected -= WHATEVER_IS_IN_USE
        if (reconnected.isEmpty()) cancelRestore()
        lastWrite?.let { (written, at) ->
            if (written.isAddress(address)) {
                val key = written.uppercase()
                if (clock() - at <= DROP_AFTER_WRITE_MS) dropsAfterWrite[key] = (dropsAfterWrite[key] ?: 0) + 1
                else dropsAfterWrite.remove(key)
                lastWrite = null
            }
        }
        refreshDevices()
    }

    private fun cancelRestore() {
        reconnectJob?.cancel()
        reconnectJob = null
        reconnected.clear()
    }

    suspend fun setEnabled(enabled: Boolean) {
        preference.setEnabled(enabled)
    }

    /** Saves what the device is on right now as its settings. Nothing to save when the stack has no status yet. */
    suspend fun saveCurrent(address: String) {
        if (!preference.enabled.first()) return
        cancelRestore()
        val device = viaAccess { access.activeDevice() } ?: return
        if (!device.address.isAddress(address)) return
        publishDevice(device)
        val status = try {
            viaAccess { access.codecStatus(address) }
        } catch (e: CodecAccessException) {
            internal.update { it.copy(access = e.state) }
            return
        }
        if (status == null) return
        preference.save(address, status.current.copy(deviceName = device.name))
        dropsAfterWrite.remove(address.uppercase())
        internal.update { it.copy(status = status, access = access.state, lastResult = null) }
        checkAssociation(address)
    }

    suspend fun forget(address: String) {
        if (internal.value.device?.address.isAddress(address)) cancelRestore()
        preference.forget(address)
        viaAccess { association.forget(address) }
        internal.update {
            if (it.device?.address.isAddress(address)) it.copy(lastResult = null, access = access.state) else it
        }
    }

    /** Starts the system confirmation; true once an association exists. Then applies the saved settings again. */
    suspend fun requestAssociation(activity: Activity): Boolean {
        val device = internal.value.device ?: viaAccess { access.activeDevice() } ?: return false
        val address = device.address
        val associated = viaAccess { association.hasAssociation(address) } || askForAssociation(activity, device)
        if (!associated || !preference.enabled.first()) return false
        access.onAssociationGranted()
        refresh()
        // The user asked for this because the restore was refused: finish it now.
        if (preference.enabled.first()) {
            preference.devices.first().savedFor(address)?.let { restore(address, it, statusTimeoutMs) }
        }
        return true
    }

    /** The system confirmation, with the screen told to wait; true once an association exists. */
    private suspend fun askForAssociation(activity: Activity, device: ConnectedCodecDevice): Boolean {
        internal.update { it.copy(busy = true) }
        return try {
            suspendCancellableCoroutine { continuation ->
                association.requestAssociation(activity, device.address, device.name) { ok ->
                    if (continuation.isActive) continuation.resume(ok)
                }
            }
        } finally {
            internal.update { it.copy(busy = false) }
        }
    }

    // ---- the restore itself ----

    private suspend fun restoreAfterReconnect() {
        // The stack is still negotiating: the status, and what the headphones accept, settle shortly.
        delay(settleMs)
        if (!preference.enabled.first()) return
        restoreConnected(statusTimeoutMs)
    }

    /** Finds the active headphones and their saved settings, and restores; the outcome becomes [BluetoothCodecUiState.lastResult]. */
    private suspend fun restoreConnected(statusTimeoutMs: Long): RestoreResult? {
        val device = viaAccess { access.activeDevice() }
        if (device == null) {
            sampleAccess()
            internal.update { it.copy(device = null, status = null) }
            return null
        }
        val saved = preference.devices.first().savedFor(device.address)
        publishDevice(device)
        val justConnected = WHATEVER_IS_IN_USE in reconnected || device.address.uppercase() in reconnected
        if (saved == null || !justConnected) {
            refresh()
            return null
        }
        return restore(device.address, saved, statusTimeoutMs)
    }

    private suspend fun restore(
        address: String,
        saved: BluetoothCodecProfile,
        statusTimeoutMs: Long,
    ): RestoreResult? =
        restoreLock.withLock {
            internal.update { it.copy(busy = true) }
            try {
                val status = awaitStatus(address, statusTimeoutMs) ?: return@withLock null
                if (status.selectable.none(saved::sameCodecAs)) return@withLock finish(RestoreResult.NOT_APPLICABLE)
                if (saved.matches(status.current)) return@withLock finish(RestoreResult.ALREADY_SET)
                if (!checkAssociation(address)) return@withLock RestoreResult.FAILED_NO_ASSOCIATION
                if (!preference.enabled.first() || preference.devices.first().savedFor(address) != saved) return@withLock null
                if ((dropsAfterWrite[address.uppercase()] ?: 0) >= MAX_DROPS) {
                    Log.w(TAG, "these headphones disconnect when their codec changes: left as they are")
                    return@withLock finish(RestoreResult.FAILED)
                }
                lastWrite = address to clock()
                try {
                    viaAccess { access.setCodecPreference(address, saved) }
                    Log.i(TAG, "codec preference sent: ${saved.describe()}")
                    if (verifyProfile(address, saved)) finish(RestoreResult.APPLIED) else {
                        Log.w(TAG, "codec not confirmed: requested=${saved.describe()}, reported=${internal.value.status?.current?.describe()}")
                        finish(RestoreResult.FAILED)
                    }
                } catch (e: CodecAccessException) {
                    Log.w(TAG, "codec request rejected: ${e.state} (${e.cause?.javaClass?.simpleName ?: e.javaClass.simpleName})")
                    refused(e)
                }
            } finally {
                internal.update { it.copy(busy = false) }
            }
        }

    private suspend fun verifyProfile(address: String, profile: BluetoothCodecProfile): Boolean =
        withTimeoutOrNull(verifyTimeoutMs) {
            while (readStatus(address)?.current?.let(profile::matches) != true) delay(verifyPollMs)
            true
        } == true

    /** Reads the status until the stack has one, or null when it does not within [timeoutMs] or refuses. */
    private suspend fun awaitStatus(address: String, timeoutMs: Long): CodecStatusInfo? = try {
        withTimeoutOrNull(timeoutMs) {
            var status = readStatus(address)
            while (status == null) {
                delay(statusPollMs)
                status = readStatus(address)
            }
            status
        }
    } catch (e: CodecAccessException) {
        refused(e)
        null
    }

    /** One status read, published for the screen; throws when the stack refuses it. */
    private suspend fun readStatus(address: String): CodecStatusInfo? =
        viaAccess { access.codecStatus(address) }.also { status ->
            internal.update { it.copy(status = status ?: it.status, access = access.state) }
        }

    // Android 14+ writes are one-way: a missing association may never throw back to Stash.
    private suspend fun checkAssociation(address: String): Boolean {
        if (sdk < 34 || viaAccess { association.hasAssociation(address) }) return true
        internal.update { it.copy(access = CodecAccessState.NEEDS_ASSOCIATION, lastResult = RestoreResult.FAILED_NO_ASSOCIATION) }
        return false
    }

    private fun finish(result: RestoreResult, state: CodecAccessState = access.state): RestoreResult {
        internal.update { it.copy(lastResult = result, access = state) }
        return result
    }

    private fun refused(e: CodecAccessException): RestoreResult = finish(
        if (e.state == CodecAccessState.NEEDS_ASSOCIATION) RestoreResult.FAILED_NO_ASSOCIATION else RestoreResult.FAILED,
        e.state,
    )

    // ---- the screen ----

    /** Reads the connected headphones and what they are on, so the screen shows it without waiting for a reconnect. */
    private suspend fun refresh() {
        val device = viaAccess { access.activeDevice() }
        if (device != null && access.state == CodecAccessState.NEEDS_ASSOCIATION && viaAccess { association.hasAssociation(device.address) }) {
            access.onAssociationGranted()
        }
        internal.update {
            it.copy(
                device = device,
                lastResult = if (device?.address.isAddress(it.device?.address)) it.lastResult else null,
                status = if (device?.address.isAddress(it.device?.address)) it.status else null,
                access = access.state,
            )
        }
        if (device == null) return
        try {
            withTimeoutOrNull(statusTimeoutMs) {
                while (readStatus(device.address) == null) delay(statusPollMs)
            }
            if (preference.devices.first().savedFor(device.address) != null && access.state == CodecAccessState.READY) {
                checkAssociation(device.address)
            }
        } catch (e: CodecAccessException) {
            internal.update { it.copy(access = e.state) }
        }
    }

    private fun publishDevice(device: ConnectedCodecDevice) {
        internal.update {
            if (device.address.isAddress(it.device?.address)) it.copy(device = device)
            else it.copy(device = device, status = null, lastResult = null, access = access.state)
        }
    }

    private fun sampleAccess() {
        internal.update { it.copy(access = access.state) }
    }

    private suspend fun <T> viaAccess(block: () -> T): T = withContext(accessDispatcher) { block() }

    private fun registerConnectionReceiver() {
        if (receiver != null) return
        try {
            // The broadcast is sent by the Bluetooth stack to whoever is allowed to hear it (BLUETOOTH_CONNECT
            // on Android 12+), so it is not a broadcast only Stash may register for.
            ContextCompat.registerReceiver(
                context,
                connectionReceiver,
                IntentFilter(BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED).apply { addAction(ACTION_CODEC_CONFIG_CHANGED) },
                ContextCompat.RECEIVER_EXPORTED,
            )
            receiver = connectionReceiver
        } catch (t: Throwable) {
            Log.w(TAG, "cannot follow A2DP connections", t)
        }
    }

    private fun unregisterConnectionReceiver() {
        val registered = receiver ?: return
        receiver = null
        try {
            context.unregisterReceiver(registered)
        } catch (t: Throwable) {
            Log.w(TAG, "unregistering the A2DP receiver failed", t)
        }
    }

    companion object {
        private const val TAG = "BluetoothCodec"
        private const val ACTION_CODEC_CONFIG_CHANGED = "android.bluetooth.a2dp.profile.action.CODEC_CONFIG_CHANGED"

        /** Stands for an address in [reconnected] when the service starts: the headphones in use, whichever they are. */
        private const val WHATEVER_IS_IN_USE = ""

        /** How long a reconnect is left alone before its status is read: the stack is still negotiating. */
        internal const val SETTLE_MS = 1_500L

        /** How long the status may be missing after a connect before the restore gives up, and how often it is asked for. */
        internal const val STATUS_TIMEOUT_MS = 5_000L
        internal const val STATUS_POLL_MS = 250L

        /**
         * Applying is asynchronous: the status is read back this often, this long, before the apply counts as
         * failed. Nothing waits for it, so a phone that takes a few seconds to switch codecs gets them.
         */
        internal const val VERIFY_POLL_MS = 100L
        internal const val VERIFY_TIMEOUT_MS = 5_000L

        /** A disconnect this soon after a codec change is put down to it, and how many in a row are enough. */
        internal const val DROP_AFTER_WRITE_MS = 5_000L
        internal const val MAX_DROPS = 2

        /**
         * This outcome, held against what the headphones are on now: a change that was confirmed late did work,
         * and "applied" is over once the listener picks another codec.
         */
        private fun RestoreResult.stillTrueFor(saved: BluetoothCodecProfile?, current: BluetoothCodecProfile?): RestoreResult? {
            if (saved == null || current == null) return this
            val matches = saved.matches(current)
            return when (this) {
                RestoreResult.FAILED -> if (matches) RestoreResult.ALREADY_SET else this
                RestoreResult.APPLIED, RestoreResult.ALREADY_SET -> takeIf { matches }
                RestoreResult.NOT_APPLICABLE, RestoreResult.FAILED_NO_ASSOCIATION -> this
            }
        }

        private fun String?.isAddress(address: String?): Boolean = this != null && address != null && equals(address, ignoreCase = true)

        private fun Map<String, BluetoothCodecProfile>.savedFor(address: String): BluetoothCodecProfile? =
            entries.firstOrNull { it.key.equals(address, ignoreCase = true) }?.value
    }
}
