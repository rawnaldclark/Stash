package com.stash.core.media.output

import com.stash.core.common.onThisDevice
import com.stash.core.data.prefs.HiResOutputMode
import com.stash.core.media.output.usb.ExclusiveMiss
import com.stash.core.model.TuningMath

/** Where the audio physically goes, as far as the signal path cares. */
enum class OutputDeviceKind { USB, BLUETOOTH, WIRED, SPEAKER, OTHER }

data class OutputDevice(val kind: OutputDeviceKind, val name: String)

/** What the mixer between Stash and the DAC does to the samples. */
enum class MixerPath {
    /** Android's shared mixer at its own rate: resamples anything that doesn't match it. */
    SHARED,

    /** The USB output was reopened at the song's sample rate: mixed, but never resampled. */
    MATCHED,

    /** The bit-perfect mixer: samples reach the DAC unaltered. */
    BIT_PERFECT,

    /** No mixer: Stash's own USB driver plays to the DAC, at the song's rate. */
    EXCLUSIVE,
}

/**
 * The live state of the active output, published by the output stage when it
 * starts writing. Platform-free so the verdict logic below is testable.
 *
 * @property decodedFormat what the decoder handed the output stage.
 * @property trackFormat what Stash writes to the AudioTrack.
 * @property mixerSampleRate the rate the mixer runs at, when known: the song's
 *   own rate for MATCHED / BIT_PERFECT, else the output's native rate.
 * @property mixerFormat the format Stash set the USB mixer to (MATCHED /
 *   BIT_PERFECT): what the DAC finally gets. Null on the shared mixer.
 * @property bitPerfectMiss bit-perfect was asked for and the output fell back
 *   to rate matching, and why.
 * @property sharedReason why the mixer was left shared, for the explanation line.
 * @property offeredRates the rates the phone offers for this DAC, when the song's is not among them.
 */
data class OutputPathState(
    val sampleRate: Int,
    val channelCount: Int,
    val decodedFormat: SampleFormat,
    val trackFormat: SampleFormat,
    val mixer: MixerPath,
    val mixerSampleRate: Int?,
    val mixerFormat: SampleFormat?,
    val device: OutputDevice?,
    val mode: HiResOutputMode,
    val bitPerfectMiss: BitPerfectMiss? = null,
    val sharedReason: MixerDecision.Reason? = null,
    val offeredRates: List<Int> = emptyList(),
    /** The reference (A4, Hz) this stream is actually retuned to, or null when it isn't. */
    val tuningHz: Float? = null,
    /** Stash's own USB driver was asked for and Android plays this song instead, and why. */
    val exclusiveMiss: ExclusiveMiss? = null,
)

/** What the source is, from the decoder's input format. */
data class SourceFormat(
    val codec: String,
    val lossless: Boolean,
    val sampleRate: Int,
    val bitsPerSample: Int?,
    val channelCount: Int,
)

/** One line of the signal-path sheet. [ok] false marks the stage that costs fidelity. */
data class SignalStage(val title: String, val detail: String, val ok: Boolean)

enum class SignalQuality { BIT_PERFECT, LOSSLESS, ENHANCED, RESAMPLED, LOSSY }

data class SignalVerdict(
    val quality: SignalQuality,
    val headline: String,
    val stages: List<SignalStage>,
    /** The output device's name ("FiiO KA3", "Phone speaker"), when known. */
    val deviceName: String? = null,
    /** The Bluetooth link's rate against the song's, when the music goes out over Bluetooth. */
    val bluetooth: BluetoothRate? = null,
)

/**
 * The Bluetooth link's sample rate against the song's, for the line under the Android step. Android's shared mixer
 * runs at the link's rate and converts every song that isn't at it; Developer options' "Bluetooth audio sample rate"
 * sets that rate. Whatever it is set to, the Bluetooth codec still re-encodes the sound: never bit-perfect.
 *
 * @property linkHz the rate the Bluetooth link (and so Android's mixer) runs at.
 * @property songHz the song's own rate.
 * @property settableHz the rate to pick in Developer options so this song isn't converted: the song's own, when that
 *   setting offers it ([BLUETOOTH_SETTING_RATES]); null when it doesn't, so no setting skips the step.
 */
data class BluetoothRate(val linkHz: Int, val songHz: Int, val settableHz: Int?) {
    /** Android converts this song for Bluetooth. */
    val converted: Boolean get() = linkHz != songHz

    companion object {
        /** The rates Android's Developer options offer for Bluetooth audio. */
        val BLUETOOTH_SETTING_RATES: Set<Int> = setOf(44_100, 48_000, 88_200, 96_000)
    }
}

