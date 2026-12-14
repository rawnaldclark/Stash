package com.stash.core.model.bluetooth

/*
 * The numbers of `android.bluetooth.BluetoothCodecConfig` (AOSP, packages/modules/Bluetooth), as far as this
 * feature needs them. The SDK stubs only carry the public ones.
 */

/** Codec types: `SOURCE_CODEC_TYPE_*`. Anything else is a vendor number, kept as-is. */
object BluetoothCodecTypes {
    const val SBC = 0
    const val AAC = 1
    const val APTX = 2
    const val APTX_HD = 3
    const val LDAC = 4
    const val LC3 = 5
    const val OPUS = 6
}

/** Sample rates: `SAMPLE_RATE_*`. Each is one bit, so what a device supports arrives as a bitmask of them. */
object BluetoothSampleRates {
    const val SR_44100 = 1
    const val SR_48000 = 2
    const val SR_88200 = 4
    const val SR_96000 = 8
    const val SR_176400 = 16
    const val SR_192000 = 32
    /** Not in the SDK stubs (`@hide`): what LC3 and Opus take. */
    const val SR_24000 = 64
    const val SR_16000 = 128
}

/** Bit depths: `BITS_PER_SAMPLE_*`. */
object BluetoothBitsPerSample {
    const val B16 = 1
    const val B24 = 2
    const val B32 = 4
}

/** Channel modes: `CHANNEL_MODE_*`. */
object BluetoothChannelModes {
    const val MONO = 1
    const val STEREO = 2
    /** Not in the SDK stubs (`@hide`): left and right encoded as two mono channels (LC3, Opus). */
    const val DUAL_CHANNEL = 4
}

/** English names for the flags above, for the settings rows and the editor (the UI wraps them in resources). */
object BluetoothCodecNames {
    fun codec(type: Int): String = when (type) {
        BluetoothCodecTypes.SBC -> "SBC"
        BluetoothCodecTypes.AAC -> "AAC"
        BluetoothCodecTypes.APTX -> "aptX"
        BluetoothCodecTypes.APTX_HD -> "aptX HD"
        BluetoothCodecTypes.LDAC -> "LDAC"
        BluetoothCodecTypes.LC3 -> "LC3"
        BluetoothCodecTypes.OPUS -> "Opus"
        else -> "Codec #$type"
    }

    fun sampleRate(flag: Int): String? = when (flag) {
        BluetoothSampleRates.SR_44100 -> "44.1 kHz"
        BluetoothSampleRates.SR_48000 -> "48 kHz"
        BluetoothSampleRates.SR_88200 -> "88.2 kHz"
        BluetoothSampleRates.SR_96000 -> "96 kHz"
        BluetoothSampleRates.SR_176400 -> "176.4 kHz"
        BluetoothSampleRates.SR_192000 -> "192 kHz"
        BluetoothSampleRates.SR_24000 -> "24 kHz"
        BluetoothSampleRates.SR_16000 -> "16 kHz"
        else -> null
    }

    fun bitsPerSample(flag: Int): String? = when (flag) {
        BluetoothBitsPerSample.B16 -> "16-bit"
        BluetoothBitsPerSample.B24 -> "24-bit"
        BluetoothBitsPerSample.B32 -> "32-bit"
        else -> null
    }

    fun channelMode(flag: Int): String? = when (flag) {
        BluetoothChannelModes.MONO -> "Mono"
        BluetoothChannelModes.STEREO -> "Stereo"
        BluetoothChannelModes.DUAL_CHANNEL -> "Dual channel"
        else -> null
    }

    /**
     * The playback quality LDAC's `codecSpecific1` stands for. Adaptive is 1003, which some stacks
     * report as 0. Null for any other number (another codec's, or one nobody knows).
     */
    fun ldacQuality(codecSpecific1: Long): String? = when (codecSpecific1) {
        LdacQuality.ADAPTIVE, 0L -> "Adaptive"
        LdacQuality.Kbps_990 -> "990 kbps"
        LdacQuality.Kbps_660 -> "660 kbps"
        LdacQuality.Kbps_330 -> "330 kbps"
        else -> null
    }
}

/** LDAC's playback quality, as `BluetoothCodecConfig.codecSpecific1` carries it (`LDAC_CODEC_QUALITY_*`). */
object LdacQuality {
    const val ADAPTIVE = 1003L
    const val Kbps_990 = 1000L
    const val Kbps_660 = 1001L
    const val Kbps_330 = 1002L

    /** [codecSpecific1] is adaptive, or not set (0), which the stack also reads as adaptive. */
    fun isAdaptive(codecSpecific1: Long): Boolean = codecSpecific1 == ADAPTIVE || codecSpecific1 == 0L
}
