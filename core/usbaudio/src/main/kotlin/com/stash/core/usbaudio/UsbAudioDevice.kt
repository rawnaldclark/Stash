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

/** All that Stash's player asks of an opened DAC ([UsbAudioDevice]); tests stand a fake in its place. */
interface UsbAudioStream : UsbAudioSink {
    fun configure(sampleRate: Int, bits: Int, channels: Int): String
    fun start(level: Int): Int
    fun setLevel(level: Int)
    fun levelScale(): Int
    fun firstLevel(): Int
    fun levelDb(level: Int): Double
    fun pause()
    fun resume()
    fun flush(): Long
    fun stop()
    fun trace(): String
    fun close(): String
}

/**
 * One opened USB DAC, driven by Stash's own driver, past Android's mixer.
 *
 * The order of things: [open], then [configure] for a format, then [start] (or [startFirst]), then [write] from whoever has the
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
 * HEARING SAFETY: the driver bypasses Android's volume. [startFirst] starts quiet, always. [start] and [setLevel] take a
 * level: only ever one the listener chose, for this very DAC (see [UsbAudioNative]).
 */
class UsbAudioDevice private constructor(private val handle: Long) : UsbAudioStream {

    /** The DAC in words: what it offers, each refused setting's reason, what it answered when asked. Changes nothing. */
    fun describe(): String = UsbAudioNative.describe(handle)

    /**
     * Puts the DAC in a format, or fails with [UsbAudioException.NO_FORMAT] and why no setting carries it. Returns
     * what was set and what the DAC said about it (the rate read back, its volume). The queue is emptied. Nothing
     * plays until [startFirst].
     */
    override fun configure(sampleRate: Int, bits: Int, channels: Int): String =
        UsbAudioNative.configure(handle, sampleRate, bits, channels)

    /**
     * Starts playing what is written, at the level a first use of a DAC must start at. Returns what was done. When it
     * is refused ([UsbAudioException.SAFETY], [UsbAudioException.VOLUME]) not one sample was played.
     */
    fun startFirst(): String = UsbAudioNative.startFirst(handle)

    /**
     * Starts playing what is written, fading in, at [level] (0 to [TOP_LEVEL]): the one the listener last chose for this
     * DAC, or [NO_LEVEL], which starts quiet. Returns the level it started at. Refused, not one sample was played.
     */
    override fun start(level: Int): Int = UsbAudioNative.start(handle, level)

    /** Moves the volume to [level], playing or paused. */
    override fun setLevel(level: Int) = UsbAudioNative.setLevel(handle, level)

    /**
     * What the levels move on this DAC as it is configured: [SCALE_DAC], [SCALE_SOFTWARE] or [SCALE_REFUSED]. A level is
     * the same loudness again only on the scale it was chosen on; one chosen on [SCALE_REFUSED] must not be kept.
     */
    override fun levelScale(): Int = UsbAudioNative.levelScale(handle)

    /**
     * Where [start] starts this DAC with [NO_LEVEL]. Like the scale it may be another one after a start, which is when a
     * DAC's own control shows that it does not do as told.
     */
    override fun firstLevel(): Int = UsbAudioNative.firstLevel(handle)

    /** How far below the DAC's full volume [level] is, in dB. */
    override fun levelDb(level: Int): Double = UsbAudioNative.levelDb(handle, level)

    override fun write(data: ByteArray, offset: Int, length: Int): Int = UsbAudioNative.write(handle, data, offset, length)

    override fun endOfStream() = UsbAudioNative.endOfStream(handle)

    override fun pump(waitMs: Int): Boolean = UsbAudioNative.pump(handle, waitMs)

    override fun stats(): UsbAudioStats = UsbAudioStats.from(UsbAudioNative.stats(handle))

    /** Silence instead of the song, with the stream kept running. */
    override fun pause() = UsbAudioNative.pause(handle)

    /** Plays on after [pause], at the level it was at, fading in. */
    override fun resume() = UsbAudioNative.resume(handle)

    /**
     * Drops what is queued here and lets what the DAC was given already play out, some tens of milliseconds (a seek).
     * Returns the frames of the song the DAC was given and did not play.
     */
    override fun flush(): Long = UsbAudioNative.flush(handle)

    /** Stops the stream; the DAC stays taken. [configure] opens a stream again. */
    override fun stop() = UsbAudioNative.stop(handle)

    /** What was done on the bus since the last call, in lines (claims and releases with the kernel's errno, requests). */
    override fun trace(): String = UsbAudioNative.trace(handle)

    /**
     * Stops, puts the DAC's own volume back where it was found if it was set, releases every interface and asks the
     * kernel's driver back, which returns the DAC to Android. Safe to call twice and on an unplugged device. Returns
     * the log of how it went (empty the second time).
     */
    override fun close(): String = UsbAudioNative.close(handle)

    companion object {
        /** The loudest level: the DAC's full volume (`level::TOP` in `jni/src/level.rs`). A step is 1.5 dB near the top. */
        const val TOP_LEVEL = 40

        /** For [start]: the listener has chosen no level for this DAC yet. */
        const val NO_LEVEL = -1

        /** For [levelScale] (`scale_kind` in `jni/src/session.rs`): the DAC's own control, software gain below it. */
        const val SCALE_DAC = 0

        /** The software gain alone: the DAC has no control to use. */
        const val SCALE_SOFTWARE = 1

        /** The software gain alone, because the DAC's control did not do as told. */
        const val SCALE_REFUSED = 2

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
