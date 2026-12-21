package com.stash.core.media.output.usb

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbManager
import android.media.AudioAttributes
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.util.Log
import androidx.core.content.ContextCompat
import com.stash.core.media.output.HiResOutputController.Companion.isUsb
import com.stash.core.usbaudio.UsbAudioDevice
import com.stash.core.usbaudio.UsbAudioException
import com.stash.core.usbaudio.UsbAudioOffer
import com.stash.core.usbaudio.UsbAudioStream
import dagger.hilt.android.qualifiers.ApplicationContext
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton

/** What [ExclusiveDac] needs of Android: the USB devices, the permission, the audio system's view, a wake lock. */
@Singleton
class AndroidDacHost @Inject constructor(@ApplicationContext private val context: Context) : DacHost {
    private val usb: UsbManager? = context.getSystemService(UsbManager::class.java)
    private val audio: AudioManager? = context.getSystemService(AudioManager::class.java)
    private val main = Handler(Looper.getMainLooper())

    /** The driver's thread has to run every few milliseconds while Stash has the DAC, the phone's screen off or not. */
    private val awake: PowerManager.WakeLock? by lazy {
        context.getSystemService(PowerManager::class.java)
            ?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Stash:usb-dac")
            ?.also { it.setReferenceCounted(false) }
    }

    override val available: Boolean by lazy {
        usb != null && context.packageManager.hasSystemFeature(PackageManager.FEATURE_USB_HOST) && UsbAudioDevice.isAvailable
    }

    override fun attached(): AttachedDac? = device()?.let { d ->
        AttachedDac(
            path = d.deviceName,
            key = "%04x:%04x".format(d.vendorId, d.productId),
            name = d.productName?.trim()?.takeIf { it.isNotEmpty() } ?: "USB DAC",
        )
    }

    /** The first USB device that takes audio: an audio streaming interface with an isochronous endpoint towards it. */
    private fun device(): UsbDevice? =
        runCatching { usb?.deviceList?.values?.firstOrNull(::takesAudio) }.getOrNull()

    private fun takesAudio(device: UsbDevice): Boolean = (0 until device.interfaceCount).any { i ->
        val face = device.getInterface(i)
        face.interfaceClass == UsbConstants.USB_CLASS_AUDIO && face.interfaceSubclass == AUDIO_STREAMING &&
            (0 until face.endpointCount).any {
                val endpoint = face.getEndpoint(it)
                endpoint.type == UsbConstants.USB_ENDPOINT_XFER_ISOC && endpoint.direction == UsbConstants.USB_DIR_OUT
            }
    }

    override fun allowed(dac: AttachedDac): Boolean =
        runCatching { device()?.takeIf { it.deviceName == dac.path }?.let { usb?.hasPermission(it) } }.getOrNull() == true

    override fun ask(dac: AttachedDac, answered: () -> Unit) {
        val device = device()?.takeIf { it.deviceName == dac.path } ?: return
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                runCatching { context.unregisterReceiver(this) }
                log("Android's question about the DAC was answered: ${if (allowed(dac)) "yes" else "no"}")
                answered()
            }
        }
        try {
            // Not exported: the answer is this app's own PendingIntent, sent by the system. Mutable, because the system
            // adds the answer to it; with the package named, so that it goes nowhere else.
            ContextCompat.registerReceiver(context, receiver, IntentFilter(ACTION_ANSWER), ContextCompat.RECEIVER_NOT_EXPORTED)
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or (if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0)
            val answer = PendingIntent.getBroadcast(context, 0, Intent(ACTION_ANSWER).setPackage(context.packageName), flags)
            usb?.requestPermission(device, answer)
            log("asking whether Stash may use ${dac.name}")
        } catch (e: RuntimeException) {
            runCatching { context.unregisterReceiver(receiver) }
            log("Android would not ask about the DAC: $e")
        }
    }

    override fun offers(dac: AttachedDac): List<UsbAudioOffer> {
        val connection = connect(dac)
        return try {
            UsbAudioOffer.of(connection.rawDescriptors)
        } finally {
            connection.close()
        }
    }

    override fun open(dac: AttachedDac): UsbAudioStream {
        val connection = connect(dac)
        val device = try {
            UsbAudioDevice.open(connection.fileDescriptor, connection.rawDescriptors)
        } catch (e: UsbAudioException) {
            connection.close()
            throw e
        }
        return object : UsbAudioStream by device {
            override fun close(): String = try {
                device.close()
            } finally {
                connection.close()
            }
        }
    }

    private fun connect(dac: AttachedDac): UsbDeviceConnection {
        val device = device()?.takeIf { it.deviceName == dac.path }
            ?: throw UsbAudioException(UsbAudioException.DISCONNECTED, "the DAC is not plugged in any more")
        return try {
            usb?.openDevice(device)
        } catch (e: RuntimeException) {
            throw UsbAudioException(UsbAudioException.UNAVAILABLE, "Android would not open the DAC: $e")
        } ?: throw UsbAudioException(UsbAudioException.UNAVAILABLE, "Android gave no connection to the DAC")
    }

    override fun androidHasDac(): Boolean =
        runCatching { audio?.getDevices(AudioManager.GET_DEVICES_OUTPUTS)?.any { it.isUsb() } }.getOrNull() == true

    override fun othersPlaying(): Boolean = runCatching {
        // Android names no app here, only what a sound is for. Stash itself plays nothing through Android meanwhile.
        audio?.activePlaybackConfigurations?.any {
            it.audioAttributes.usage == AudioAttributes.USAGE_MEDIA || it.audioAttributes.usage == AudioAttributes.USAGE_GAME
        }
    }.getOrNull() == true

    @Volatile override var onOurs: ((Boolean) -> Unit)? = null

    @SuppressLint("WakelockTimeout") // held for as long as Stash has the DAC, which ends 30 s after the music
    override fun dacIsOurs(ours: Boolean) {
        if (ours) runCatching { awake?.acquire() } else runCatching { awake?.release() }
        val change = onOurs ?: return
        val done = CountDownLatch(1)
        main.post {
            change(ours)
            done.countDown()
        }
        // A main thread that is busy for longer costs a pause the listener undoes, not the song.
        if (!done.await(OURS_WAIT_MS, TimeUnit.MILLISECONDS)) log("the players were not told in time")
    }

    override fun log(line: String) {
        Log.i("HiResOutput", "usb driver: $line")
    }

    private companion object {
        const val ACTION_ANSWER = "com.stash.core.media.output.usb.DAC_ANSWER"

        /** The audio class's subclass for the interfaces that carry sound. */
        const val AUDIO_STREAMING = 2
        const val OURS_WAIT_MS = 1_000L
    }
}
