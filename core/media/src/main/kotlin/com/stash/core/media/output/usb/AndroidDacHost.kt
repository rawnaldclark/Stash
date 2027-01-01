package com.stash.core.media.output.usb

import android.annotation.SuppressLint
import android.app.KeyguardManager
import android.app.NotificationManager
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
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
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

    @Volatile override var onUnplugged: ((String) -> Unit)? = null

    init {
        // For as long as the app lives. Only the system sends this one.
        val unplugged = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                val device = IntentCompat.getParcelableExtra(intent, UsbManager.EXTRA_DEVICE, UsbDevice::class.java) ?: return
                onUnplugged?.invoke(device.deviceName)
            }
        }
        try {
            val filter = IntentFilter(UsbManager.ACTION_USB_DEVICE_DETACHED)
            ContextCompat.registerReceiver(context, unplugged, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
        } catch (e: RuntimeException) {
            log("an unplugging won't be heard of: $e")
        }
    }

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
            // The two ids alone are shared by many DACs built around the same chip, some with an amplifier.
            key = listOf("%04x:%04x".format(d.vendorId, d.productId), d.version, d.manufacturerName, d.productName)
                .joinToString(":") { it?.trim().orEmpty() },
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

    override fun ask(dac: AttachedDac, answered: (yes: Boolean) -> Unit): Boolean {
        val device = device()?.takeIf { it.deviceName == dac.path } ?: return false
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                runCatching { context.unregisterReceiver(this) }
                val yes = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
                val kept = if (yes && !allowed(dac)) ", but Android keeps the DAC from Stash" else ""
                log("Android's question about the DAC was answered: ${if (yes) "yes" else "no"}$kept")
                answered(yes)
            }
        }
        return try {
            // Not exported: the answer is this app's own PendingIntent, sent by the system. Mutable, because the system
            // adds the answer to it; with the package named, so that it goes nowhere else.
            ContextCompat.registerReceiver(context, receiver, IntentFilter(ACTION_ANSWER), ContextCompat.RECEIVER_NOT_EXPORTED)
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or (if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0)
            val answer = PendingIntent.getBroadcast(context, 0, Intent(ACTION_ANSWER).setPackage(context.packageName), flags)
            usb?.requestPermission(device, answer)
            log("asking whether Stash may use ${dac.name}")
            true
        } catch (e: RuntimeException) {
            runCatching { context.unregisterReceiver(receiver) }
            log("Android would not ask about the DAC: $e")
            false
        }
    }

    override fun screenInUse(): Boolean = runCatching {
        context.getSystemService(PowerManager::class.java)?.isInteractive != false &&
            context.getSystemService(KeyguardManager::class.java)?.isKeyguardLocked != true
    }.getOrDefault(true)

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

    override fun androidHasDac(): Boolean = outputs().any { it.isUsb() }

    /** Where Android sends music now (Android 13 and up say so). */
    private fun musicGoesTo(): List<AudioDeviceInfo>? {
        if (Build.VERSION.SDK_INT < 33) return null
        val music = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build()
        return runCatching { audio?.getAudioDevicesForAttributes(music) }.getOrNull()
    }

    private fun outputs(): List<AudioDeviceInfo> =
        runCatching { audio?.getDevices(AudioManager.GET_DEVICES_OUTPUTS)?.toList() }.getOrNull().orEmpty()

    /** Before Android 13 only what is there is known; Bluetooth headphones then go before a DAC. */
    override fun androidPlaysToDac(): Boolean =
        musicGoesTo()?.any { it.isUsb() } ?: outputs().let { all -> all.any { it.isUsb() } && all.none { it.isBluetooth() } }

    /** With no output at all Android's sound service is starting again, and nothing can be said. */
    override fun androidPlaysToPhone(): Boolean =
        musicGoesTo()?.let { to -> to.isNotEmpty() && to.all { it.type in PHONE } }
            ?: outputs().let { all -> all.isNotEmpty() && all.all { it.type in PHONE || it.type == AudioDeviceInfo.TYPE_TELEPHONY } }

    @Volatile override var onVolume: ((VolumeMove) -> Unit)? = null
    @Volatile override var onMuted: ((Boolean) -> Unit)? = null

    /**
     * Android's media volume as last looked at or set here, and the output it was the volume of. Below 0: not known, it has
     * been muted since the DAC was taken. Main thread, like all of these.
     */
    private var volumeSeen = -1
    private var outputSeen: Any? = null
    private var mutedSeen = false

    /** It was the DAC's own volume that was seen last, and it stood at 0. */
    @Volatile private var dacAtZero = false

    /** Android has had no output at all since then ([starting]): who made it louder meanwhile, and when, can't be told. */
    private var interrupted = false

    /** What Stash changed that volume from and to the last few times; the system's word on it comes later. */
    private val ownMoves = ArrayDeque<Pair<Int, Int>>()

    private fun noteOwn(from: Int, to: Int) {
        ownMoves += from to to
        if (ownMoves.size > 4) ownMoves.removeFirst()
    }

    /**
     * The lowest step Android would not go to when Stash asked: above its "safe" volume it has the listener confirm it
     * first, on Samsung's phones with a dialog every time. Once is enough.
     */
    private var notTaken = Int.MAX_VALUE

    /** The steps it refused then. A phone may go to one of them by itself once the listener has said yes. */
    private var refused = emptySet<Int>()

    /** The DAC is Stash's. Afterwards only the mutes are still told. Main thread. */
    private var following = false

    private val volumeMoved = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val audio = audio ?: return
            if (intent.getIntExtra(EXTRA_STREAM, -1) != AudioManager.STREAM_MUSIC) return
            try {
                if (following) {
                    look(audio, intent.getIntExtra(EXTRA_VOLUME_BEFORE, -1), intent.getIntExtra(EXTRA_VOLUME, -1))
                } else if (intent.action == MUTE_CHANGED) {
                    onMuted?.invoke(audio.isStreamMute(AudioManager.STREAM_MUSIC))
                }
            } catch (e: RuntimeException) {
                log("Android's volume could not be followed: $e")
            }
        }
    }

    /**
     * Tells [onVolume] what the listener did to Android's media volume since it was last looked at, and [onMuted] whether
     * it is muted.
     *
     * It is what the volume *is* that counts. The system's word on it ([from], [to]) comes late, may leave out all but the
     * last of several steps, and is sent for what Stash set as well. It is needed where the volume has become another
     * output's meanwhile, and what was seen before says nothing about it: then quieter is believed, and a press louder, by
     * the newest word there is.
     *
     * What Android does to the volume by itself must not be taken for "louder". Two things look like it:
     * - A muted volume (Do Not Disturb, a mute key) reads 0, and comes back as what it was. While it is muted nothing is
     *   known to have moved. One the listener put at 0 is muted as well; if it is the DAC's, and the word on it says 0, that
     *   is a level like any other.
     * - Once the listener has said yes to its question about the "safe" volume, Android makes up for the step it refused.
     *   A press of theirs that ends there is taken for that too, and the next one counts; unless it is known to be a press
     *   ([pressed]).
     */
    private fun look(audio: AudioManager, from: Int = -1, to: Int = -1, pressed: Boolean = false) {
        val stream = AudioManager.STREAM_MUSIC
        val now = audio.getStreamVolume(stream)
        val top = audio.getStreamMaxVolume(stream)
        val ofDac = androidPlaysToDac()
        val muted = now == 0 && audio.isStreamMute(stream) && !(ofDac && to == 0)
        val output = output()
        val overtaken = output != outputSeen && to >= 0 && to != now
        val starting = starting()
        if (starting) interrupted = true
        if (!muted && !overtaken) {
            val believed = to == now && to - from <= maxOf(1, top / 15) && (from to to) !in ownMoves
            val known = output == outputSeen && !(interrupted && now > volumeSeen)
            val before = if (known) volumeSeen else if (believed) from else now
            if (!starting) {
                volumeSeen = now
                outputSeen = output
                dacAtZero = ofDac && now == 0
                interrupted = false
            }
            if (!pressed && ofDac && before in 0 until now && now in refused) {
                log("Android went to step $now of $top, which Stash had asked for before: the DAC stays where it is")
                onVolume?.invoke(VolumeMove(now, now, top, ofDac))
            } else if (before >= 0 && before != now) {
                onVolume?.invoke(VolumeMove(before, now, top, ofDac))
            }
            if (ofDac && refused.any { now >= it }) { // confirmed since
                refused = emptySet()
                notTaken = Int.MAX_VALUE
            }
        }
        // Last: what was done to the volume while it was muted counts from the level the DAC had, not from silence.
        if (muted != mutedSeen) {
            mutedSeen = muted
            onMuted?.invoke(muted)
        }
    }

    /** Android has no output at all: its sound service failed and is starting again. What its volume says is no output's. */
    private fun starting(): Boolean = musicGoesTo().isNullOrEmpty() && outputs().isEmpty()

    /** Which output the media volume is the volume of; only good for comparing. */
    private fun output(): Any = (musicGoesTo() ?: outputs()).map { it.id to it.type }.toSet()

    /**
     * Has Android's media volume say [level], or as near to it as Android lets it, and takes note, so that this isn't taken
     * for the listener's doing. A muted one is unmuted by it, but for Do Not Disturb, which lets nobody at the volume.
     */
    private fun show(audio: AudioManager, level: Int) {
        val stream = AudioManager.STREAM_MUSIC
        val top = audio.getStreamMaxVolume(stream)
        val now = audio.getStreamVolume(stream)
        if (now == 0 && level == 0) volumeSeen = 0
        if (AndroidVolume.shows(now, level, top)) return
        val step = minOf(AndroidVolume.indexAt(level, top), notTaken - 1)
        if (step == now) return
        audio.setStreamVolume(stream, step, 0)
        if (audio.getStreamVolume(stream) < step) goAsFar(audio, step, top)
        val at = audio.getStreamVolume(stream)
        if (at == 0 && step > 0 && audio.isStreamMute(stream)) return
        volumeSeen = at
        dacAtZero = at == 0
        noteOwn(now, at)
        log("Android's volume shows the DAC's level, $level of ${DacVolume.TOP}: $at of $top (it was at $now)")
    }

    /**
     * Android would not go to [step]. Goes up from where it stands to the last one it takes: from the bottom the keys could
     * not turn the DAC down. Setting that one once more makes Android forget what it refused; a phone that doesn't is
     * dealt with in [look].
     */
    private fun goAsFar(audio: AudioManager, step: Int, top: Int) {
        val stream = AudioManager.STREAM_MUSIC
        val from = audio.getStreamVolume(stream)
        val stride = maxOf(1, top / 15)
        var taken = from
        while (taken + stride < step) {
            audio.setStreamVolume(stream, taken + stride, 0)
            if (audio.getStreamVolume(stream) < taken + stride) break
            taken += stride
        }
        if (taken == from && audio.isStreamMute(stream)) return // no step is too loud: none is taken
        if (taken > 0) audio.setStreamVolume(stream, taken, 0) // put at 0 it would be muted
        notTaken = minOf(taken + stride, step)
        refused = setOf(notTaken, step)
        log("Android wants the listener's word for a volume above $taken of $top")
    }

    /** Main thread, like what it hears. */
    private fun followVolume(follow: Boolean) {
        following = follow
        if (!follow) return // a mute that ends later may leave Android's volume louder than the DAC was: that is still told
        runCatching { context.unregisterReceiver(volumeMoved) } // it may not be registered
        try {
            // A song they play is to be heard: muted by a key, or by a slider at 0, it no longer is. Only Do Not Disturb
            // refuses, and a volume that is not the DAC's from here on may well be at 0: that says nothing about the DAC.
            audio?.let(::unmute)
            mutedSeen = audio?.isStreamMute(AudioManager.STREAM_MUSIC) == true
            volumeSeen = if (mutedSeen) -1 else audio?.getStreamVolume(AudioManager.STREAM_MUSIC) ?: -1
            outputSeen = output()
            dacAtZero = volumeSeen == 0 && androidPlaysToDac()
            onMuted?.invoke(mutedSeen)
            // Only the system sends these.
            val filter = IntentFilter(VOLUME_CHANGED).apply { addAction(MUTE_CHANGED) }
            ContextCompat.registerReceiver(context, volumeMoved, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
        } catch (e: RuntimeException) {
            log("Android's volume can't be followed: $e")
        }
    }

    private fun unmute(audio: AudioManager) {
        val stream = AudioManager.STREAM_MUSIC
        runCatching { if (audio.isStreamMute(stream)) audio.adjustStreamVolume(stream, AudioManager.ADJUST_UNMUTE, 0) }
    }

    override fun showLevel(level: () -> Int?) {
        main.post {
            val audio = audio ?: return@post
            try {
                look(audio) // a press that is not heard of yet comes first
                // With Bluetooth headphones on, say, it is their volume. What the listener muted stays so.
                if (androidPlaysToDac() && (!mutedSeen || volumeSeen < 0)) level()?.let { show(audio, it) }
                look(audio)
            } catch (e: RuntimeException) {
                log("Android's volume could not show the DAC's level: $e")
            }
        }
    }

    override fun turnVolume(louder: Boolean, level: () -> Int?): Boolean {
        val audio = audio ?: return false
        return try {
            look(audio)
            if (audio.isVolumeFixed || !androidPlaysToDac()) {
                // Another output's is left alone. But muted is muted whatever plays, and louder is then to hear it again.
                val muted = mutedSeen
                if (muted && louder) {
                    unmute(audio)
                    look(audio)
                }
                return muted
            }
            if (louder) notTaken = Int.MAX_VALUE // the listener is at the phone, and can answer
            // Out of step it could be at its end already, and the press would do nothing.
            if (!mutedSeen) level()?.let { show(audio, it) }
            val before = volumeSeen
            val step = if (louder) AudioManager.ADJUST_RAISE else AudioManager.ADJUST_LOWER
            audio.adjustStreamVolume(AudioManager.STREAM_MUSIC, step, AudioManager.FLAG_SHOW_UI)
            look(audio, pressed = true)
            noteOwn(before, volumeSeen)
            // Louder is for Android to refuse. Quieter never is: at its end already, it has none left for a DAC that has.
            louder || mutedSeen || volumeSeen < before
        } catch (e: RuntimeException) {
            log("Android's volume could not be turned: $e")
            false
        }
    }

    /** Media is muted by Do Not Disturb: what its volume is can't be told, and nobody can change it. */
    private fun silencedByMode(audio: AudioManager): Boolean = audio.isStreamMute(AudioManager.STREAM_MUSIC) &&
        (context.getSystemService(NotificationManager::class.java)?.currentInterruptionFilter ?: 0) >
        NotificationManager.INTERRUPTION_FILTER_ALL

    override fun step(): VolumeStep? = try {
        audio?.takeIf { androidPlaysToDac() && !silencedByMode(it) }
            ?.let { VolumeStep(it.getStreamVolume(AudioManager.STREAM_MUSIC), it.getStreamMaxVolume(AudioManager.STREAM_MUSIC)) }
    } catch (e: RuntimeException) {
        log("Android's volume could not be read: $e")
        null
    }

    override fun noLouderThan(db: Double): Boolean {
        val audio = audio ?: return true
        try {
            val stream = AudioManager.STREAM_MUSIC
            // Muted it reads 0, whatever it is when that ends. One the listener put at 0 is muted by that, and is there.
            if (audio.isStreamMute(stream) && (!dacAtZero || silencedByMode(audio))) return false
            val now = audio.getStreamVolume(stream)
            val silent = if (Build.VERSION.SDK_INT >= 28) audio.getStreamMinVolume(stream) else 0
            // Not down to silence for a listener who heard something, however quiet that was.
            val lowest = if (db == Double.NEGATIVE_INFINITY) silent else maxOf(silent, 1)
            val top = audio.getStreamMaxVolume(stream)
            val type = outputs().firstOrNull { it.isUsb() }?.type ?: AudioDeviceInfo.TYPE_USB_HEADSET
            // Before Android 9 the curve isn't told: a straight line over 60 dB is close to it.
            fun dbAt(index: Int): Double =
                if (Build.VERSION.SDK_INT >= 28) audio.getStreamVolumeDb(stream, index, type).toDouble()
                else (index - top) * 60.0 / top
            var index = now
            while (true) {
                val at = dbAt(index)
                // Android's sound service has just started again and hasn't been told of any volume yet. Not "quiet enough".
                if (at.isNaN()) return false
                if (index <= lowest || at <= db) break
                index--
            }
            if (index == now) return true
            audio.setStreamVolume(stream, index, 0)
            val at = audio.getStreamVolume(stream)
            log("the DAC was at %.0f dB: Android's volume goes from %d to %d of %d".format(db, now, at, top))
            // Android doesn't do it for an app that is idle in the background, say. Then it is asked again later.
            return at <= index || audio.isVolumeFixed
        } catch (e: RuntimeException) {
            log("Android's volume could not be turned down to $db dB: $e")
            return false
        }
    }

    override fun othersPlaying(): Boolean = runCatching {
        // A call isn't among the sounds below. Of those Android names no app, only what a sound is for; Stash itself plays
        // nothing through Android meanwhile.
        audio?.let { a ->
            a.mode != AudioManager.MODE_NORMAL || a.activePlaybackConfigurations.any { it.audioAttributes.usage in OTHERS }
        }
    }.getOrNull() == true

    @Volatile override var onOurs: ((Boolean) -> Unit)? = null

    @SuppressLint("WakelockTimeout") // held for as long as Stash has the DAC, which ends 30 s after the music
    override fun dacIsOurs(ours: Boolean) {
        if (ours) runCatching { awake?.acquire() } else runCatching { awake?.release() }
        val done = CountDownLatch(1)
        main.post {
            followVolume(ours)
            onOurs?.invoke(ours)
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

        /** The system's word on a stream's volume. Android has these names, but not for apps; Media3 uses the first too. */
        const val VOLUME_CHANGED = "android.media.VOLUME_CHANGED_ACTION"
        const val MUTE_CHANGED = "android.media.STREAM_MUTE_CHANGED_ACTION"
        const val EXTRA_STREAM = "android.media.EXTRA_VOLUME_STREAM_TYPE"
        const val EXTRA_VOLUME = "android.media.EXTRA_VOLUME_STREAM_VALUE"
        const val EXTRA_VOLUME_BEFORE = "android.media.EXTRA_PREV_VOLUME_STREAM_VALUE"

        /** The audio class's subclass for the interfaces that carry sound. */
        const val AUDIO_STREAMING = 2

        /** The outputs that are the phone's own. */
        val PHONE = setOf(
            AudioDeviceInfo.TYPE_BUILTIN_SPEAKER, AudioDeviceInfo.TYPE_BUILTIN_EARPIECE,
            /* TYPE_BUILTIN_SPEAKER_SAFE */ 24,
        )

        /** Sounds that belong on the DAC, and get it once Stash is paused. */
        val OTHERS = setOf(
            AudioAttributes.USAGE_MEDIA, AudioAttributes.USAGE_GAME, AudioAttributes.USAGE_VOICE_COMMUNICATION,
        )

        fun AudioDeviceInfo.isBluetooth(): Boolean = type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP ||
            type == /* TYPE_HEARING_AID */ 23 || type == /* TYPE_BLE_HEADSET */ 26
        const val OURS_WAIT_MS = 1_000L
    }
}