/**
 * The same verdict with the streaming service named at the head of the Source
 * line: "Qobuz · FLAC · 24-bit · 96 kHz". The output stage reads only the
 * decoder's format and never knows where the bytes came from, so Now Playing
 * (which holds the track's stream origin) adds it here. Unchanged when
 * [service] is null (a downloaded or local file) or there is no Source line.
 */
fun SignalVerdict.withService(service: String?): SignalVerdict {
    if (service.isNullOrBlank()) return this
    if (stages.none { it.title == SignalPathExplainer.SOURCE_TITLE }) return this
    return copy(
        stages = stages.map {
            if (it.title == SignalPathExplainer.SOURCE_TITLE) it.copy(detail = "$service · ${it.detail}") else it
        },
    )
}

/**
 * Explains, honestly, what happens to the music between the file and the DAC:
 * the "signal path" the hi-fi players show. Pure, so the wording is tested.
 */
object SignalPathExplainer {

    /** Title of the first stage: the file or stream the decoder reads. */
    const val SOURCE_TITLE = "Source"

    /** Title of the Android mixer's stage, under which the sheet says why Bluetooth is converted ([SignalVerdict.bluetooth]). */
    const val ANDROID_TITLE = "Android"

    /** Title of a Bluetooth device's stage. */
    const val BLUETOOTH_TITLE = "Bluetooth"

    /** Title of the stage in the Android mixer's place when Stash's own USB driver plays. */
    const val DRIVER_TITLE = "Stash USB driver"

    /**
     * @param dspActive the EQ or normalization is shaping the sound.
     * @param tuningHz the reference playback is retuned to, or null at standard (440 Hz).
     * @param untouched on Stash's own USB driver: it changes no sample either, the DAC does the volume.
     * @param boosted the volume boost is up.
     * @param songVolume the song plays at a volume of its own.
     */
    fun explain(
        source: SourceFormat?,
        output: OutputPathState?,
        dspActive: Boolean,
        tuningHz: Float? = null,
        untouched: Boolean = false,
        boosted: Boolean = false,
        songVolume: Boolean = false,
    ): SignalVerdict? {
        if (output == null) return null
        val stages = ArrayList<SignalStage>(5)
        val srcRate = source?.sampleRate?.takeIf { it > 0 } ?: output.sampleRate

        // 1. Source
        if (source != null) {
            val bits = source.bitsPerSample?.let { "$it-bit · " } ?: ""
            stages += SignalStage(
                title = SOURCE_TITLE,
                detail = "${source.codec} · $bits${khz(srcRate)}",
                ok = source.lossless,
            )
        }

        // 2. Decoder → output stage
        val bitPerfect = output.mixer == MixerPath.BIT_PERFECT
        val eqInPath = dspActive && !bitPerfect
        val retuned = tuningHz != null && TuningMath.isRetuned(tuningHz) && !bitPerfect
        val boostInPath = boosted && !bitPerfect
        val ownVolume = songVolume && !bitPerfect
        val dspInPath = eqInPath || retuned || boostInPath || ownVolume
        val float = SampleFormat.FLOAT.label
        stages += SignalStage(
            title = "Stash",
            detail = when {
                bitPerfect -> "Untouched · EQ and normalization bypassed for bit-perfect"
                dspInPath -> listOfNotNull(
                    if (retuned) retunedTo(tuningHz!!) else null,
                    if (eqInPath) "EQ / normalization" else null,
                    if (ownVolume) "Volume for this song" else null,
                    if (boostInPath) "Volume boost" else null,
                ).joinToString(" · ") + " in $float (no truncation)"
                else -> "Untouched · decoded to ${output.decodedFormat.label}"
            },
            ok = !dspInPath,
        )

        // 3. Output (AudioTrack)
        stages += SignalStage(
            title = "Output",
            detail = "${khz(output.sampleRate)} · ${output.trackFormat.label}",
            ok = true,
        )

        // 4. Android mixer
        val resampled = output.mixer == MixerPath.SHARED &&
            output.mixerSampleRate != null && output.mixerSampleRate != srcRate
        // The format Stash set the USB mixer to: the last step before the DAC.
        // Narrower than the source (a 16-bit-only DAC, a 24-bit file) and the
        // extra bits end there, after the "Output" line's float.
        val mixerBits = output.mixerFormat?.takeIf { output.mixer != MixerPath.SHARED }?.bits
        val sourceBits = source?.bitsPerSample
        val narrowed = mixerBits != null && sourceBits != null && mixerBits < sourceBits
        val exclusive = output.mixer == MixerPath.EXCLUSIVE
        val matchedNarrowed = (output.mixer == MixerPath.MATCHED || exclusive) && narrowed
        stages += SignalStage(
            title = if (exclusive) DRIVER_TITLE else ANDROID_TITLE,
            detail = when (output.mixer) {
                MixerPath.EXCLUSIVE -> exclusiveDetail(output, matchedNarrowed, untouched)
                MixerPath.BIT_PERFECT -> "Bit-perfect · ${output.mixerFormat?.label ?: ""}".trimEnd(' ', '·')
                MixerPath.MATCHED -> matchedDetail(output, srcRate, matchedNarrowed)
                MixerPath.SHARED -> when {
                    resampled -> "Resampled to ${khz(output.mixerSampleRate!!)}" +
                        (output.exclusiveMiss?.let { " (${missNote(it, output.sampleRate)})" } ?: sharedHint(output))
                    output.mixerSampleRate != null -> "Shared mixer at ${khz(output.mixerSampleRate)}, no resampling"
                    else -> "Shared mixer"
                }
            },
            ok = !resampled && !matchedNarrowed,
        )

        // 5. Device
        output.device?.let { d ->
            stages += SignalStage(
                title = deviceTitle(d.kind),
                detail = d.name + if (d.kind == OutputDeviceKind.BLUETOOTH) " · re-encoded by the Bluetooth codec" else "",
                ok = d.kind != OutputDeviceKind.BLUETOOTH,
            )
        }

        val bitDepthKept = source?.bitsPerSample == null ||
            output.trackFormat == SampleFormat.FLOAT ||
            output.trackFormat.bits >= source.bitsPerSample
        val quality = when {
            source != null && !source.lossless -> SignalQuality.LOSSY
            resampled -> SignalQuality.RESAMPLED
            output.mixer == MixerPath.BIT_PERFECT && bitDepthKept &&
                output.device?.kind == OutputDeviceKind.USB -> SignalQuality.BIT_PERFECT
            dspInPath -> SignalQuality.ENHANCED
            exclusive && untouched && bitDepthKept -> SignalQuality.BIT_PERFECT
            else -> SignalQuality.LOSSLESS
        }
        // Counted from what reaches the DAC: a 24-bit file on a 16-bit DAC isn't hi-res there.
        val deliveredBits = if (narrowed) mixerBits else sourceBits
        val hiRes = (deliveredBits ?: 16) > 16 || srcRate > 48_000
        val headline = when (quality) {
            SignalQuality.BIT_PERFECT -> "Bit-perfect"
            SignalQuality.LOSSLESS -> if (hiRes) "Hi-Res, not resampled" else "Lossless, not resampled"
            SignalQuality.ENHANCED -> when {
                retuned && !eqInPath && !boostInPath && !ownVolume -> "Lossless + retuned to A = ${TuningMath.number(tuningHz!!)} Hz"
                else -> listOfNotNull(
                    "Lossless",
                    if (retuned) "retuned" else null,
                    if (eqInPath) "your EQ" else null,
                    if (ownVolume) "song volume" else null,
                    if (boostInPath) "volume boost" else null,
                ).joinToString(" + ")
            }
            SignalQuality.RESAMPLED -> "Resampled to ${khz(output.mixerSampleRate ?: 0)} by Android"
            SignalQuality.LOSSY -> "Lossy source"
        }
        return SignalVerdict(quality, headline, stages, output.device?.name, bluetoothRate(output, srcRate))
    }

