package com.stash.core.media.bluetooth

import android.app.Activity
import android.bluetooth.BluetoothA2dp
import android.bluetooth.BluetoothProfile
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.util.Log
import androidx.annotation.VisibleForTesting
import androidx.core.content.ContextCompat
import com.stash.core.data.prefs.BluetoothCodecPreference
import com.stash.core.model.bluetooth.BluetoothCodecProfile
import com.stash.core.model.bluetooth.BluetoothCodecTypes
import dagger.hilt.android.qualifiers.ApplicationContext
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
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
import kotlinx.coroutines.runBlocking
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

/**
 * Puts Bluetooth headphones back on the codec Stash keeps for them, and says how that is going.
 *
 * Two triggers share one check ([restore]): a reconnect waits for the stack to settle
 * ([SETTLE_MS]), reads the status (it can be missing for a moment after connecting, so it is
 * polled for up to [STATUS_TIMEOUT_MS]), and applies the saved settings when they differ; the
 * gate the output stage calls before a stream's first sample ([ensureBeforePlayback]) does the
 * same without the wait, bounded to [ENSURE_TIMEOUT_MS], so nothing plays in the wrong codec
 * and a normal start costs one status read. `setCodecConfigPreference` is asynchronous, so an
 * apply is verified by polling the status again ([VERIFY_POLL_MS], up to [VERIFY_TIMEOUT_MS]).
 *
 * Nothing happens while the master switch is off. A restore that failed, or was refused for
 * lack of a Companion Device Manager association, is remembered for the connection: the gate
 * does not retry it on every song, only after the next reconnect. Only one restore runs at a
 * time; a reconnect during one restarts it.
 *
 * Both the playback service and the settings screen start and stop this singleton, so
 * [start] and [stop] are reference-counted: see their docs.
 */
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
    private val ensureTimeoutMs: Long = ENSURE_TIMEOUT_MS,
) {
    @Inject
    constructor(
        @ApplicationContext context: Context,
        preference: BluetoothCodecPreference,
        access: BluetoothCodecAccess,
        association: CompanionDeviceAssociation,
    ) : this(
        context, preference, access, association,
        // Main: the service and the settings ViewModel call start()/stop()/onBluetoothAudioDeviceConnected()
        // from the main thread, and a reconnect restarts the running restore. The Bluetooth calls
        // themselves are made from [accessDispatcher]; the loops here are delays and status reads.
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate),
    )

    private data class Internal(
        val access: CodecAccessState = CodecAccessState.NO_DEVICE,
        val device: ConnectedCodecDevice? = null,
        val status: CodecStatusInfo? = null,
        val busy: Boolean = false,
        val lastResult: RestoreResult? = null,
        /** The headphones whose restore failed or was refused on this connection; the gate leaves them alone until they reconnect. */
        val latched: String? = null,
    )

    private val internal = MutableStateFlow(Internal())

    val state: StateFlow<BluetoothCodecUiState> =
        combine(preference.enabled, preference.devices, internal) { enabled, devices, current ->
            BluetoothCodecUiState(
                enabled = enabled,
                access = current.access,
                device = current.device,
                status = current.status,
                saved = current.device?.let { devices.savedFor(it.address) },
                busy = current.busy,
                lastResult = current.lastResult,
            )
        }.stateIn(scope, SharingStarted.Eagerly, BluetoothCodecUiState())

    /** How many callers of [start] have not called [stop]: the proxy and the receiver belong to the first and the last. */
    private val startCount = AtomicInteger(0)

    @Volatile private var receiver: BroadcastReceiver? = null

    /** The restore a reconnect started; a reconnect during a restore cancels and replaces it. */
    @Volatile private var reconnectJob: Job? = null

    /** Only one restore at a time, whoever started it (the reconnect trigger, the gate, the settings screen). */
    private val restoreLock = Mutex()

    private val connectionReceiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, intent: Intent) {
            if (intent.action == ACTION_CODEC_CONFIG_CHANGED) {
                scope.launch { refresh() }
                return
            }
            if (intent.action != BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED) return
            when (intent.getIntExtra(BluetoothProfile.EXTRA_STATE, -1)) {
                BluetoothProfile.STATE_CONNECTED -> onBluetoothAudioDeviceConnected()
                BluetoothProfile.STATE_DISCONNECTED -> {
                    reconnectJob?.cancel()
                    refreshDevices()
                }
            }
        }
    }

    /**
     * Starts following the connected headphones: acquires the A2DP proxy (lazily, through the first
     * call), registers for A2DP connection broadcasts and reads the current codec for the screen.
     *
     * Reference-counted, because the playback service and the settings screen both start and stop
     * this one singleton: the first call does the acquiring and registering, further calls only
     * refresh; each call needs its own [stop].
     */
    fun start() {
        if (startCount.incrementAndGet() == 1) registerConnectionReceiver()
        refreshDevices()
    }

    /** Rechecks Bluetooth after a permission change without acquiring another lifecycle reference. */
    fun refreshDevices() {
        if (startCount.get() == 0) return
        // A fresh look: the user may have granted the permission or the association since the last failure.
        internal.update { it.copy(latched = null) }
        scope.launch { refresh(waitForStatus = true) }
    }

    /**
     * Stops following the headphones. The counterpart of [start]: the proxy is released and the
     * receiver unregistered only when the last caller stops (the counter never goes below zero,
     * so a stop without a start is simply ignored).
     */
    fun stop() {
        if (!releaseStart()) return
        reconnectJob?.cancel()
        reconnectJob = null
        unregisterConnectionReceiver()
        access.release()
        internal.update { Internal() }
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
     * Trigger 1: a Bluetooth A2DP output just appeared (called on the main thread by the playback
     * service, from its audio-device observer, and by the A2DP connection broadcast). Restarts the
     * restore for the new connection: what had failed for the previous one is tried again.
     */
    fun onBluetoothAudioDeviceConnected() {
        if (startCount.get() == 0) return // nobody is running the feature (see [start])
        internal.update { it.copy(latched = null) }
        reconnectJob?.cancel()
        reconnectJob = scope.launch { restoreAfterReconnect() }
    }

    /**
     * Trigger 2: called on the playback thread before the first sample of a stream is written. Returns
     * once the active device is on its saved settings or it has given up (bounded wait, ~1.5 s).
     * Cheap (one status read) when nothing needs doing. Never throws.
     *
     * False when there is no device, the feature is off, nothing is saved for it or a failure is
     * latched for this connection; true when the headphones are on their saved settings, whether
     * they already were or were just put there.
     */
    fun ensureBeforePlayback(): Boolean = runBlocking {
        withTimeoutOrNull(ensureTimeoutMs) { ensureBeforePlaybackSuspending() } ?: false
    }

    /** [ensureBeforePlayback] without the blocking and the bound, for the callers that already have both. */
    internal suspend fun ensureBeforePlaybackSuspending(): Boolean {
        if (!preference.enabled.first()) return false
        val device = viaAccess { access.activeDevice() } ?: run {
            sampleAccess()
            return false
        }
        publishDevice(device)
        val saved = preference.devices.first().savedFor(device.address) ?: return false
        if (internal.value.latched.isAddress(device.address)) return false
        val outcome = restore(device.address, saved, statusTimeoutMs = ensureTimeoutMs, allowRenegotiation = false)
        return outcome == RestoreResult.APPLIED || outcome == RestoreResult.ALREADY_SET
    }

    suspend fun setEnabled(enabled: Boolean) {
        val was = preference.enabled.first()
        preference.setEnabled(enabled)
        // Switched on with headphones already connected: restore now rather than at the next song.
        if (enabled && !was) restoreConnected(statusTimeoutMs)
    }

    suspend fun saveProfile(address: String, profile: BluetoothCodecProfile) {
        preference.save(address, profile)
        // New settings for these headphones: whatever failed before is worth another try.
        unlatch(address)
    }

    /** Saves what the device is on right now as its settings. Nothing to save when the stack has no status yet. */
    suspend fun saveCurrent(address: String) {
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
        preference.save(address, status.current)
        internal.update { it.copy(status = status, access = access.state) }
    }

    suspend fun forget(address: String) {
        preference.forget(address)
        unlatch(address)
    }

    /** Re-applies the saved settings now, whatever happened before. [RestoreResult.FAILED] when nothing is saved. */
    suspend fun applyNow(address: String): RestoreResult {
        val saved = preference.devices.first().savedFor(address) ?: return RestoreResult.FAILED
        unlatch(address)
        return restore(address, saved, statusTimeoutMs) ?: RestoreResult.FAILED
    }

    /** Starts the system confirmation; true once an association exists. Then applies the saved settings again. */
    suspend fun requestAssociation(activity: Activity): Boolean {
        val device = internal.value.device ?: viaAccess { access.activeDevice() } ?: return false
        val address = device.address
        val associated = association.hasAssociation(address) || askForAssociation(activity, device)
        if (!associated) return false
        associationArrived(address)
        refresh(waitForStatus = true)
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
        if (!preference.enabled.first()) {
            refresh(waitForStatus = true)
            return
        }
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
        if (saved == null) {
            refresh(waitForStatus = true)
            return null
        }
        val outcome = restore(device.address, saved, statusTimeoutMs)
        if (outcome != null) internal.update { it.copy(lastResult = outcome) }
        return outcome
    }

    /**
     * The shared middle of every trigger, for the headphones at [address]: wait for the status (up to
     * [statusTimeoutMs]; null when it never came or was refused), then [RestoreResult.ALREADY_SET]
     * when it already matches, [RestoreResult.NOT_APPLICABLE] when the headphones no longer offer
     * the saved codec, otherwise apply and verify. A refusal or a failed verify is latched.
     */
    private suspend fun restore(
        address: String,
        saved: BluetoothCodecProfile,
        statusTimeoutMs: Long,
        allowRenegotiation: Boolean = true,
    ): RestoreResult? =
        restoreLock.withLock {
            internal.update { it.copy(busy = true) }
            try {
                val status = awaitStatus(address, statusTimeoutMs) ?: return@withLock null
                if (status.selectable.none(saved::sameCodecAs)) return@withLock finish(address, RestoreResult.NOT_APPLICABLE)
                if (saved.matches(status.current)) return@withLock finish(address, RestoreResult.ALREADY_SET)
                try {
                    viaAccess { access.setCodecPreference(address, saved) }
                    Log.i(TAG, "codec preference sent: ${saved.describe()}")
                    val applied = verifyProfile(address, saved) ||
                        (allowRenegotiation && retryLdacQualityChange(address, saved))
                    if (applied) finish(address, RestoreResult.APPLIED) else {
                        Log.w(TAG, "codec not confirmed: requested=${saved.describe()}, reported=${internal.value.status?.current?.describe()}")
                        latch(address, RestoreResult.FAILED)
                    }
                } catch (e: CodecAccessException) {
                    Log.w(TAG, "codec request rejected: ${e.state} (${e.cause?.javaClass?.simpleName ?: e.javaClass.simpleName})")
                    latch(address, e)
                }
            } finally {
                internal.update { it.copy(busy = false) }
            }
        }

    private suspend fun verifyProfile(address: String, profile: BluetoothCodecProfile, timeoutMs: Long = verifyTimeoutMs): Boolean =
        withTimeoutOrNull(timeoutMs) {
            while (readStatus(address)?.current?.let(profile::matches) != true) delay(verifyPollMs)
            true
        } == true

    /** An unchanged LDAC stream can ignore a quality-only request. Try one supported rate change, then restore the target. */
    private suspend fun retryLdacQualityChange(address: String, saved: BluetoothCodecProfile): Boolean {
        if (saved.codecType != BluetoothCodecTypes.LDAC) return false
        val status = readStatus(address) ?: return false
        val current = status.current
        if (saved.matches(current)) return true
        if (current.codecType != saved.codecType || !saved.copy(codecSpecific1 = current.codecSpecific1).matches(current)) return false
        val currentRate = current.sampleRate ?: return false
        val rates = status.selectable.firstOrNull { it.codecType == saved.codecType }?.sampleRate ?: return false
        val alternateRate = Integer.lowestOneBit(rates and currentRate.inv())
        if (alternateRate == 0) return false
        val primer = current.copy(sampleRate = alternateRate)
        Log.i(TAG, "retrying LDAC quality after a supported sample rate change")
        // Even if a new reconnect cancels this attempt, do not leave the temporary preference installed.
        withContext(NonCancellable) {
            try {
                viaAccess { access.setCodecPreference(address, primer) }
                verifyProfile(address, primer, RENEGOTIATION_TIMEOUT_MS)
            } finally {
                viaAccess { access.setCodecPreference(address, saved) }
            }
        }
        return verifyProfile(address, saved)
    }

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
        latch(address, e)
        null
    }

    /** One status read, published for the screen; throws when the stack refuses it. */
    private suspend fun readStatus(address: String): CodecStatusInfo? =
        viaAccess { access.codecStatus(address) }.also { status ->
            internal.update { it.copy(status = status ?: it.status, access = access.state) }
        }

    private fun finish(address: String, result: RestoreResult): RestoreResult {
        internal.update { it.copy(lastResult = result, access = access.state, latched = null) }
        if (result != RestoreResult.ALREADY_SET) Log.i(TAG, "codec restore: $result")
        return result
    }

    /** Remembers that [address] is not on its saved settings and will not be by retrying: the gate leaves it alone until it reconnects. */
    private fun latch(address: String, result: RestoreResult): RestoreResult {
        internal.update { it.copy(lastResult = result, access = access.state, latched = address) }
        Log.w(TAG, "codec restore failed: $result")
        return result
    }

    private fun latch(address: String, refusal: CodecAccessException): RestoreResult {
        internal.update { it.copy(access = refusal.state) }
        return latch(
            address,
            if (refusal.state == CodecAccessState.NEEDS_ASSOCIATION) RestoreResult.FAILED_NO_ASSOCIATION else RestoreResult.FAILED,
        )
    }

    private fun unlatch(address: String) {
        internal.update { if (it.latched.isAddress(address)) it.copy(latched = null) else it }
    }

    /** The Companion Device Manager association now exists: what the access layer learned about it is out of date. */
    private fun associationArrived(address: String) {
        unlatch(address)
        access.onAssociationGranted()
    }

    // ---- the screen ----

    /** Reads the connected headphones and what they are on, so the screen shows it without waiting for a reconnect. */
    private suspend fun refresh(waitForStatus: Boolean = false) {
        val device = viaAccess { access.activeDevice() }
        if (device != null && access.state == CodecAccessState.NEEDS_ASSOCIATION && association.hasAssociation(device.address)) {
            access.onAssociationGranted()
        }
        internal.update {
            it.copy(
                device = device,
                status = if (device?.address.isAddress(it.device?.address)) it.status else null,
                access = access.state,
            )
        }
        if (device == null) return
        try {
            if (waitForStatus) {
                withTimeoutOrNull(statusTimeoutMs) {
                    while (readStatus(device.address) == null) delay(statusPollMs)
                }
            } else {
                readStatus(device.address)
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

        /** How long a reconnect is left alone before its status is read: the stack is still negotiating. */
        internal const val SETTLE_MS = 1_500L

        /** How long the status may be missing after a connect before the restore gives up, and how often it is asked for. */
        internal const val STATUS_TIMEOUT_MS = 5_000L
        internal const val STATUS_POLL_MS = 250L

        /** Applying is asynchronous: the status is read back this often, this long, before the apply counts as failed. */
        internal const val VERIFY_POLL_MS = 100L
        internal const val VERIFY_TIMEOUT_MS = 1_500L
        private const val RENEGOTIATION_TIMEOUT_MS = 750L

        /** The whole budget of the playback-thread gate, settle and verify included. */
        internal const val ENSURE_TIMEOUT_MS = 1_500L

        private fun String?.isAddress(address: String?): Boolean = this != null && address != null && equals(address, ignoreCase = true)

        private fun Map<String, BluetoothCodecProfile>.savedFor(address: String): BluetoothCodecProfile? =
            entries.firstOrNull { it.key.equals(address, ignoreCase = true) }?.value
    }
}
