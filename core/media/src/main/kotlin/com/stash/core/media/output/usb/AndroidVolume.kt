package com.stash.core.media.output.usb

import kotlin.math.roundToInt

/**
 * Android's own media volume went from step [from] to step [to] of [top] while Stash has the DAC. [ofDac]: it is the
 * volume Android has for its USB output, not the one for the phone's speaker or for Bluetooth headphones.
 */
data class VolumeMove(val from: Int, val to: Int, val top: Int, val ofDac: Boolean)

/**
 * Android's media volume as the volume control of a DAC that Stash drives itself.
 *
 * It does nothing to that DAC by its own power, but it is what the volume keys move on every phone, with the screen off
 * too, and it goes on being the one of the USB output. So the DAC's level follows it: step n of N is the same part of the
 * [DacVolume.TOP] levels. (A media session with a volume of its own, "remote" as for a Cast speaker, isn't a way: phones
 * whose Android has `config_volumeAdjustmentForRemoteGroupSessions` off, Pixels among them, pass it no keys.)
 */
internal object AndroidVolume {
    /** The level that step [index] of [top] stands for. */
    fun levelAt(index: Int, top: Int): Int =
        if (index <= 0 || top <= 0) 0 else (index * DacVolume.TOP / top.toDouble()).roundToInt().coerceIn(1, DacVolume.TOP)

    /** The step that shows [level]. Only the loudest level is at the very top: below it there must be a step left to go up. */
    fun indexAt(level: Int, top: Int): Int = when {
        level <= 0 -> 0
        level >= DacVolume.TOP -> top
        else -> (level * top / DacVolume.TOP.toDouble()).roundToInt().coerceIn(1, maxOf(1, top - 1))
    }

    /**
     * Where the listener's [move] takes a DAC that is at [level].
     *
     * Louder never makes it quieter and quieter never louder, wherever Android's volume stands: it may be out of step,
     * when Android would not take the step Stash gave it. Then, and when it isn't the DAC's volume at all, it goes by one.
     */
    fun moved(level: Int, move: VolumeMove): Int {
        if (move.to <= 0) return 0
        val shown = if (move.ofDac) levelAt(move.to, move.top) else level
        // With more steps than levels, some steps change nothing.
        val between = move.ofDac && move.top > DacVolume.TOP && shown == level
        return when {
            between || move.to == move.from -> level
            move.to > move.from -> if (shown > level) shown else (level + 1).coerceAtMost(DacVolume.TOP)
            else -> if (shown < level) shown else (level - 1).coerceAtLeast(minOf(level, 1))
        }
    }
}
