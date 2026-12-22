package com.stash.core.media.output.usb

import android.app.PendingIntent
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import com.google.common.collect.ImmutableList
import com.google.common.truth.Truth.assertThat
import io.mockk.every
import io.mockk.mockk
import kotlin.concurrent.thread
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.AudioDeviceInfoBuilder

/** Android's media volume as [AndroidDacHost] hears of it and sets it. The words are the ones the system sends. */
@RunWith(RobolectricTestRunner::class)
// Where music goes can be asked from Android 13 on. Not a newer one: every version more is another copy of Android in the
// memory all of this module's tests share.
@Config(sdk = [33])
class AndroidDacHostTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val audio = context.getSystemService(AudioManager::class.java)
    private val host = AndroidDacHost(context)
    private val moves = mutableListOf<VolumeMove>()
    private val top = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)

    @Before fun setUp() {
        host.onVolume = { moves += it }
        musicGoesTo(AudioDeviceInfo.TYPE_USB_HEADSET)
    }

    private fun musicGoesTo(type: Int) = shadowOf(audio).setAudioDevicesForAttributes(
        AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build(),
        ImmutableList.of(AudioDeviceInfoBuilder.newBuilder().setType(type).build()),
    )

    /** From a thread that isn't the main one, as the DAC's own: it waits for the main one. */
    private fun ours(ours: Boolean) {
        val told = thread { host.dacIsOurs(ours) }
        while (told.isAlive) shadowOf(Looper.getMainLooper()).idle()
    }

    /** The listener moves the volume, and the system says so. */
    private fun turned(from: Int, to: Int) {
        audio.setStreamVolume(AudioManager.STREAM_MUSIC, to, 0)
        say(from, to)
    }

    private fun say(from: Int, to: Int, stream: Int = AudioManager.STREAM_MUSIC) = send(
        Intent("android.media.VOLUME_CHANGED_ACTION")
            .putExtra("android.media.EXTRA_VOLUME_STREAM_TYPE", stream)
            .putExtra("android.media.EXTRA_VOLUME_STREAM_VALUE", to)
            .putExtra("android.media.EXTRA_PREV_VOLUME_STREAM_VALUE", from),
    )

    private fun sayMuted(muted: Boolean) = send(
        Intent("android.media.STREAM_MUTE_CHANGED_ACTION")
            .putExtra("android.media.EXTRA_VOLUME_STREAM_TYPE", AudioManager.STREAM_MUSIC)
            .putExtra("android.media.EXTRA_STREAM_VOLUME_MUTED", muted),
    )

    private fun send(intent: Intent) {
        context.sendBroadcast(intent)
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun show(level: Int?) {
        host.showLevel { level }
        shadowOf(Looper.getMainLooper()).idle()
    }

    private val now get() = audio.getStreamVolume(AudioManager.STREAM_MUSIC)

    @Test fun `the media volume is followed while the DAC is Stash's, and only then`() {
        turned(4, 5)
        assertThat(moves).isEmpty()
        ours(true)
        turned(5, 6)
        say(6, 7, stream = AudioManager.STREAM_RING)
        assertThat(moves).containsExactly(VolumeMove(5, 6, top, ofDac = true))
        ours(true) // told twice, heard once
        turned(6, 7)
        assertThat(moves).hasSize(2)
        ours(false)
        turned(7, 8)
        assertThat(moves).hasSize(2)
    }

    /** Android passes on only the newest word when several wait, and a held key is quicker than they are. */
    @Test fun `what is heard late or only in part is still all that was done`() {
        audio.setStreamVolume(AudioManager.STREAM_MUSIC, 5, 0)
        ours(true)
        turned(7, 8) // the words on 6 and 7 never came
        assertThat(moves).containsExactly(VolumeMove(5, 8, top, ofDac = true))

        audio.setStreamVolume(AudioManager.STREAM_MUSIC, 6, 0)
        say(8, 7)
        say(7, 6)
        assertThat(moves).containsExactly(VolumeMove(5, 8, top, ofDac = true), VolumeMove(8, 6, top, ofDac = true)).inOrder()
    }

    @Test fun `the volume of the output Android changed to is not the listener's doing, a press there is`() {
        audio.setStreamVolume(AudioManager.STREAM_MUSIC, 12, 0)
        ours(true)
        musicGoesTo(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER)
        audio.setStreamVolume(AudioManager.STREAM_MUSIC, 4, 0) // the speaker's own
        say(12, 12)
        assertThat(moves).isEmpty()
        musicGoesTo(AudioDeviceInfo.TYPE_USB_HEADSET)
        turned(12, 11) // quieter, although 4 was seen last
        assertThat(moves).containsExactly(VolumeMove(12, 11, top, ofDac = true))
    }

    @Test fun `what Stash sets itself isn't the listener's`() {
        audio.setStreamVolume(AudioManager.STREAM_MUSIC, top, 0)
        ours(true)
        show(20)
        val shown = AndroidVolume.indexAt(20, top)
        assertThat(now).isEqualTo(shown)
        say(top, shown) // the system says so to everybody
        assertThat(moves).isEmpty()
        turned(shown, shown + 1)
        assertThat(moves).containsExactly(VolumeMove(shown, shown + 1, top, ofDac = true))
    }

    @Test fun `a press just before Stash sets the volume is not lost`() {
        audio.setStreamVolume(AudioManager.STREAM_MUSIC, 12, 0)
        ours(true)
        audio.setStreamVolume(AudioManager.STREAM_MUSIC, 11, 0) // no word of it yet
        show(5)
        assertThat(moves).containsExactly(VolumeMove(12, 11, top, ofDac = true))
        assertThat(now).isEqualTo(AndroidVolume.indexAt(5, top))
        say(12, 11)
        say(11, now)
        assertThat(moves).hasSize(1)
    }

    @Test fun `the volume of Bluetooth headphones is not touched, and said to be another`() {
        musicGoesTo(AudioDeviceInfo.TYPE_BLUETOOTH_A2DP)
        audio.setStreamVolume(AudioManager.STREAM_MUSIC, 5, 0)
        ours(true)
        show(40)
        assertThat(now).isEqualTo(5)
        turned(5, 6)
        assertThat(moves).containsExactly(VolumeMove(5, 6, top, ofDac = false))
        moves.clear()
        assertThat(host.turnVolume(louder = true) { 40 }).isFalse()
        assertThat(host.step()).isNull()
        assertThat(now).isEqualTo(6)
        assertThat(moves).isEmpty()
    }

    @Test fun `a turn is one step of the media volume, heard of at once and only once`() {
        audio.setStreamVolume(AudioManager.STREAM_MUSIC, 5, 0)
        ours(true)
        val level = AndroidVolume.levelAt(5, top)
        assertThat(host.turnVolume(louder = true) { level }).isTrue()
        assertThat(host.step()).isEqualTo(VolumeStep(6, top))
        assertThat(moves).containsExactly(VolumeMove(5, 6, top, ofDac = true))
        say(5, 6) // as the system does then
        assertThat(moves).hasSize(1)
        // Pressed quickly, with the words on it still to come.
        host.turnVolume(louder = false) { AndroidVolume.levelAt(6, top) }
        host.turnVolume(louder = false) { AndroidVolume.levelAt(5, top) }
        say(6, 5)
        say(5, 4)
        assertThat(moves.drop(1)).containsExactly(VolumeMove(6, 5, top, ofDac = true), VolumeMove(5, 4, top, ofDac = true)).inOrder()
    }

    @Test fun `a turn starts from the DAC's level, wherever the media volume stood`() {
        audio.setStreamVolume(AudioManager.STREAM_MUSIC, top, 0)
        ours(true)
        host.turnVolume(louder = true) { 10 }
        val shown = AndroidVolume.indexAt(10, top)
        assertThat(now).isEqualTo(shown + 1)
        assertThat(moves).containsExactly(VolumeMove(shown, shown + 1, top, ofDac = true))
    }

    @Test fun `an unplugged DAC is heard of by its name, whoever has it`() {
        val gone = mutableListOf<String>()
        host.onUnplugged = { gone += it }
        val device = mockk<UsbDevice>(relaxed = true) { every { deviceName } returns "/dev/bus/usb/001/002" }
        send(Intent(UsbManager.ACTION_USB_DEVICE_DETACHED).putExtra(UsbManager.EXTRA_DEVICE, device))
        send(Intent(UsbManager.ACTION_USB_DEVICE_DETACHED))
        assertThat(gone).containsExactly("/dev/bus/usb/001/002")
    }

    /** The same phone with [service] in the place of its own. */
    private fun phoneWith(name: String, service: Any): Context = object : ContextWrapper(context) {
        override fun getSystemService(asked: String): Any? = if (asked == name) service else super.getSystemService(asked)
    }

    /** Samsung's phones put the question up each time an app goes above the "safe" volume, on every song then. */
    @Test fun `a volume Android wants confirmed is asked for once, until it has been`() {
        var at = 3
        var confirmed = false
        val asked = mutableListOf<Int>()
        val careful = mockk<AudioManager>(relaxed = true) {
            every { getStreamMaxVolume(any()) } returns 15
            every { getStreamVolume(any()) } answers { at }
            every { getAudioDevicesForAttributes(any()) } returns
                listOf(AudioDeviceInfoBuilder.newBuilder().setType(AudioDeviceInfo.TYPE_USB_HEADSET).build())
            every { setStreamVolume(any(), any(), any()) } answers {
                asked += secondArg<Int>()
                if (confirmed || secondArg<Int>() <= 9) at = secondArg()
            }
        }
        val phone = AndroidDacHost(phoneWith(Context.AUDIO_SERVICE, careful))
        fun show(step: Int) {
            phone.showLevel { AndroidVolume.levelAt(step, 15) }
            shadowOf(Looper.getMainLooper()).idle()
        }
        repeat(3) { show(12) }
        assertThat(asked).containsExactly(12)
        show(8) // quieter needs nobody's word
        assertThat(at).isEqualTo(8)
        show(12)
        assertThat(asked).containsExactly(12, 8).inOrder()
        confirmed = true
        at = 12 // the listener's own press, and their yes
        show(14)
        assertThat(at).isEqualTo(14)
    }

    @Test fun `the listener's answer is told as it was given, whatever Android makes of it`() {
        val device = mockk<UsbDevice>(relaxed = true) {
            every { deviceName } returns "/dev/bus/usb/001/002"
            every { interfaceCount } returns 1
            every { getInterface(0) } returns mockk {
                every { interfaceClass } returns UsbConstants.USB_CLASS_AUDIO
                every { interfaceSubclass } returns 2
                every { endpointCount } returns 1
                every { getEndpoint(0) } returns mockk {
                    every { type } returns UsbConstants.USB_ENDPOINT_XFER_ISOC
                    every { direction } returns UsbConstants.USB_DIR_OUT
                }
            }
        }
        var yes = false
        val usb = mockk<UsbManager>(relaxed = true) {
            every { deviceList } returns hashMapOf("/dev/bus/usb/001/002" to device)
            every { hasPermission(device) } returns false // microphone access is off, say
            every { requestPermission(device, any()) } answers {
                secondArg<PendingIntent>().send(context, 0, Intent().putExtra(UsbManager.EXTRA_PERMISSION_GRANTED, yes))
            }
        }
        val phone = AndroidDacHost(phoneWith(Context.USB_SERVICE, usb))
        val dac = phone.attached()!!
        val told = mutableListOf<Boolean>()
        for (answer in listOf(false, true)) {
            yes = answer
            phone.ask(dac) { told += it }
            shadowOf(Looper.getMainLooper()).idle()
        }
        assertThat(told).containsExactly(false, true).inOrder()
        assertThat(phone.allowed(dac)).isFalse()
    }

    @Test fun `without a level there is nothing to show`() {
        audio.setStreamVolume(AudioManager.STREAM_MUSIC, 5, 0)
        ours(true)
        show(null)
        assertThat(now).isEqualTo(5)
    }

    @Test fun `muted is silent, and unmuted is where it was`() {
        audio.setStreamVolume(AudioManager.STREAM_MUSIC, 5, 0)
        ours(true)
        audio.setStreamVolume(AudioManager.STREAM_MUSIC, 0, 0) // what Android says of a muted stream
        sayMuted(true)
        audio.setStreamVolume(AudioManager.STREAM_MUSIC, 5, 0)
        sayMuted(false)
        assertThat(moves).containsExactly(VolumeMove(5, 0, top, ofDac = true), VolumeMove(0, 5, top, ofDac = true)).inOrder()
    }
}
