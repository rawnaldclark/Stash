package com.stash.core.usbaudio

/**
 * A failure of the USB audio driver. [kind] is what a caller can act on, the message is for a log.
 *
 * The native library makes this by name with exactly `(String, String)` (see `jni/src/lib.rs` and
 * `consumer-rules.pro`): keep the constructor.
 *
 * Kinds, from `jni/src/session.rs`: `descriptor`, `disconnected` (unplugged, or Android took the connection away),
 * `transport`, `no_playback`, `no_format` (no setting of the DAC carries the format unchanged), `clock`, `volume`,
 * `safety` (a start was refused: nothing was played), `unsupported`, `stream`, `stalled` (the host no longer finishes
 * what is queued: stopped and configured again, the stream has a new queue), `state`, `closed`, `argument`, `jni`,
 * `panic`. From this side: `unavailable` (the library is not in this build) and `pump` (a feeder threw).
 */
class UsbAudioException(val kind: String, message: String) : Exception(message) {
    override fun toString(): String = "UsbAudioException($kind): $message"

    companion object {
        const val DISCONNECTED = "disconnected"
        const val NO_FORMAT = "no_format"
        const val SAFETY = "safety"
        const val VOLUME = "volume"
        const val STALLED = "stalled"
        const val CLOSED = "closed"
        const val UNAVAILABLE = "unavailable"
        const val PUMP = "pump"
    }
}
