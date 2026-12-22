package com.stash.core.media.output.usb

import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Android's own media volume went from step [from] to step [to] of [top] while Stash has the DAC. [ofDac]: it is the
 * volume Android has for its USB output, not the one for the phone's speaker or for Bluetooth headphones.
 */
data class VolumeMove(val from: Int, val to: Int, val top: Int, val ofDac: Boolean)

/** Android's media volume at step [at] of [top]. */
data class VolumeStep(val at: Int, val top: Int)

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

    /** Step [index] of [top] says [level]: it stands for it, or is the nearest there is. */
    fun shows(index: Int, level: Int, top: Int): Boolean = levelAt(index, top) == level || indexAt(level, top) == index

    /** How many levels one press of a volume key is worth on a phone with [top] steps. */
    fun press(top: Int): Int = maxOf(1, (DacVolume.TOP / maxOf(1, top).toDouble()).roundToInt())

    /**
     * Where the listener's [move] takes a DAC that is at [level].
     *
     * Where Android's volume showed the level, the level goes where the listener put it. It may be out of step: Android
     * would not take the step Stash gave it, or the level was still on its way up when they turned back. Then the level
     * goes as far as the slider went, from where it is: up to where the slider stands could be far too loud. Nor does it go
     * further than there, or than a press where the slider stands lower still: one that comes up from far below the level,
     * because Android lets go of it, says nothing by how far it came. One that has come to show the level asks for nothing.
     * Quieter is at least as quiet as the slider says. The volume of another output says no more than "louder" or
     * "quieter", one press.
     */
    fun moved(level: Int, move: VolumeMove): Int {
        if (move.to <= 0) return 0
        if (move.to == move.from) return level
        val louder = move.to > move.from
        val put = levelAt(move.to, move.top)
        val press = press(move.top)
        val far = if (move.ofDac) maxOf(1, abs(put - levelAt(move.from, move.top))) else press
        val asFar = if (louder) (level + far).coerceAtMost(DacVolume.TOP) else (level - far).coerceAtLeast(minOf(level, 1))
        val inStep = shows(move.from, level, move.top)
        return when {
            !move.ofDac -> asFar
            !louder -> minOf(if (inStep) level else asFar, put)
            inStep -> maxOf(level, put)
            shows(move.to, level, move.top) -> level
            else -> minOf(asFar, maxOf(level + press, put))
        }
    }
}
