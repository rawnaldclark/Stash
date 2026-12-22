package com.stash.core.media.output.usb

import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import com.google.common.collect.ImmutableList
import com.google.common.truth.Truth.assertThat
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
        audio.setStreamVolume(AudioManager.STREAM_MUSIC, 5, 0)
        say(5, 6)
        assertThat(moves).isEmpty()
        ours(true)
        say(5, 6)
        say(6, 7, stream = AudioManager.STREAM_RING)
        assertThat(moves).containsExactly(VolumeMove(5, 6, top, ofDac = true))
        ours(true) // told twice, heard once
        say(6, 7)
        assertThat(moves).hasSize(2)
        ours(false)
        say(7, 8)
        assertThat(moves).hasSize(2)
    }

    @Test fun `what Stash sets itself isn't the listener's`() {
        audio.setStreamVolume(AudioManager.STREAM_MUSIC, top, 0)
        ours(true)
        show(20)
        val shown = AndroidVolume.indexAt(20, top)
        assertThat(now).isEqualTo(shown)
        say(top, shown) // the system says so to everybody
        assertThat(moves).isEmpty()
        say(shown, shown + 1)
        assertThat(moves).containsExactly(VolumeMove(shown, shown + 1, top, ofDac = true))
    }

    @Test fun `the volume of Bluetooth headphones is not touched, and said to be another`() {
        musicGoesTo(AudioDeviceInfo.TYPE_BLUETOOTH_A2DP)
        audio.setStreamVolume(AudioManager.STREAM_MUSIC, 5, 0)
        ours(true)
        show(40)
        assertThat(now).isEqualTo(5)
        say(5, 6)
        assertThat(moves).containsExactly(VolumeMove(5, 6, top, ofDac = false))
    }

    @Test fun `a turn is one step of the media volume, and heard of like the listener's own`() {
        audio.setStreamVolume(AudioManager.STREAM_MUSIC, 5, 0)
        ours(true)
        host.turnVolume(louder = true)
        assertThat(now).isEqualTo(6)
        say(5, 6) // as the system does then
        assertThat(moves).containsExactly(VolumeMove(5, 6, top, ofDac = true))
        host.turnVolume(louder = false)
        host.turnVolume(louder = false)
        assertThat(now).isEqualTo(4)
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
        sayMuted(true)
        sayMuted(false)
        assertThat(moves).containsExactly(VolumeMove(5, 0, top, ofDac = true), VolumeMove(0, 5, top, ofDac = true)).inOrder()
    }
}
