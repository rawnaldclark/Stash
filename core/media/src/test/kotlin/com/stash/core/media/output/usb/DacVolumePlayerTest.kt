package com.stash.core.media.output.usb

import android.os.Looper
import androidx.media3.common.DeviceInfo
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.SimpleBasePlayer
import com.google.common.collect.ImmutableList
import com.google.common.truth.Truth.assertThat
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import com.stash.core.media.output.MixerDecision
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** The volume keys while Stash has the DAC. */
@RunWith(RobolectricTestRunner::class)
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
class DacVolumePlayerTest {
    private class Phone : SimpleBasePlayer(Looper.getMainLooper()) {
        var paused = 0
        override fun getState(): State = State.Builder()
            .setAvailableCommands(Player.Commands.Builder().addAll(Player.COMMAND_PLAY_PAUSE, Player.COMMAND_GET_TIMELINE).build())
            .setPlaylist(ImmutableList.of(MediaItemData.Builder("one").setMediaItem(MediaItem.Builder().setMediaId("1").build()).build()))
            .setPlaybackState(Player.STATE_READY)
            .setPlayWhenReady(true, Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST)
            .build()
        override fun handleSetPlayWhenReady(playWhenReady: Boolean): ListenableFuture<*> {
            paused++
            return Futures.immediateVoidFuture()
        }
    }

    private val host = FakeHost()
    private val dac = ExclusiveDac(host, FakeLevels(), { host.now }, CoroutineScope(Dispatchers.Unconfined), ownThread = false)
    private val phone = Phone()
    private val player = DacVolumePlayer(phone, dac)

    private fun takeDac() {
        val yes = dac.answer(48_000, 2) as ExclusiveDac.Answer.Yes
        dac.stream(MixerDecision.Exclusive(yes.dac, yes.format), 0).play()
        dac.runPending()
        player.volumeChanged()
    }

    @Test fun `without the DAC it is the phone's player and nothing else`() {
        assertThat(player.deviceInfo.playbackType).isEqualTo(DeviceInfo.PLAYBACK_TYPE_LOCAL)
        assertThat(player.isCommandAvailable(Player.COMMAND_ADJUST_DEVICE_VOLUME_WITH_FLAGS)).isFalse()
        assertThat(DacVolumePlayer.isUsbDac(player.deviceInfo)).isFalse()
    }

    @Test fun `with the DAC the keys move the DAC's volume, one level each`() {
        takeDac()
        assertThat(player.deviceInfo.playbackType).isEqualTo(DeviceInfo.PLAYBACK_TYPE_REMOTE)
        assertThat(player.deviceInfo.maxVolume).isEqualTo(DacVolume.TOP)
        assertThat(DacVolumePlayer.isUsbDac(player.deviceInfo)).isTrue()
        assertThat(player.deviceVolume).isEqualTo(FakeStream.FIRST_LEVEL)

        player.increaseDeviceVolume(0)
        player.increaseDeviceVolume(0)
        player.decreaseDeviceVolume(0)
        assertThat(player.deviceVolume).isEqualTo(FakeStream.FIRST_LEVEL + 1)
        player.setDeviceVolume(12, 0)
        assertThat(player.deviceVolume).isEqualTo(12)
        assertThat(dac.volume.value?.level).isEqualTo(12)
        player.setDeviceMuted(true, 0)
        assertThat(player.deviceVolume).isEqualTo(0)
        assertThat(player.isDeviceMuted).isTrue()
    }

    @Test fun `everything but the volume still reaches the phone's player`() {
        takeDac()
        player.pause()
        assertThat(phone.paused).isEqualTo(1)
        assertThat(player.currentMediaItem?.mediaId).isEqualTo("1")
    }

    @Test fun `a cast speaker and a computer are not taken for the DAC`() {
        for (range in listOf(20, 100)) {
            val elsewhere = DeviceInfo.Builder(DeviceInfo.PLAYBACK_TYPE_REMOTE).setMaxVolume(range).build()
            assertThat(DacVolumePlayer.isUsbDac(elsewhere)).isFalse()
        }
    }
}
