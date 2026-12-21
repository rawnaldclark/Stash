package com.stash.core.usbaudio

/**
 * What a pump and whoever has the song need from an opened DAC. [UsbAudioDevice] is the real one; tests stand a fake
 * in its place.
 */
interface UsbAudioSink {
    /** Queues whole frames of the song (little-endian PCM, interleaved, 24-bit packed in 3 bytes); the bytes taken. */
    fun write(data: ByteArray, offset: Int, length: Int): Int

    /** No more audio will be written: [pump] returns true once the last frame has been sent. */
    fun endOfStream()

    /** Feeds the DAC from the queue and collects what the host finished, waiting up to [waitMs]. True = drained. */
    fun pump(waitMs: Int): Boolean

    fun stats(): UsbAudioStats
}

/**
 * One opened USB DAC, driven by Stash's own driver, past Android's mixer.
 *
 * The order of things: [open], then [configure] for a format, then [startFirst], then [write] from whoever has the
 * song while one thread calls [pump] over and over ([UsbAudioPump]); [endOfStream] and a pump that returns true end a
 * song; [stop] ends the stream, [close] gives the DAC back to Android. A next song of another format is [stop] (or a
 * drained pump) and [configure] again.
 *
 * Any thread may call anything: [write] and [stats] never wait for the pump, the rest wait for a pump in progress
 * (at most its wait). After [close] every call fails with the kind "closed" and a second [close] is nothing.
 *
 * The caller keeps the `UsbDeviceConnection` open for as long as this lives, does no transfers of its own on it, and
 * closes it after [close].
 *
 * HEARING SAFETY: the driver bypasses Android's volume. The only start there is, is [startFirst] (the DAC's own
 * volume at -40 dB or lower, else software gain at -30 dB, fading in). Nothing here raises a level.
 */
class UsbAudioDevice private constructor(private val handle: Long) : UsbAudioSink {

    /** The DAC in words: what it offers, each refused setting's reason, what it answered when asked. Changes nothing. */
    fun describe(): String = UsbAudioNative.describe(handle)

    /**
     * Puts the DAC in a format, or fails with [UsbAudioException.NO_FORMAT] and why no setting carries it. Returns
     * what was set and what the DAC said about it (the rate read back, its volume). The queue is emptied. Nothing
     * plays until [startFirst].
     */
    fun configure(sampleRate: Int, bits: Int, channels: Int): String =
        UsbAudioNative.configure(handle, sampleRate, bits, channels)

    /**
     * Starts playing what is written, at the level a first use of a DAC must start at. Returns what was done. When it
     * is refused ([UsbAudioException.SAFETY], [UsbAudioException.VOLUME]) not one sample was played.
     */
    fun startFirst(): String = UsbAudioNative.startFirst(handle)

    override fun write(data: ByteArray, offset: Int, length: Int): Int = UsbAudioNative.write(handle, data, offset, length)

    override fun endOfStream() = UsbAudioNative.endOfStream(handle)

    override fun pump(waitMs: Int): Boolean = UsbAudioNative.pump(handle, waitMs)

    override fun stats(): UsbAudioStats = UsbAudioStats.from(UsbAudioNative.stats(handle))

    /** Silence instead of the song, with the stream kept running. */
    fun pause() = UsbAudioNative.pause(handle)

    /** Plays on after [pause], at the level it was at, fading in. */
    fun resume() = UsbAudioNative.resume(handle)

    /** Drops what is queued, here and on the endpoint (a seek); the frames of the song dropped from the endpoint. */
    fun flush(): Long = UsbAudioNative.flush(handle)

    /** Stops the stream; the DAC stays taken. [configure] opens a stream again. */
    fun stop() = UsbAudioNative.stop(handle)

    /** What was done on the bus since the last call, in lines (claims and releases with the kernel's errno, requests). */
    fun trace(): String = UsbAudioNative.trace(handle)

    /**
     * Stops, puts the DAC's own volume back where it was found if it was set, releases every interface and asks the
     * kernel's driver back, which returns the DAC to Android. Safe to call twice and on an unplugged device. Returns
     * the log of how it went (empty the second time).
     */
    fun close(): String = UsbAudioNative.close(handle)

    companion object {
        /** Whether this build has the driver at all. */
        val isAvailable: Boolean get() = UsbAudioNative.isLoaded

        /** The library's version line; null when this build has no driver. */
        fun version(): String? = if (UsbAudioNative.isLoaded) UsbAudioNative.version() else null

        /**
         * Takes the DAC over: [fd] is `UsbDeviceConnection.getFileDescriptor()` and [rawDescriptors] its
         * `getRawDescriptors()`. From here on Android's audio system no longer has the DAC, until [close]. When it
         * fails, the message carries what was tried and how each step ended, and nothing stays taken.
         */
        @Throws(UsbAudioException::class)
        fun open(fd: Int, rawDescriptors: ByteArray): UsbAudioDevice {
            if (!UsbAudioNative.isLoaded) {
                throw UsbAudioException(UsbAudioException.UNAVAILABLE, "this build has no USB audio driver")
            }
            return UsbAudioDevice(UsbAudioNative.open(fd, rawDescriptors))
        }
    }
}