    /**
     * The Bluetooth link's rate against the song's [songHz]: only on a Bluetooth output through the shared mixer
     * whose rate is known (that rate is the link's). Null anywhere else.
     */
    private fun bluetoothRate(output: OutputPathState, songHz: Int): BluetoothRate? {
        if (output.device?.kind != OutputDeviceKind.BLUETOOTH || output.mixer != MixerPath.SHARED) return null
        val linkHz = output.mixerSampleRate?.takeIf { it > 0 } ?: return null
        return BluetoothRate(
            linkHz = linkHz,
            songHz = songHz,
            settableHz = songHz.takeIf { it in BluetoothRate.BLUETOOTH_SETTING_RATES },
        )
    }

    /**
     * "Matched to 96 kHz / 24-bit, not resampled", or, when the DAC's format
     * is narrower than the song, "Matched to 48 kHz / 16-bit (your DAC's
     * maximum)". A bit-perfect request served this way says why.
     */
    private fun matchedDetail(o: OutputPathState, rate: Int, narrowed: Boolean): String = buildString {
        append("Matched to ").append(khz(rate))
        o.mixerFormat?.let { append(" / ").append(it.label) }
        if (!narrowed) append(", not resampled")
        val notes = listOfNotNull(
            "your DAC's maximum".takeIf { narrowed },
            o.bitPerfectMiss?.let { missNote(it) },
            o.exclusiveMiss?.let { missNote(it, o.sampleRate) },
        )
        if (notes.isNotEmpty()) append(" (").append(notes.joinToString("; ")).append(')')
    }

