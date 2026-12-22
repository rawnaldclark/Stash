package com.stash.core.media.output.usb

import android.app.KeyguardManager
import android.app.NotificationManager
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
import android.os.PowerManager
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
    private fun ours(ours: Boolean, host: AndroidDacHost = this.host) {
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

    private fun show(level: Int?, host: AndroidDacHost = this.host) {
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
    private fun phoneWith(vararg services: Pair<String, Any>): Context = object : ContextWrapper(context) {
        override fun getSystemService(asked: String): Any? = services.toMap()[asked] ?: super.getSystemService(asked)
    }

    /**
     * A phone whose media volume keeps Android's own rules (AudioService and SoundDoseHelper): one put at 0 is muted, a
     * muted one reads 0 and comes back as it was, Do Not Disturb lets nobody at it, and above [safe] the listener is asked.
     */
    private inner class Phone(var at: Int, var safe: Int = 15) {
        var muted = false
        var doNotDisturb = false
        var output = AudioDeviceInfo.TYPE_USB_HEADSET

        /** What it was asked to be put at. */
        val asked = mutableListOf<Int>()
        val moves = mutableListOf<VolumeMove>()
        val mutes = mutableListOf<Boolean>()

        /** Nothing Stash asks for is done. */
        var deaf = false

        /** Steps whose loudness Android can't tell: its sound service is starting again. */
        var unknown = emptySet<Int>()
        var fails = false

        /** It has no output at all then. */
        var gone = false

        private val volume = mockk<AudioManager>(relaxed = true) {
            every { getStreamMaxVolume(any()) } returns 15
            every { getStreamVolumeDb(any(), any(), any()) } answers {
                if (fails) throw IllegalStateException("no sound service")
                if (secondArg<Int>() in unknown) Float.NaN else (secondArg<Int>() - 15) * 4f
            }
            every { getStreamVolume(any()) } answers { if (muted || doNotDisturb) 0 else at }
            every { isStreamMute(any()) } answers { muted || doNotDisturb }
            every { getAudioDevicesForAttributes(any()) } answers
                { if (gone) emptyList() else listOf(AudioDeviceInfoBuilder.newBuilder().setType(output).build()) }
            every { getDevices(any()) } returns emptyArray()
            every { setStreamVolume(any(), any(), any()) } answers {
                asked += secondArg<Int>()
                if (!deaf) put(secondArg())
            }
            every { adjustStreamVolume(any(), any(), any()) } answers { if (!deaf) press(secondArg()) }
        }
        private val mode = mockk<NotificationManager>(relaxed = true) {
            every { currentInterruptionFilter } answers {
                if (doNotDisturb) NotificationManager.INTERRUPTION_FILTER_ALARMS else NotificationManager.INTERRUPTION_FILTER_ALL
            }
        }
        val host = AndroidDacHost(phoneWith(Context.AUDIO_SERVICE to volume, Context.NOTIFICATION_SERVICE to mode)).also {
            it.onVolume = { move -> moves += move }
            it.onMuted = { on -> mutes += on }
        }

        fun put(to: Int) {
            if (doNotDisturb || to > safe) return
            at = to
            muted = to == 0
        }

        private fun press(direction: Int) {
            if (doNotDisturb) return
            if (direction == AudioManager.ADJUST_UNMUTE) muted = false
            if (direction == AudioManager.ADJUST_LOWER) at = maxOf(0, at - 1)
            if (direction == AudioManager.ADJUST_RAISE && at < safe) {
                at++
                muted = false
            }
        }

        /** The listener or Android itself moves it, and the system says so. */
        fun goesTo(to: Int) {
            val from = at
            put(to)
            say(from, to)
        }
    }

    /** Samsung's phones put the question up each time an app goes above the "safe" volume, on every song then. */
    @Test fun `a volume Android wants confirmed is asked for once, and stands as high as it may until it has been`() {
        val phone = Phone(at = 3, safe = 9)
        ours(true, phone.host)
        fun showStep(step: Int) = show(AndroidVolume.levelAt(step, 15), phone.host)
        repeat(3) { showStep(12) }
        // Up to the last one it takes; and that again, or a yes would have Android go to the one it refused.
        assertThat(phone.asked).containsExactly(12, 4, 5, 6, 7, 8, 9, 10, 9).inOrder()
        showStep(8) // quieter needs nobody's word
        assertThat(phone.at).isEqualTo(8)
        showStep(12)
        assertThat(phone.at).isEqualTo(9)
        assertThat(phone.asked.drop(9)).containsExactly(8, 9).inOrder()
        assertThat(phone.moves).isEmpty()
        phone.safe = 15
        phone.goesTo(13) // the listener's own, and their yes
        assertThat(phone.moves).containsExactly(VolumeMove(9, 13, 15, ofDac = true))
        showStep(14)
        assertThat(phone.at).isEqualTo(14)
    }

    /** The DAC went to full volume with the yes to that question: from 9 of 15 to 12 is worth many decibels. */
    @Test fun `the step Android makes up for after the listener's yes is not the listener's doing`() {
        val phone = Phone(at = 9, safe = 9)
        ours(true, phone.host)
        show(32, phone.host)
        phone.safe = 15
        phone.goesTo(12)
        assertThat(phone.moves).containsExactly(VolumeMove(12, 12, 15, ofDac = true)) // to where it is: Stash shows the level
        phone.goesTo(13)
        assertThat(phone.moves.last()).isEqualTo(VolumeMove(12, 13, 15, ofDac = true))
    }

    @Test fun `a key pressed in Stash is known to be the listener's, wherever it ends`() {
        val phone = Phone(at = 9, safe = 9)
        ours(true, phone.host)
        show(26, phone.host) // 10 of 15, which is refused
        phone.safe = 15
        assertThat(phone.host.turnVolume(louder = true) { 26 }).isTrue()
        assertThat(phone.moves).containsExactly(VolumeMove(10, 11, 15, ofDac = true))
    }

    @Test fun `a mute key silences the DAC and is no move, and neither is the end of it`() {
        val phone = Phone(at = 5)
        ours(true, phone.host)
        phone.muted = true
        sayMuted(true)
        assertThat(phone.mutes).containsExactly(false, true).inOrder()
        show(13, phone.host) // a new song
        assertThat(phone.muted).isTrue()
        phone.muted = false
        sayMuted(false)
        assertThat(phone.mutes).containsExactly(false, true, false).inOrder()
        assertThat(phone.moves).isEmpty()
        // Muted, and a press louder: the move is told first, and is worth a press.
        phone.muted = true
        sayMuted(true)
        assertThat(phone.host.turnVolume(louder = true) { 13 }).isTrue()
        assertThat(phone.moves).containsExactly(VolumeMove(5, 6, 15, ofDac = true))
        assertThat(phone.mutes.last()).isFalse()
    }

    @Test fun `put at 0 by the listener it is a level like any other`() {
        val phone = Phone(at = 5)
        ours(true, phone.host)
        phone.goesTo(0)
        sayMuted(true) // Android's second word on it
        assertThat(phone.moves).containsExactly(VolumeMove(5, 0, 15, ofDac = true))
        phone.goesTo(1)
        sayMuted(false)
        assertThat(phone.moves.last()).isEqualTo(VolumeMove(0, 1, 15, ofDac = true))
        assertThat(phone.mutes.last()).isFalse()
    }

    /** The DAC went to full volume when it ended: a volume that comes back from 0 looks like one turned up. */
    @Test fun `Do Not Disturb silences the DAC for as long as it lasts, and is no move`() {
        val phone = Phone(at = 8)
        ours(true, phone.host)
        phone.doNotDisturb = true
        sayMuted(true)
        show(20, phone.host)
        for (louder in listOf(true, false, true)) assertThat(phone.host.turnVolume(louder) { 20 }).isTrue()
        assertThat(phone.host.step()).isNull() // not known, rather than 0
        assertThat(phone.host.noLouderThan(-30.0)).isFalse()
        phone.doNotDisturb = false
        sayMuted(false)
        assertThat(phone.mutes).containsExactly(false, true, false).inOrder()
        assertThat(phone.moves).isEmpty()
        assertThat(phone.host.step()).isEqualTo(VolumeStep(8, 15))
        assertThat(phone.host.noLouderThan(0.0)).isTrue()
    }

    @Test fun `a song that takes the DAC is heard although the volume was muted, but not during Do Not Disturb`() {
        val phone = Phone(at = 8).apply { muted = true }
        ours(true, phone.host)
        assertThat(phone.muted).isFalse()
        assertThat(phone.mutes).containsExactly(false)
        ours(false, phone.host)

        val quiet = Phone(at = 8).apply { doNotDisturb = true }
        ours(true, quiet.host)
        assertThat(quiet.mutes).containsExactly(true)
        quiet.doNotDisturb = false
        sayMuted(false)
        assertThat(quiet.mutes).containsExactly(true, false).inOrder()
        assertThat(quiet.moves).isEmpty()
    }

    /** Muted, it reads 0 wherever it stands. The DAC back with Android, the end of the mute could be far louder than it was. */
    @Test fun `a muted volume can't be brought down yet, and its end is told although the DAC is Android's again`() {
        val phone = Phone(at = 12)
        ours(true, phone.host)
        phone.muted = true
        sayMuted(true)
        assertThat(phone.host.noLouderThan(-200.0)).isFalse()
        ours(false, phone.host)
        assertThat(phone.host.noLouderThan(-200.0)).isFalse()
        assertThat(phone.asked).isEmpty()
        phone.muted = false
        sayMuted(false)
        assertThat(phone.mutes.last()).isFalse()
        assertThat(phone.host.noLouderThan(-200.0)).isTrue()
        assertThat(phone.at).isEqualTo(1)
        // Its moves are told no more.
        phone.goesTo(5)
        assertThat(phone.moves).isEmpty()
    }

    @Test fun `put at 0 by the listener it is as low as it goes, and what they do next is theirs`() {
        val phone = Phone(at = 5)
        ours(true, phone.host)
        phone.goesTo(0)
        sayMuted(true)
        assertThat(phone.host.noLouderThan(Double.NEGATIVE_INFINITY)).isTrue()
        assertThat(phone.asked).isEmpty()
    }

    /** Where Android loses sight of the DAC meanwhile, its volume for it stands where it stood, however low the DAC went. */
    @Test fun `silence on the DAC is not silence in Android, unless its volume for the DAC was seen at 0`() {
        val phone = Phone(at = 9)
        ours(true, phone.host)
        phone.output = AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
        phone.goesTo(0) // the speaker's
        phone.output = AudioDeviceInfo.TYPE_USB_HEADSET
        phone.at = 9
        assertThat(phone.host.noLouderThan(Double.NEGATIVE_INFINITY)).isFalse()
        phone.muted = false
        assertThat(phone.host.noLouderThan(Double.NEGATIVE_INFINITY)).isTrue()
        assertThat(phone.at).isEqualTo(0)
    }

    @Test fun `a volume Android would not bring down is still too loud`() {
        val phone = Phone(at = 12).apply { deaf = true }
        assertThat(phone.host.noLouderThan(-200.0)).isFalse()
        phone.deaf = false
        assertThat(phone.host.noLouderThan(-200.0)).isTrue()
        assertThat(phone.at).isEqualTo(1)
    }

    /** Its sound service had failed when the DAC was pulled out, and knew no volume yet when it was plugged in again. */
    @Test fun `a volume whose loudness Android can't tell is not taken for quiet`() {
        val phone = Phone(at = 12)
        phone.unknown = (0..15).toSet()
        assertThat(phone.host.noLouderThan(-20.0)).isFalse()
        phone.unknown = setOf(11) // it fails in the middle
        assertThat(phone.host.noLouderThan(-20.0)).isFalse()
        phone.unknown = emptySet()
        phone.fails = true
        assertThat(phone.host.noLouderThan(-20.0)).isFalse()
        assertThat(phone.asked).isEmpty()
        phone.fails = false
        assertThat(phone.host.noLouderThan(-20.0)).isTrue()
        assertThat(phone.at).isEqualTo(10)
    }

    @Test fun `what is seen of the volume while Android has no output says nothing about the next press`() {
        val phone = Phone(at = 9)
        ours(true, phone.host)
        phone.gone = true
        phone.at = 5
        show(null, phone.host)
        phone.at = 4
        say(5, 4) // a press all the same: it counts
        phone.gone = false
        phone.at = 7 // it was 9, and the word on the press is late
        show(null, phone.host)
        assertThat(phone.moves).containsExactly(VolumeMove(5, 4, 15, ofDac = false), VolumeMove(9, 7, 15, ofDac = true)).inOrder()
        // Louder is not to come late: who knows what was pressed since.
        phone.gone = true
        show(null, phone.host)
        phone.gone = false
        phone.at = 8
        show(null, phone.host)
        assertThat(phone.moves).hasSize(2)
        phone.goesTo(9)
        assertThat(phone.moves.last()).isEqualTo(VolumeMove(8, 9, 15, ofDac = true))
        phone.gone = true
        show(null, phone.host)
        phone.gone = false
        phone.goesTo(10) // the first thing heard afterwards is a press
        assertThat(phone.moves.last()).isEqualTo(VolumeMove(9, 10, 15, ofDac = true))
    }

    @Test fun `with no output at all the music goes neither to the DAC nor to the phone`() {
        musicGoesTo(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER)
        assertThat(host.androidPlaysToPhone()).isTrue()
        shadowOf(audio).setAudioDevicesForAttributes(
            AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build(),
            ImmutableList.of(),
        )
        assertThat(host.androidPlaysToPhone()).isFalse()
        assertThat(host.androidPlaysToDac()).isFalse()
    }

    @Test fun `on an output not seen before the newest word counts, and never as more than a press louder`() {
        val phone = Phone(at = 9)
        ours(true, phone.host)
        phone.output = AudioDeviceInfo.TYPE_BLUETOOTH_A2DP
        phone.at = 2
        say(5, 4) // overtaken
        assertThat(phone.moves).isEmpty()
        say(4, 2)
        assertThat(phone.moves).containsExactly(VolumeMove(4, 2, 15, ofDac = false))

        phone.output = AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
        phone.at = 12
        say(3, 12) // what Android does when it changes over
        assertThat(phone.moves).hasSize(1)
    }

    @Test fun `with another output's volume muted, louder in Stash ends that and quieter leaves it`() {
        val phone = Phone(at = 5).apply { output = AudioDeviceInfo.TYPE_BLUETOOTH_A2DP }
        ours(true, phone.host)
        phone.muted = true
        sayMuted(true)
        assertThat(phone.host.turnVolume(louder = false) { 20 }).isTrue()
        assertThat(phone.muted).isTrue()
        assertThat(phone.host.turnVolume(louder = true) { 20 }).isTrue()
        assertThat(phone.muted).isFalse()
        assertThat(phone.mutes).containsExactly(false, true, false).inOrder()
        assertThat(phone.host.turnVolume(louder = true) { 20 }).isFalse() // from here on the DAC's level alone
        assertThat(phone.at).isEqualTo(5)
        assertThat(phone.moves).isEmpty()
    }

    @Test fun `where Android's volume has no quieter left, the DAC is told to do it by itself`() {
        val phone = Phone(at = 0).apply { deaf = true }
        ours(true, phone.host)
        assertThat(phone.host.turnVolume(louder = false) { 32 }).isFalse()
        assertThat(phone.host.turnVolume(louder = true) { 32 }).isTrue() // for Android to allow
        assertThat(phone.asked).doesNotContain(0) // which would mute it
        phone.deaf = false
        assertThat(phone.host.turnVolume(louder = false) { 32 }).isFalse() // it is not asked again for that
        assertThat(phone.host.turnVolume(louder = true) { 32 }).isTrue()
        assertThat(phone.moves).containsExactly(VolumeMove(12, 13, 15, ofDac = true))
        assertThat(phone.host.turnVolume(louder = false) { 35 }).isTrue()
        assertThat(phone.moves.last()).isEqualTo(VolumeMove(13, 12, 15, ofDac = true))
    }

    private fun usbDac() = mockk<UsbDevice>(relaxed = true) {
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

    @Test fun `the listener's answer is told as it was given, whatever Android makes of it`() {
        val device = usbDac()
        var yes = false
        val usb = mockk<UsbManager>(relaxed = true) {
            every { deviceList } returns hashMapOf("/dev/bus/usb/001/002" to device)
            every { hasPermission(device) } returns false // microphone access is off, say
            every { requestPermission(device, any()) } answers {
                secondArg<PendingIntent>().send(context, 0, Intent().putExtra(UsbManager.EXTRA_PERMISSION_GRANTED, yes))
            }
        }
        val phone = AndroidDacHost(phoneWith(Context.USB_SERVICE to usb))
        val dac = phone.attached()!!
        val told = mutableListOf<Boolean>()
        for (answer in listOf(false, true)) {
            yes = answer
            assertThat(phone.ask(dac) { told += it }).isTrue()
            shadowOf(Looper.getMainLooper()).idle()
        }
        assertThat(told).containsExactly(false, true).inOrder()
        assertThat(phone.allowed(dac)).isFalse()
    }

    @Test fun `a question that was not put up is said not to be`() {
        val devices = hashMapOf("/dev/bus/usb/001/002" to usbDac())
        val usb = mockk<UsbManager>(relaxed = true) {
            every { deviceList } returns devices
            every { requestPermission(any<UsbDevice>(), any()) } throws SecurityException("not for you")
        }
        val phone = AndroidDacHost(phoneWith(Context.USB_SERVICE to usb))
        val dac = phone.attached()!!
        assertThat(phone.ask(dac) { error("nobody was asked") }).isFalse()
        devices.clear() // pulled out in this very moment
        assertThat(phone.ask(dac) { error("nobody was asked") }).isFalse()
    }

    @Test fun `a question is seen where the screen is on and not locked`() {
        val lock = shadowOf(context.getSystemService(KeyguardManager::class.java))
        val power = shadowOf(context.getSystemService(PowerManager::class.java))
        for (on in listOf(true, false)) for (locked in listOf(true, false)) {
            power.turnScreenOn(on)
            lock.setKeyguardLocked(locked)
            assertThat(host.screenInUse()).isEqualTo(on && !locked)
        }
    }

    @Test fun `without a level there is nothing to show`() {
        audio.setStreamVolume(AudioManager.STREAM_MUSIC, 5, 0)
        ours(true)
        show(null)
        assertThat(now).isEqualTo(5)
    }
}
