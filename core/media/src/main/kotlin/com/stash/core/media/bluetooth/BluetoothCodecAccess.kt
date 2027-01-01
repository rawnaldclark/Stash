package com.stash.core.media.bluetooth

import android.Manifest
import android.bluetooth.BluetoothA2dp
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothCodecConfig
import android.bluetooth.BluetoothCodecStatus
import android.bluetooth.BluetoothCodecType
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.SystemClock
import android.util.Log
import androidx.annotation.RequiresApi
import androidx.core.content.ContextCompat
import com.stash.core.model.bluetooth.BluetoothCodecProfile
import com.stash.core.model.bluetooth.BluetoothCodecTypes
import com.stash.core.model.bluetooth.LdacQuality
import dagger.hilt.android.qualifiers.ApplicationContext
import org.lsposed.hiddenapibypass.HiddenApiBypass
import java.lang.reflect.Constructor
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import javax.inject.Inject
import javax.inject.Singleton

/**
 * How the Bluetooth stack takes codec calls from Stash. [READY] when they go through;
 * what keeps them from it otherwise, as the Bluetooth codec screen explains it.
 */
enum class CodecAccessState { READY, NO_PERMISSION, NEEDS_ASSOCIATION, UNSUPPORTED, NO_DEVICE }

/** Android refused a codec call; [state] says what would make it work. */
class CodecAccessException(val state: CodecAccessState, message: String?, cause: Throwable?) : Exception(message, cause)

/** A pair of headphones connected over A2DP. */
data class ConnectedCodecDevice(val address: String, val name: String)

/** What the headphones report right now. [selectable] is one entry per codec the device supports (capabilities). */
data class CodecStatusInfo(val current: BluetoothCodecProfile, val selectable: List<BluetoothCodecProfile>)

/**
 * Reflection over `BluetoothA2dp.getCodecStatus` / `setCodecConfigPreference`. No android.bluetooth types
 * in the API, so the controller can be unit-tested with a fake.
 */
interface BluetoothCodecAccess {
    /** The last thing a call found (see [CodecAccessState]); [CodecAccessState.NO_DEVICE] before anything ran. */
    val state: CodecAccessState

    /** The headphones to act on: the active A2DP device, or the one connected device. Null when none is. */
    fun activeDevice(): ConnectedCodecDevice?

    /** Null while the stack has no status for the device yet (right after connect), or when it is not connected. */
    fun codecStatus(address: String): CodecStatusInfo?

    /** @throws CodecAccessException when Android refuses ([CodecAccessException.state] says why). */
    fun setCodecPreference(address: String, profile: BluetoothCodecProfile)

    /** Lets go of the A2DP proxy; the next call acquires it again. */
    fun release()

    /** Clears the previous refusal after Android confirms a companion association. */
    fun onAssociationGranted() = Unit
}

/**
 * [BluetoothCodecAccess] over the A2DP profile proxy. `getCodecStatus` and `setCodecConfigPreference`
 * are `@SystemApi` (hidden before Android 13), reached by reflection; the `BluetoothCodecConfig` to
 * send is built with the public builder on 13+ and with the hidden nine-argument constructor before,
 * which Android 11–12 only give through the hidden-API exemption (HiddenApiBypass).
 *
 * The controller acquires the proxy off the playback thread, waiting up to [PROXY_WAIT_MS].
 */
