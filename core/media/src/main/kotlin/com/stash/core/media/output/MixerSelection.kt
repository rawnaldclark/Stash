package com.stash.core.media.output

import com.stash.core.data.prefs.HiResOutputMode
import com.stash.core.media.output.usb.AttachedDac
import com.stash.core.media.output.usb.DacFormat

/**
 * One entry of `AudioManager.getSupportedMixerAttributes(device)`, stripped of
 * platform types so the choice below is testable on the JVM.
 *
 * @property format null when the platform encoding is one we can't produce.
 * @property index position in the platform list, to map the choice back.
 * @property layoutMatches its channel layout is the one Stash's AudioTrack is opened with (front left and
 *   right for two channels). Android only plays a track bit-perfect when rate, format and layout all equal
 *   the mixer's, so of two bit-perfect entries the one with the track's layout is taken, before any
 *   ranking by format. An entry that names its channels another way (by index) is still used when it is
 *   the only one, as it always was: what phones list there is not known yet, and the diagnostics bundle
 *   now shows it.
 */
data class MixerOption(
    val format: SampleFormat?,
    val sampleRate: Int,
    val channelCount: Int,
    val bitPerfect: Boolean,
    val index: Int,
    val layoutMatches: Boolean = true,
)

/** Why a bit-perfect request was served as rate matching instead; the signal path says which. */
enum class BitPerfectMiss {
    /** This phone or DAC offers no bit-perfect mode at this rate and channel count. */
    NOT_OFFERED,

    /** It is offered here, and Android or the DAC refused every format of it when asked. */
    REFUSED,

    /** Bit-perfect only holds at 1x: time-stretching rewrites every sample. */
    SPEED,

    /** Tuning retunes every sample (a reference other than 440 Hz); it wins over bit-perfect. */
    TUNING,

    /**
     * The equalizer shapes every sample: on this DAC it was asked once and told "Use equalizer"
     * ([com.stash.core.media.equalizer.EqDacGate]), so it wins over bit-perfect as Tuning does.
     */
    EQUALIZER,

    /**
     * Held off for a Listen Together session, whose drift correction nudges
     * the speed all session long (see [HiResOutputController.setBitPerfectHeld]).
     */
    LISTEN_TOGETHER,
}

/** What the output stage should do with the USB mixer for one stream. */
sealed interface MixerDecision {
    /**
     * Leave the mixer alone; [reason] is shown on the signal path when it matters.
     * [offeredRates] are the rates the phone does offer for this DAC, when the song's is not among them.
     */
    data class Shared(val reason: Reason, val offeredRates: List<Int> = emptyList()) : MixerDecision

    /**
     * Configure the mixer as [option] and write [trackFormat] to the AudioTrack.
     * [bitPerfectMiss] says why a bit-perfect request was served as rate-match.
     */
    data class Configure(
        val option: MixerOption,
        val trackFormat: SampleFormat,
        val bitPerfectMiss: BitPerfectMiss? = null,
    ) : MixerDecision {
        val bitPerfect: Boolean get() = option.bitPerfect

        /** Bit-perfect was asked for and this stream is rate-matched instead. */
        val bitPerfectUnavailable: Boolean get() = bitPerfectMiss != null
    }

    /** No mixer at all: Stash's own USB driver plays to [dac] in [format] ([com.stash.core.media.output.usb.ExclusiveDac]). */
    data class Exclusive(val dac: AttachedDac, val format: DacFormat) : MixerDecision

    enum class Reason {
        MODE_STANDARD,
        UNSUPPORTED_ANDROID,
        NOT_USB,

        /**
         * The phone lists no mixer configuration for this DAC that Stash can use (an empty list, or the
         * question failed): apps get no say in the DAC's rate on this phone, whatever the DAC can do.
         */
        NOTHING_OFFERED,

        /**
         * The phone's list for this DAC has no entry at the song's rate. The list is the phone's, not the
         * DAC's: some phones leave out rates the DAC has (a list cut to seven rates, highest first, drops
         * 44.1 kHz on a DAC that goes to 384 kHz).
         */
        RATE_NOT_OFFERED,

        /** At the song's rate the phone offers only bit-perfect, which this stream can't have right now. */
        BIT_PERFECT_ONLY_AT_RATE,
        NOT_MEDIA_USAGE,

        /** Android (or the AudioTrack) refused the configuration it advertised. */
        REJECTED,

        /**
         * Not Stash's main playback (the search preview): it plays over the
         * shared mixer and never moves the DAC (see [OutputSession.mainPlayback]).
         */
        NOT_MAIN_PLAYBACK,
    }
}

object MixerSelection {

