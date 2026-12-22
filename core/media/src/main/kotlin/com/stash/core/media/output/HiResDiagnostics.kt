package com.stash.core.media.output

import android.media.AudioDeviceInfo
import android.media.AudioFormat

/**
 * What Android answered when asked which mixer configurations it offers for a USB output: one line
 * an entry, or the error the question failed with. Kept apart from "an empty list" because the two
 * mean different things to someone reading a report (a phone that offers nothing, against a call
 * that broke), and both used to be planned, shown and logged as the same thing.
 */
internal data class MixerQuery(val deviceId: Int, val entries: List<String>, val error: String?) {
    fun summary(): String = when {
        error != null -> "the question failed ($error)"
        entries.isEmpty() -> "nothing (an empty list)"
        else -> "${entries.size} configuration(s)"
    }
}

/** The words the log and the diagnostics bundle use for the hi-res output. Android's constants only, so it runs on the JVM. */
internal object HiResDiagnostics {

    /**
     * The channel mask Stash's AudioTrack is opened with for [channelCount] channels (Media3's own choice:
     * front left and right for two), or 0 for a count it has no layout for.
     */
    fun trackChannelMask(channelCount: Int): Int = when (channelCount) {
        1 -> AudioFormat.CHANNEL_OUT_MONO
        2 -> AudioFormat.CHANNEL_OUT_STEREO
        3 -> AudioFormat.CHANNEL_OUT_STEREO or AudioFormat.CHANNEL_OUT_FRONT_CENTER
        4 -> AudioFormat.CHANNEL_OUT_QUAD
        5 -> AudioFormat.CHANNEL_OUT_QUAD or AudioFormat.CHANNEL_OUT_FRONT_CENTER
        6 -> AudioFormat.CHANNEL_OUT_5POINT1
        7 -> AudioFormat.CHANNEL_OUT_5POINT1 or AudioFormat.CHANNEL_OUT_BACK_CENTER
        8 -> AudioFormat.CHANNEL_OUT_7POINT1_SURROUND
        else -> 0
    }

    /** "44100 Hz · 24-bit packed · 2 ch (layout 0xc) · bit-perfect". */
    fun entry(sampleRate: Int, pcmEncoding: Int, channelCount: Int, channelMask: Int, channelIndexMask: Int, bitPerfect: Boolean): String {
        val layout = when {
            channelMask != AudioFormat.CHANNEL_INVALID && channelMask != 0 -> "layout 0x${Integer.toHexString(channelMask)}"
            channelIndexMask != AudioFormat.CHANNEL_INVALID && channelIndexMask != 0 -> "by index 0x${Integer.toHexString(channelIndexMask)}"
            else -> "no layout given"
        }
        return "$sampleRate Hz · ${encoding(pcmEncoding)} · $channelCount ch ($layout) · " + if (bitPerfect) "bit-perfect" else "shared"
    }

    fun encoding(pcmEncoding: Int): String = when (pcmEncoding) {
        AudioFormat.ENCODING_PCM_8BIT -> "8-bit"
        AudioFormat.ENCODING_PCM_16BIT -> "16-bit"
        AudioFormat.ENCODING_PCM_24BIT_PACKED -> "24-bit packed"
        AudioFormat.ENCODING_PCM_32BIT -> "32-bit"
        AudioFormat.ENCODING_PCM_FLOAT -> "float (or 8.24 fixed point)"
        else -> "encoding $pcmEncoding"
    }

    /**
     * A USB output as Android describes it: its kind, the maker's product name, and the rates, encodings
     * and channel counts Android lists for it (an empty list means "any", in Android's own words).
     */
    fun device(device: AudioDeviceInfo): String {
        val kind = when (device.type) {
            AudioDeviceInfo.TYPE_USB_HEADSET -> "usb headset"
            AudioDeviceInfo.TYPE_USB_ACCESSORY -> "usb accessory"
            else -> "usb device"
        }
        val name = device.productName?.toString()?.trim().orEmpty().ifEmpty { "no name" }
        return "$kind \"$name\" · rates ${list(device.sampleRates.sorted())} · " +
            "encodings ${list(device.encodings.map(::encoding))} · channels ${list(device.channelCounts.sorted())}"
    }

    private fun list(values: List<Any>): String = if (values.isEmpty()) "any" else values.joinToString(", ")
}