@Singleton
class ReflectionBluetoothCodecAccess @Inject constructor(
    @ApplicationContext private val context: Context,
) : BluetoothCodecAccess {

    @Volatile override var state: CodecAccessState = CodecAccessState.NO_DEVICE
        private set

    @Volatile private var proxy: BluetoothA2dp? = null

    /** Whom [BluetoothAdapter.getProfileProxy] was asked for: the proxy is asked for once until [release]. */
    private var listener: ProxyListener? = null

    /** When a wait for the proxy ran out: until then another call does not wait again (Bluetooth is off, or the stack is slow). */
    @Volatile private var proxyMissingUntilMs = 0L
    private val proxyLock = Object()

    /**
     * One ask for the proxy. When Bluetooth goes off and comes back, Android takes the proxy and gives the same
     * one again, so there is nothing to ask twice. An answer to an earlier ask changes nothing: Android 17
     * reports a closed proxy as disconnected afterwards, when a new one may be in use already.
     */
    private inner class ProxyListener : BluetoothProfile.ServiceListener {
        /** What Android gave, to be closed on [release] even while Bluetooth is off. */
        var given: BluetoothA2dp? = null

        override fun onServiceConnected(profile: Int, connected: BluetoothProfile) {
            val a2dp = connected as? BluetoothA2dp ?: return
            val wanted = synchronized(proxyLock) {
                given = a2dp
                (listener === this).also { current ->
                    if (current) {
                        proxy = a2dp
                        (proxyLock as java.lang.Object).notifyAll()
                    }
                }
            }
            Log.i(TAG, if (wanted) "A2DP proxy acquired" else "A2DP proxy came after it was let go")
            if (!wanted) close(a2dp)
        }

        override fun onServiceDisconnected(profile: Int) {
            synchronized(proxyLock) {
                if (listener !== this) return
                proxy = null
            }
            proxyMissingUntilMs = 0L
            state = CodecAccessState.NO_DEVICE
            Log.i(TAG, "A2DP proxy lost")
        }
    }

    // ---- BluetoothCodecAccess ----

    override fun activeDevice(): ConnectedCodecDevice? {
        val a2dp = proxy() ?: return null
        val connected = try {
            a2dp.connectedDevices
        } catch (e: RuntimeException) {
            return refused(e)
        }
        if (connected.isEmpty()) return refused(CodecAccessState.NO_DEVICE)
        // getActiveDevice is hidden and unsupported on Android 12+: if unavailable, do not change the codec of an arbitrary headset.
        val device = when (connected.size) {
            1 -> connected[0]
            else -> activeDeviceOf(a2dp)?.takeIf(connected::contains) ?: return refused(CodecAccessState.NO_DEVICE)
        }
        val name = try {
            device.name
        } catch (e: SecurityException) {
            null
        }
        worked()
        return ConnectedCodecDevice(device.address, name ?: device.address)
    }

    override fun codecStatus(address: String): CodecStatusInfo? {
        val a2dp = proxy() ?: return null
        val device = connected(a2dp, address) ?: return null
        return try {
            val status = readCodecStatus(a2dp, device) ?: return null
            val config = status.codecConfig ?: return null
            val selectable = if (Build.VERSION.SDK_INT >= 33) {
                Api33.selectable(status)
            } else {
                // Through API 32 this getter returns an array; API 33 changed the JVM signature to List.
                when (val rows = BluetoothCodecStatus::class.java.getMethod("getCodecsSelectableCapabilities").invoke(status)) {
                    is Array<*> -> rows.filterIsInstance<BluetoothCodecConfig>()
                    is List<*> -> rows.filterIsInstance<BluetoothCodecConfig>()
                    else -> emptyList()
                }
            }
            worked()
            CodecStatusInfo(config.toProfile(), selectable.map { it.toProfile() })
        } catch (t: Throwable) {
            throw classify(t)
        }
    }

    private fun readCodecStatus(a2dp: BluetoothA2dp, device: BluetoothDevice): BluetoothCodecStatus? =
        (if (Build.VERSION.SDK_INT < 28) callHidden(a2dp, "getCodecStatus")
        else callHidden(a2dp, "getCodecStatus", device)) as? BluetoothCodecStatus

    override fun setCodecPreference(address: String, profile: BluetoothCodecProfile) {
        val a2dp = proxy() ?: throw CodecAccessException(state, "no A2DP proxy", null)
        val device = connected(a2dp, address) ?: throw CodecAccessException(CodecAccessState.NO_DEVICE, "A2DP device is not connected", null)
        try {
            // Android 15 names codecs beyond the known seven by an extended type: send the one the headphones
            // reported for this codec, read from their capabilities.
            val extendedType = if (Build.VERSION.SDK_INT >= 35) {
                Api33.extendedCodecType(readCodecStatus(a2dp, device), profile)
            } else {
                null
            }
            val config = if (Build.VERSION.SDK_INT >= 33) {
                Api33.buildConfig(profile, extendedType)
            } else {
                buildLegacyConfig(profile)
            }
            if (Build.VERSION.SDK_INT < 28) {
                // Oreo only exposes the currently connected A2DP device, with no device parameter.
                if (a2dp.connectedDevices.singleOrNull()?.address != device.address) return
                callHidden(a2dp, "setCodecConfigPreference", config)
            } else {
                callHidden(a2dp, "setCodecConfigPreference", device, config)
            }
        } catch (t: Throwable) {
            throw if (t is CodecAccessException) t else classify(t)
        }
        worked()
        Log.i(TAG, "codec preference sent: ${profile.describe()}")
    }

    override fun onAssociationGranted() {
        if (state == CodecAccessState.NEEDS_ASSOCIATION) state = CodecAccessState.NO_DEVICE
    }

    override fun release() {
        val a2dp = synchronized(proxyLock) {
            val given = listener?.given
            listener = null
            proxy = null
            given
        }
        proxyMissingUntilMs = 0L
        state = CodecAccessState.NO_DEVICE
        if (a2dp != null) close(a2dp)
    }

    private fun close(a2dp: BluetoothA2dp) {
        try {
            adapter()?.closeProfileProxy(BluetoothProfile.A2DP, a2dp)
        } catch (t: Throwable) {
            Log.w(TAG, "closeProfileProxy failed", t)
        }
    }

    // ---- proxy ----

    /** The proxy, acquired on first use; null (with [state] saying why) when Android will not give one. */
    private fun proxy(): BluetoothA2dp? {
        proxy?.let { return it }
        if (!hasConnectPermission()) return refused(CodecAccessState.NO_PERMISSION)
        val adapter = adapter() ?: return refused(CodecAccessState.UNSUPPORTED)
        if (SystemClock.uptimeMillis() < proxyMissingUntilMs) return null
        synchronized(proxyLock) {
            if (proxy == null && listener == null) {
                val asked = ProxyListener()
                listener = asked // Before the ask: the answer can come within it.
                val ok = try {
                    adapter.getProfileProxy(context, asked, BluetoothProfile.A2DP)
                } catch (e: RuntimeException) {
                    listener = null
                    return refused(e)
                }
                if (!ok) {
                    listener = null
                    return refused(CodecAccessState.UNSUPPORTED)
                }
            }
            // The listener answers on a binder thread; wait for it rather than report no device.
            val deadline = SystemClock.uptimeMillis() + PROXY_WAIT_MS
            while (proxy == null) {
                val left = deadline - SystemClock.uptimeMillis()
                if (left <= 0) break
                (proxyLock as java.lang.Object).wait(left)
            }
            // Bluetooth is off, or slow to answer: nothing is connected, whatever was in the way before.
            if (proxy == null) {
                proxyMissingUntilMs = SystemClock.uptimeMillis() + PROXY_RETRY_MS
                return refused(CodecAccessState.NO_DEVICE)
            }
            return proxy
        }
    }

    private fun adapter(): BluetoothAdapter? = context.getSystemService(BluetoothManager::class.java)?.adapter

    private fun hasConnectPermission(): Boolean = Build.VERSION.SDK_INT < 31 ||
        ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED

    private fun connected(a2dp: BluetoothA2dp, address: String): BluetoothDevice? = try {
        a2dp.connectedDevices.firstOrNull { it.address.equals(address, ignoreCase = true) }
    } catch (e: RuntimeException) {
        throw classify(e)
    }

    private fun activeDeviceOf(a2dp: BluetoothA2dp): BluetoothDevice? = try {
        val method: Method = BluetoothA2dp::class.java.getMethod("getActiveDevice")
        method.invoke(a2dp) as? BluetoothDevice
    } catch (t: Throwable) {
        null
    }

    private fun refused(reason: CodecAccessState): Nothing? {
        state = reason
        return null
    }

    /** Looking for headphones was refused: for lack of the permission, or because this phone won't have it. */
    private fun refused(e: RuntimeException): Nothing? {
        Log.w(TAG, "looking for headphones was refused", e)
        return refused(
            if (e is SecurityException && !hasConnectPermission()) CodecAccessState.NO_PERMISSION
            else CodecAccessState.UNSUPPORTED,
        )
    }

    /** A call went through: access works, unless a write was refused for lack of an association, which still stands. */
    private fun worked() {
        if (state != CodecAccessState.NEEDS_ASSOCIATION) state = CodecAccessState.READY
    }

    // ---- hidden methods ----

    /**
     * Calls hidden [name] on [a2dp] by plain reflection; when Android's hidden-API rules block that
     * (Android 9+), once more through the exemption, which gets the method itself.
     */
    private fun callHidden(a2dp: BluetoothA2dp, name: String, vararg args: Any): Any? {
        val method = methodOf(name, args)
        if (method != null) {
            try {
                return method.invoke(a2dp, *args)
            } catch (t: Throwable) {
                if (Build.VERSION.SDK_INT < 28 || !isHiddenApiBlock(unwrap(t))) throw t
                Log.w(TAG, "$name is hidden-API blocked; going through the exemption", t)
            }
        }
        if (Build.VERSION.SDK_INT < 28) throw NoSuchMethodException("BluetoothA2dp.$name")
        return HiddenApiBypass.invoke(BluetoothA2dp::class.java, a2dp, name, *args)
    }

    private fun methodOf(name: String, args: Array<out Any>): Method? = try {
        BluetoothA2dp::class.java.getMethod(name, *args.map { it.javaClass }.toTypedArray())
    } catch (e: NoSuchMethodException) {
        null
    }

    /**
     * The `BluetoothCodecConfig` to send, on Android 12 and below: the hidden constructor
     * `(int codecType, int codecPriority, int sampleRate, int bitsPerSample, int channelMode,
     * long specific1, long specific2, long specific3, long specific4)`, blocklisted on 11–12.
     */
    private fun buildLegacyConfig(profile: BluetoothCodecProfile): BluetoothCodecConfig {
        val args = arrayOf<Any>(
            profile.codecType,
            BluetoothCodecConfig.CODEC_PRIORITY_HIGHEST,
            profile.sampleRate ?: 0,
            profile.bitsPerSample ?: 0,
            profile.channelMode ?: 0,
            profile.codecSpecific1ForRequest(),
            profile.codecSpecific2,
            profile.codecSpecific3,
            profile.codecSpecific4,
        )
        val constructor = legacyConstructor
        if (constructor != null) {
            try {
                return constructor.newInstance(*args)
            } catch (t: Throwable) {
                if (Build.VERSION.SDK_INT < 28 || !isHiddenApiBlock(unwrap(t))) throw t
                Log.w(TAG, "BluetoothCodecConfig's constructor is hidden-API blocked; going through the exemption", t)
            }
        }
        if (Build.VERSION.SDK_INT < 28) throw NoSuchMethodException("BluetoothCodecConfig.<init>(9 args)")
        // HiddenApiBypass 6.1 picks the constructor from the arguments' own types.
        return HiddenApiBypass.newInstance(BluetoothCodecConfig::class.java, *args) as BluetoothCodecConfig
    }

    private val legacyConstructor: Constructor<BluetoothCodecConfig>? by lazy {
        try {
            BluetoothCodecConfig::class.java.getDeclaredConstructor(*LEGACY_CONSTRUCTOR_PARAMETER_TYPES)
        } catch (t: Throwable) {
            null
        }
    }

    private fun classify(t: Throwable): CodecAccessException {
        val cause = unwrap(t)
        val reason = when {
            // Android 14+ wants a Companion Device Manager association with the device instead of a
            // privileged permission; Android 16 says so in so many words, on reads too.
            cause is SecurityException && !hasConnectPermission() -> CodecAccessState.NO_PERMISSION
            cause is SecurityException && cause.message?.contains("CDM association", ignoreCase = true) == true -> CodecAccessState.NEEDS_ASSOCIATION
            else -> CodecAccessState.UNSUPPORTED
        }
        state = reason
        Log.w(TAG, "codec call refused ($reason)", cause)
        return CodecAccessException(reason, cause.message, cause)
    }

    /** Everything that touches API 33 classes, isolated so older devices never load it. */
    @RequiresApi(33)
    private object Api33 {
        fun selectable(status: BluetoothCodecStatus): List<BluetoothCodecConfig> = status.codecsSelectableCapabilities

        /** The extended codec type the headphones reported for [codecType] (Android 15+), if any. */
        fun extendedCodecType(status: BluetoothCodecStatus?, profile: BluetoothCodecProfile): Any? {
            if (Build.VERSION.SDK_INT < 35 || status == null) return null
            val capability = status.codecsSelectableCapabilities.firstOrNull { profile.sameCodecAs(it.toProfile()) } ?: return null
            return try {
                capability.extendedCodecType
            } catch (t: Throwable) {
                null
            }
        }

        fun buildConfig(profile: BluetoothCodecProfile, extendedCodecType: Any?): BluetoothCodecConfig {
            val builder = BluetoothCodecConfig.Builder()
                .setCodecPriority(BluetoothCodecConfig.CODEC_PRIORITY_HIGHEST)
                // A field left automatic goes as its *_NONE flag, which the stack reads as "any".
                .setSampleRate(profile.sampleRate ?: 0)
                .setBitsPerSample(profile.bitsPerSample ?: 0)
                .setChannelMode(profile.channelMode ?: 0)
                .setCodecSpecific1(profile.codecSpecific1ForRequest())
                .setCodecSpecific2(profile.codecSpecific2)
                .setCodecSpecific3(profile.codecSpecific3)
                .setCodecSpecific4(profile.codecSpecific4)
            if (Build.VERSION.SDK_INT >= 35 && extendedCodecType != null) {
                builder.setExtendedCodecType(extendedCodecType as BluetoothCodecType)
            } else {
                builder.setCodecType(profile.codecType)
            }
            return builder.build()
        }
    }

    companion object {
        private const val TAG = "BluetoothCodecAccess"

        /** How long a call waits for the A2DP proxy to arrive after asking for it, and how long a call that ran
         * out of that wait is answered at once before one waits again. */
        private const val PROXY_WAIT_MS = 1_000L
        private const val PROXY_RETRY_MS = 2_000L

        private val LEGACY_CONSTRUCTOR_PARAMETER_TYPES = arrayOf<Class<*>>(
            Int::class.javaPrimitiveType!!, Int::class.javaPrimitiveType!!, Int::class.javaPrimitiveType!!,
            Int::class.javaPrimitiveType!!, Int::class.javaPrimitiveType!!,
            java.lang.Long.TYPE, java.lang.Long.TYPE, java.lang.Long.TYPE, java.lang.Long.TYPE,
        )

        private fun unwrap(t: Throwable): Throwable =
            if (t is InvocationTargetException) t.targetException ?: t.cause ?: t else t

        /** What Android's hidden-API enforcement looks like from the caller's side. */
        private fun isHiddenApiBlock(t: Throwable): Boolean =
            t is NoSuchMethodException || t is IllegalAccessException || t is ClassNotFoundException

        /** `codecConfig` reports one flag per field; the selectable capabilities report bitmasks: both kept as they are. */
        private fun BluetoothCodecConfig.toProfile(): BluetoothCodecProfile {
            val extended = if (Build.VERSION.SDK_INT >= 35) runCatching { extendedCodecType }.getOrNull() else null
            val name = if (Build.VERSION.SDK_INT >= 35 && extended != null) extended.codecName else {
                // Older vendor builds may expose a codec name outside the public SDK.
                runCatching { javaClass.getMethod("getCodecName").invoke(this) as? String }.getOrNull()
            }
            return BluetoothCodecProfile(
                codecType = codecType,
                sampleRate = sampleRate.takeUnless { it == 0 },
                bitsPerSample = bitsPerSample.takeUnless { it == 0 },
                channelMode = channelMode.takeUnless { it == 0 },
                codecSpecific1 = codecSpecific1,
                codecSpecific2 = codecSpecific2,
                codecSpecific3 = codecSpecific3,
                codecSpecific4 = codecSpecific4,
                platformCodecId = if (Build.VERSION.SDK_INT >= 35) extended?.codecId else null,
                platformCodecName = name,
            )
        }
    }
}

/** Zero can be reported for adaptive, but send the explicit adaptive preference on restore. */
private fun BluetoothCodecProfile.codecSpecific1ForRequest(): Long =
    if (codecType == BluetoothCodecTypes.LDAC && codecSpecific1 == 0L) LdacQuality.ADAPTIVE else codecSpecific1
