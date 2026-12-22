package com.stash.core.usbaudio

import android.util.Log

/**
 * The JNI door to Stash's USB audio driver: `libstash_usbaudio_jni.so`, built from `core/usbaudio/jni` (a thin layer
 * over the driver core, `core/usbaudio/rust`). The methods are named as the library exports them (see
 * `jni/src/lib.rs` and `consumer-rules.pro`). Every failure is a [UsbAudioException]; a handle that is closed, stale
 * or made up is the failure "closed", never memory.
 *
 * Use it through [UsbAudioDevice].
 *
 * HEARING SAFETY: the driver bypasses Android's volume, so what is written is what the DAC plays. [startFirst] always
 * starts quiet; [start] starts at a level the listener chose for this very DAC, or quiet when there is none;
 * [setLevel] is for what the listener asks with the volume keys. Nothing else may pass a level
 * (`jni/src/session.rs` and `jni/src/level.rs` say why).
 */
object UsbAudioNative {
    private const val TAG = "UsbAudio"

    /** Whether the library loaded. False on a build without Rust (`-Pstash.usbaudio=skip`) or an ABI it was not built for. */
    val isLoaded: Boolean = try {
        System.loadLibrary("stash_usbaudio_jni")
        true
    } catch (e: UnsatisfiedLinkError) {
        Log.w(TAG, "USB audio library not available: ${e.message}")
        false
    }

    /** The library's version line, for diagnostics. */
    @JvmStatic external fun version(): String

    /**
     * Takes the DAC behind the file descriptor of a `UsbDeviceConnection` ([rawDescriptors] is its
     * `getRawDescriptors()`): from here on Android's audio system no longer has it, until [close]. The handle.
     */
    @JvmStatic external fun open(fd: Int, rawDescriptors: ByteArray): Long

    /** The DAC in words: what it offers and what it answered when asked. Changes nothing on the device. */
    @JvmStatic external fun describe(handle: Long): String

    /** Puts the DAC in a format, or fails with why no setting carries it. Nothing plays until [startFirst]. */
    @JvmStatic external fun configure(handle: Long, sampleRate: Int, bits: Int, channels: Int): String

    /** The only start: the DAC's own volume at -40 dB or lower, else software gain at -30 dB, fading in. */
    @JvmStatic external fun startFirst(handle: Long): String

    /** What a DAC declares in its raw descriptors, as numbers ([UsbAudioOffer.read]). Takes and changes nothing. */
    @JvmStatic external fun offers(rawDescriptors: ByteArray): IntArray

    /** Starts at the level the listener chose for this DAC before, or below 0 for none: then quiet. The level started at. */
    @JvmStatic external fun start(handle: Long, level: Int): Int

    /** Which scale the levels are on ([UsbAudioDevice.SCALE_DAC] and the others), in the format configured now. */
    @JvmStatic external fun levelScale(handle: Long): Int

    /** The level [start] starts at when none was chosen, on the scale the levels are on now. */
    @JvmStatic external fun firstLevel(handle: Long): Int

    /** How far below the DAC's full volume [level] is, in dB: 0 at the top, negative infinity at level 0. */
    @JvmStatic external fun levelDb(handle: Long, level: Int): Double

    /** Moves the volume to [level] (0 to [UsbAudioDevice.TOP_LEVEL]): the listener asked for it. */
    @JvmStatic external fun setLevel(handle: Long, level: Int)

    /** Queues whole frames of the song; the bytes taken (0 when the queue is full). Never waits for the pump. */
    @JvmStatic external fun write(handle: Long, data: ByteArray, offset: Int, length: Int): Int

    /** No more audio will be written: [pump] returns true once the last frame has been sent. */
    @JvmStatic external fun endOfStream(handle: Long)

    /** Feeds the DAC from the queue and collects what the host finished, waiting up to [waitMs]. True = drained. */
    @JvmStatic external fun pump(handle: Long, waitMs: Int): Boolean

    /** The numbers the pump last published (see [UsbAudioStats.from]). Never waits for the pump. */
    @JvmStatic external fun stats(handle: Long): LongArray

    @JvmStatic external fun pause(handle: Long)

    @JvmStatic external fun resume(handle: Long)

    /** Drops what is queued (a seek); the frames of the song dropped from the endpoint. */
    @JvmStatic external fun flush(handle: Long): Long

    /** Stops the stream; the DAC stays taken. */
    @JvmStatic external fun stop(handle: Long)

    /** What was done on the bus since the last call, in lines. */
    @JvmStatic external fun trace(handle: Long): String

    /** Stops, releases the DAC and asks the kernel's driver back. The log of how it went; empty for a closed handle. */
    @JvmStatic external fun close(handle: Long): String
}
