package com.stash.core.model.bluetooth

import kotlinx.serialization.Serializable

/**
 * What a pair of Bluetooth headphones should be on: the codec and, for each of its
 * settings, either one flag of `android.bluetooth.BluetoothCodecConfig` or null, "let the
 * headphones pick". Stash keeps one per device address
 * and compares it with what the Bluetooth stack reports right now ([matches]).
 *
 * A flag of 0 (`*_NONE`) is never stored as a pinned value: a field that is set is a single
 * flag, which for the sample rate, bit depth and channel mode is one of [BluetoothSampleRates],
 * [BluetoothBitsPerSample] and [BluetoothChannelModes].
 */
@Serializable
data class BluetoothCodecProfile(
    /** A [BluetoothCodecTypes] value, or any other number the headphones report (kept as-is). */
    val codecType: Int,
    /** Single SAMPLE_RATE_* flag, or null to let the headphones pick. */
    val sampleRate: Int? = null,
    /** Single BITS_PER_SAMPLE_* flag, or null to let the headphones pick. */
    val bitsPerSample: Int? = null,
    /** Single CHANNEL_MODE_* flag, or null to let the headphones pick. */
    val channelMode: Int? = null,
    /**
     * For LDAC the playback quality ([LdacQuality]); for other codecs whatever the stack
     * put there, carried through verbatim from "Use current settings".
     */
    val codecSpecific1: Long = 0L,
    val codecSpecific2: Long = 0L,
    val codecSpecific3: Long = 0L,
    val codecSpecific4: Long = 0L,
    /** Assigned by the Bluetooth specification, unlike the phone's local [codecType] index. */
    val platformCodecId: Long? = null,
    val platformCodecName: String? = null,
    /** Last known headset name for the disconnected list; not part of codec matching. */
    val deviceName: String? = null,
) {
    /**
     * Whether [current] (what the stack reports) is this profile: the same codec and, for
     * every field this profile pins, the same value. A null field matches anything. For LDAC,
     * zero and [LdacQuality.ADAPTIVE] both mean adaptive, not a fixed bitrate. The codec-specific fields other than LDAC's quality are not
     * compared: the stack may fill them in its own way.
     */
    fun matches(current: BluetoothCodecProfile): Boolean {
        if (!sameCodecAs(current)) return false
        if (sampleRate != null && sampleRate != current.sampleRate) return false
        if (bitsPerSample != null && bitsPerSample != current.bitsPerSample) return false
        if (channelMode != null && channelMode != current.channelMode) return false
        if (codecType == BluetoothCodecTypes.LDAC) {
            return codecSpecific1 == current.codecSpecific1 ||
                (LdacQuality.isAdaptive(codecSpecific1) && LdacQuality.isAdaptive(current.codecSpecific1))
        }
        return true
    }

    fun sameCodecAs(other: BluetoothCodecProfile): Boolean =
        if (platformCodecId != null && other.platformCodecId != null) platformCodecId == other.platformCodecId
        else codecType == other.codecType

    fun codecName(): String = when (platformCodecId) {
        0x484C_053A_FFL -> "LHDC V1"
        0x4C32_053A_FFL -> "LHDC V2"
        0x4C33_053A_FFL -> "LHDC V3"
        0x4C35_053A_FFL -> "LHDC V5"
        0x4C4C_053A_FFL -> "LHDC LL"
        else -> platformCodecName?.takeIf { it.isNotBlank() && !it.equals("unknown", ignoreCase = true) }
            ?: BluetoothCodecNames.codec(codecType)
    }

    /**
     * "LDAC · 96 kHz · 24-bit · 990 kbps": the codec and every setting that is set, in
     * English (the UI wraps it in resources). Fields that are null or 0 are left out.
     */
    fun describe(): String = listOfNotNull(
        codecName(),
        sampleRate?.takeIf { it != 0 }?.let(BluetoothCodecNames::sampleRate),
        bitsPerSample?.takeIf { it != 0 }?.let(BluetoothCodecNames::bitsPerSample),
        channelMode?.takeIf { it != 0 }?.let(BluetoothCodecNames::channelMode),
        if (codecType == BluetoothCodecTypes.LDAC && codecSpecific1 != 0L) {
            BluetoothCodecNames.ldacQuality(codecSpecific1)
        } else {
            null
        },
    ).joinToString(" · ")
}
