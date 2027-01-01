package com.stash.core.usbaudio

/**
 * The driver's numbers for one opened DAC, as the pump last published them. The positions in the native array are
 * `mod stat` in `jni/src/session.rs`: change both together.
 */
data class UsbAudioStats(
    /** Frames of the song the host reports as sent, since the last configure: the playback position. */
    val framesPlayed: Long,
    /** Frames of silence sent (before the start, while paused, and in underruns). */
    val silenceFrames: Long,
    /** Frames of the song taken from the queue and not yet reported as sent. */
    val framesInFlight: Long,
    /** Frames of the song that were queued and thrown away by a flush. */
    val framesDiscarded: Long,
    /** Times the queue had less than a transfer needed while playing. */
    val underruns: Long,
    /** The frames of silence that filled in for them. */
    val underrunFrames: Long,
    /** Packets the driver counts as lost (failed or short). */
    val lostPackets: Long,
    val transfersCompleted: Long,
    /** Feedback reports taken from the DAC, and reports thrown out as impossible. */
    val feedbackReports: Long,
    val feedbackIgnored: Long,
    /** The rate the DAC says it runs at, in millihertz (the nominal rate until it has reported); -1 before a format is set. */
    val deviceRateMilliHz: Long,
    /** Packets that went through, and packets that came back with an error status, since the device was opened. */
    val packetsOk: Long,
    val packetsFailed: Long,
    /** Transfers that came back with an error of their own, plus submissions the host refused. */
    val transferErrors: Long,
    /** The most recent error status of a packet or transfer (a negative errno); 0 when there was none. */
    val lastErrorStatus: Long,
    /** The last feedback report as it came off the bus; -1 when there was none. */
    val lastFeedbackRaw: Long,
    /** Bytes written and not yet taken by the pump. */
    val queuedBytes: Long,
    /** True while every sample reaches the DAC unchanged (no software gain, no fade running). */
    val bitPerfect: Boolean,
) {
    /** [deviceRateMilliHz] in hertz, or null before a format is set. */
    val deviceRateHz: Double? get() = if (deviceRateMilliHz < 0) null else deviceRateMilliHz / 1000.0

    companion object {
        /** How many numbers the native side publishes (`stat::LEN`). */
        const val LENGTH = 18

        /** Reads the native array. A longer array is a newer library (the extra numbers are ignored); a shorter one is refused. */
        fun from(values: LongArray): UsbAudioStats {
            require(values.size >= LENGTH) { "the driver published ${values.size} numbers, $LENGTH are needed" }
            return UsbAudioStats(
                framesPlayed = values[0],
                silenceFrames = values[1],
                framesInFlight = values[2],
                framesDiscarded = values[3],
                underruns = values[4],
                underrunFrames = values[5],
                lostPackets = values[6],
                transfersCompleted = values[7],
                feedbackReports = values[8],
                feedbackIgnored = values[9],
                deviceRateMilliHz = values[10],
                packetsOk = values[11],
                packetsFailed = values[12],
                transferErrors = values[13],
                lastErrorStatus = values[14],
                lastFeedbackRaw = values[15],
                queuedBytes = values[16],
                bitPerfect = values[17] != 0L,
            )
        }
    }
}