    /**
     * "44.1 kHz / 24-bit, past Android's mixer". Low down on the volume scale (or all the way on a DAC without a volume
     * control) Stash turns the samples down itself: never resampled, but not untouched either.
     */
    private fun exclusiveDetail(o: OutputPathState, narrowed: Boolean, untouched: Boolean): String = buildString {
        append(khz(o.mixerSampleRate ?: o.sampleRate))
        o.mixerFormat?.let { append(" / ").append(it.label) }
        if (narrowed) append(" (your DAC's maximum)")
        append(", past Android's mixer")
        if (!untouched) append(" · volume set by Stash")
    }

    /** Why Stash's own USB driver isn't playing this song of [rate]. Here the DAC itself was asked, not the phone. */
    private fun missNote(miss: ExclusiveMiss, rate: Int): String = when (miss) {
        ExclusiveMiss.NOT_ALLOWED -> "Stash may not use your DAC yet: tap OK when Android asks, or plug it in again"
        ExclusiveMiss.MICROPHONE_OFF -> "Android blocks this DAC while microphone access is off: turn it on in quick settings"
        ExclusiveMiss.SPEED -> "Stash's USB driver needs 1x speed"
        ExclusiveMiss.LISTEN_TOGETHER -> "Stash's USB driver is off during a session"
        ExclusiveMiss.RATE_NOT_ON_DAC -> "your DAC has no ${khz(rate)}"
        ExclusiveMiss.FAILED -> "your DAC didn't work with Stash's USB driver"
    }

    private fun missNote(miss: BitPerfectMiss): String = when (miss) {
        BitPerfectMiss.NOT_OFFERED -> "bit-perfect not offered at this rate"
        BitPerfectMiss.REFUSED -> "Android refused bit-perfect at this rate"
        BitPerfectMiss.SPEED -> "bit-perfect needs 1x speed"
        BitPerfectMiss.TUNING -> "bit-perfect needs standard tuning"
        BitPerfectMiss.EQUALIZER -> "bit-perfect is off for the equalizer"
        BitPerfectMiss.LISTEN_TOGETHER -> "bit-perfect is off during a session"
    }

    /** "Retuned to A = 432 Hz". */
    private fun retunedTo(hz: Float): String = "Retuned to A = ${TuningMath.number(hz)} Hz"

    /**
     * Why Android resamples this song. The list of rates is the phone's own for the DAC, not the DAC's:
     * a rate missing from it says nothing about the DAC, so the phone is named, never the DAC.
     */
    private fun sharedHint(o: OutputPathState): String = when (o.sharedReason) {
        MixerDecision.Reason.NOTHING_OFFERED ->
            " (this phone gives apps no control of the DAC's sample rate)"
        MixerDecision.Reason.RATE_NOT_OFFERED ->
            " (this phone doesn't offer ${khz(o.sampleRate)} for this DAC" +
                (if (o.offeredRates.isEmpty()) "" else "; it offers ${rates(o.offeredRates)}") + ")"
        MixerDecision.Reason.BIT_PERFECT_ONLY_AT_RATE ->
            " (at ${khz(o.sampleRate)} this phone offers only bit-perfect, which this song can't have right now)"
        MixerDecision.Reason.REJECTED ->
            if (o.device?.kind == OutputDeviceKind.USB) " (Android refused ${khz(o.sampleRate)} on this DAC)" else ""
        MixerDecision.Reason.MODE_STANDARD ->
            if (o.device?.kind == OutputDeviceKind.USB) " · turn on Hi-Res USB output to avoid this" else ""
        MixerDecision.Reason.UNSUPPORTED_ANDROID ->
            if (o.device?.kind == OutputDeviceKind.USB) " (needs Android 14 to avoid)" else ""
        else -> ""
    }.onThisDevice()

    private fun deviceTitle(kind: OutputDeviceKind) = when (kind) {
        OutputDeviceKind.USB -> "USB DAC"
        OutputDeviceKind.BLUETOOTH -> BLUETOOTH_TITLE
        OutputDeviceKind.WIRED -> "Headphones"
        OutputDeviceKind.SPEAKER -> "Speaker"
        OutputDeviceKind.OTHER -> "Device"
    }

    /** 44100 → "44.1 kHz", 96000 → "96 kHz". */
    fun khz(hz: Int): String = "${khzNumber(hz)} kHz"

    /** [48000, 88200, 96000] → "48, 88.2, 96 kHz". */
    fun rates(hz: List<Int>): String = hz.joinToString(", ") { khzNumber(it) } + " kHz"

    private fun khzNumber(hz: Int): String =
        if (hz % 1000 == 0) "${hz / 1000}" else "%.1f".format(java.util.Locale.ROOT, hz / 1000.0)
}