    /**
     * Picks the mixer configuration for a [sampleRate] × [channelCount] stream.
     *
     * - The sample rate must match exactly — the whole point. A DAC without
     *   88.2 kHz gets no override for an 88.2 kHz song, and Android resamples it
     *   as before (we never pick a "nearby" rate: that is resampling too).
     * - Bit-perfect also needs an exact channel count (the track's format must
     *   equal the mixer's) and normal speed (time-stretching alters samples).
     *   When it isn't available, fall back to a rate-matched shared mixer.
     * - Among equals, the widest format wins: 32-bit > 24-bit > float > 16-bit.
     *   For ≤24-bit sources all but 16-bit carry every bit; wider leaves more
     *   room for the mixer's own math in the shared case. For bit-perfect the
     *   integer formats come before float: what a phone lists as float can be
     *   a fixed-point format underneath that a float track doesn't equal.
     * - [refused] names what Android or the DAC already refused: the next
     *   format is planned instead of falling straight back to the shared mixer.
     * - [bitPerfectHeld] (a Listen Together session) plans rate matching at
     *   every speed, so the session's speed nudges never change the plan.
     * - [tuned] (Tuning away from 440 Hz) rewrites every sample, so it plans
     *   rate matching too: the song's own rate, in float, never resampled.
     * - [equalizer] (the equalizer shapes the sound on this output) rewrites
     *   every sample too, and plans rate matching the same way.
     */
    fun choose(
        options: List<MixerOption>,
        mode: HiResOutputMode,
        sampleRate: Int,
        channelCount: Int,
        speed: Float,
        bitPerfectHeld: Boolean = false,
        tuned: Boolean = false,
        equalizer: Boolean = false,
        refused: (option: MixerOption, trackFormat: SampleFormat) -> Boolean = { _, _ -> false },
    ): MixerDecision {
        if (mode == HiResOutputMode.STANDARD) return MixerDecision.Shared(MixerDecision.Reason.MODE_STANDARD)
        val usable = options.filter { it.format != null }
        if (usable.isEmpty()) return MixerDecision.Shared(MixerDecision.Reason.NOTHING_OFFERED)
        val atRate = usable.filter { it.sampleRate == sampleRate }
        if (atRate.isEmpty()) {
            return MixerDecision.Shared(
                MixerDecision.Reason.RATE_NOT_OFFERED,
                offeredRates = usable.map { it.sampleRate }.distinct().sorted(),
            )
        }

        val wantBitPerfect = mode == HiResOutputMode.BIT_PERFECT
        val bpOffered = if (wantBitPerfect) {
            atRate.filter { it.bitPerfect && it.channelCount == channelCount }
        } else {
            emptyList()
        }
        val bp = bpOffered
            .filterNot { refused(it, it.format!!) }
            .sortedWith(compareByDescending<MixerOption> { it.layoutMatches }.thenByDescending { bitPerfectRank(it.format!!) })
            .firstOrNull()
        if (bp != null && speed == 1f && !tuned && !equalizer && !bitPerfectHeld) return MixerDecision.Configure(bp, trackFormat = bp.format!!)

        // Shared mixer: hand it float (see below), so that is the track format a refusal was for.
        val sharedOffered = atRate.filter { !it.bitPerfect }
        val shared = sharedOffered
            .filterNot { refused(it, SampleFormat.FLOAT) }
            .sortedWith(
                compareByDescending<MixerOption> { it.channelCount == channelCount }
                    .thenByDescending { rank(it.format!!) },
            )
            .firstOrNull()
            ?: return MixerDecision.Shared(
                // Everything there was to ask for at this rate was refused; or there was only
                // bit-perfect, and this stream can't have it (speed, Tuning, the equalizer, the mode).
                if (sharedOffered.isNotEmpty() || (bpOffered.isNotEmpty() && bp == null)) {
                    MixerDecision.Reason.REJECTED
                } else {
                    MixerDecision.Reason.BIT_PERFECT_ONLY_AT_RATE
                },
            )
        // The real blocker first: a DAC with no bit-perfect mode here would
        // miss it at any speed and outside any session; Tuning stays on after
        // the session ends and at every speed.
        val miss = when {
            !wantBitPerfect -> null
            bpOffered.isEmpty() -> BitPerfectMiss.NOT_OFFERED
            bp == null -> BitPerfectMiss.REFUSED
            tuned -> BitPerfectMiss.TUNING
            equalizer -> BitPerfectMiss.EQUALIZER
            bitPerfectHeld -> BitPerfectMiss.LISTEN_TOGETHER
            else -> BitPerfectMiss.SPEED
        }
        // Shared mixer: hand it float — it mixes in float and converts to the
        // DAC format itself, so nothing is lost before that last step.
        return MixerDecision.Configure(shared, trackFormat = SampleFormat.FLOAT, bitPerfectMiss = miss)
    }

    private fun rank(f: SampleFormat): Int = when (f) {
        SampleFormat.INT32 -> 4
        SampleFormat.INT24 -> 3
        SampleFormat.FLOAT -> 2
        SampleFormat.INT16 -> 1
    }

    /** For a bit-perfect track: the widest integer format first, float last. */
    private fun bitPerfectRank(f: SampleFormat): Int = when (f) {
        SampleFormat.INT32 -> 4
        SampleFormat.INT24 -> 3
        SampleFormat.INT16 -> 2
        SampleFormat.FLOAT -> 1
    }
}
