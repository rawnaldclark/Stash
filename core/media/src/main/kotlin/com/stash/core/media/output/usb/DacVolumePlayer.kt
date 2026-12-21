package com.stash.core.media.output.usb

import androidx.annotation.OptIn
import androidx.media3.common.DeviceInfo
import androidx.media3.common.ForwardingSimpleBasePlayer
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture

/**
 * The phone's player as the media session shows it while Stash's own USB driver has the DAC: everything is the player's
 * own, except the volume, which is the DAC's.
 *
 * Android's volume does nothing to a DAC Stash drives itself, so the volume keys have to come here. Android sends them to
 * a session whose playback is "remote" (as for a Cast speaker), and shows its slider with the session's own range.
 *
 * One instance per service, re-pointed with [rewrap], like [com.stash.core.media.listen.ListenTogetherPlayer].
 */
@OptIn(UnstableApi::class)
class DacVolumePlayer(player: Player, private val dac: ExclusiveDac) : ForwardingSimpleBasePlayer(player) {

    fun rewrap(player: Player) = setPlayer(player)

    /** The DAC's volume moved. Main thread only. */
    fun volumeChanged() = invalidateState()

    override fun getState(): State {
        val state = super.getState()
        val volume = dac.volume.value ?: return state
        return state.buildUpon()
            .setAvailableCommands(state.availableCommands.buildUpon().addAll(*VOLUME_COMMANDS).build())
            .setDeviceInfo(DEVICE)
            .setDeviceVolume(volume.level)
            .setIsDeviceMuted(volume.level == 0)
            .build()
    }

    override fun handleSetDeviceVolume(deviceVolume: Int, flags: Int): ListenableFuture<*> {
        dac.setLevel(deviceVolume)
        return Futures.immediateVoidFuture()
    }

    override fun handleIncreaseDeviceVolume(flags: Int): ListenableFuture<*> = step(+1)

    override fun handleDecreaseDeviceVolume(flags: Int): ListenableFuture<*> = step(-1)

    private fun step(by: Int): ListenableFuture<*> {
        dac.volume.value?.let { dac.setLevel(it.level + by) }
        return Futures.immediateVoidFuture()
    }

    /** Muting is level 0; what it was before isn't kept, so there is nothing to unmute to but the volume keys. */
    override fun handleSetDeviceMuted(muted: Boolean, flags: Int): ListenableFuture<*> {
        if (muted) dac.setLevel(0)
        return Futures.immediateVoidFuture()
    }

    companion object {
        private val DEVICE = DeviceInfo.Builder(DeviceInfo.PLAYBACK_TYPE_REMOTE).setMaxVolume(DacVolume.TOP).build()

        private val VOLUME_COMMANDS = intArrayOf(
            Player.COMMAND_GET_DEVICE_VOLUME,
            Player.COMMAND_SET_DEVICE_VOLUME_WITH_FLAGS,
            Player.COMMAND_ADJUST_DEVICE_VOLUME_WITH_FLAGS,
        )

        /**
         * This "remote" session is the phone's own music on its USB DAC, not a speaker or a computer elsewhere: those have
         * other volume ranges, and a controller in another process sees nothing else to tell them by.
         */
        fun isUsbDac(device: DeviceInfo): Boolean = device == DEVICE
    }
}
