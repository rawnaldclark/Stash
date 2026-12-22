package com.stash.core.media.output.usb

import android.media.AudioDeviceInfo
import androidx.annotation.OptIn
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.util.UnstableApi
import androidx.media3.common.util.Util
import androidx.media3.exoplayer.audio.AudioOutput
import com.stash.core.usbaudio.UsbAudioException
import com.stash.core.usbaudio.UsbAudioStream
import java.nio.ByteBuffer
import java.util.concurrent.CopyOnWriteArraySet

/**
 * One stream on the USB DAC through Stash's own driver, where [com.stash.core.media.output.StashAudioOutput] otherwise has
 * Android's AudioTrack.
 *
 * Nothing is taken from Android before [play]: a paused app must not hold the DAC. What is written until then (the player
 * fills its output before it starts) waits here, and goes to the driver when [ExclusiveDac] has the DAC in this format.
 *
 * When the DAC goes to someone else or fails ([lose]), the output stage has the player build another output at its
 * position ([mustRebuild]), planned from what is known by then. After an unplug that waits for the pause that is on its
 * way ([ExclusiveDac.lost]), so the song doesn't go on over the phone's speaker.
 *
 * Volume and speed are not here: the output stage applies the player's volume to the samples, and at any speed but 1x
 * it plans Android's mixer. (The speed asked for is remembered all the same: DefaultAudioSink reads it back, and takes
 * the answer over to the output that follows.)
 */
@OptIn(UnstableApi::class)
class ExclusiveAudioOutput internal constructor(
    private val owner: ExclusiveDac,
    internal val dac: AttachedDac,
    internal val format: DacFormat,
    private val audioSessionId: Int,
) : AudioOutput {
    private val listeners = CopyOnWriteArraySet<AudioOutput.Listener>()

    /** Guards [device] and [early]: the DAC's thread hands the stream over between two writes. */
    private val lock = Any()
    private var device: UsbAudioStream? = null
    private val early = ByteArray(EARLY_MS * format.sampleRate / 1000 * format.frameSize)
    private var earlyBytes = 0
    private var scratch = ByteArray(0)

    private var written = 0L
    @Volatile private var played = 0L
    private var playing = false
    private var stopped = false
    private var advancing = false
    @Volatile private var underran = false

    /** The DAC is no longer this stream's, for good. */
    @Volatile internal var isLost = false
        private set
    @Volatile private var waitsForPause = false

    /** The DAC went to another of Stash's streams (a crossfade under way when this output was switched on). */
    @Volatile private var taken = false

    // ---- the DAC's thread ----------------------------------------------------------------------------------

    /** The DAC is in this stream's format: from now on writes go to [stream]. */
    internal fun attach(stream: UsbAudioStream) = synchronized(lock) {
        // The driver's queue is empty now and holds more than was let in here.
        if (earlyBytes > 0) stream.write(early, 0, earlyBytes)
        earlyBytes = 0
        device = stream
    }

    internal fun lose(gone: Boolean = false, taken: Boolean = false) = synchronized(lock) {
        device = null
        waitsForPause = gone
        this.taken = taken
        isLost = true
    }

    internal fun onPlayed(frames: Long, underruns: Long) {
        played = frames
        if (underruns > 0) underran = true
    }

    // ---- the playback thread -------------------------------------------------------------------------------

    /**
     * The song goes on only on another output. Not while paused, nor while another of Stash's streams plays on the DAC:
     * rebuilt then, this one would only take it back from that one, and so on for ever.
     *
     * Never thrown from here: a write of the player's comes in several pieces, and DefaultAudioSink only recovers from a
     * failure when a whole one has gone through before. [com.stash.core.media.output.StashAudioOutput] knows when.
     */
    internal val mustRebuild: Boolean get() = isLost && playing && !waitsForPause && !(taken && owner.busy)

    override fun write(buffer: ByteBuffer, encodedAccessUnitCount: Int, presentationTimeUs: Long): Boolean {
        if (mustRebuild) {
            // To nowhere: the output that follows starts at what was played.
            written += buffer.remaining() / format.frameSize
            buffer.position(buffer.limit())
            return true
        }
        if (isLost && written > 0) return false
        if (underran) {
            underran = false
            if (!stopped) listeners.forEach { it.onUnderrun() }
        }
        while (buffer.hasRemaining()) {
            val taken = synchronized(lock) { device?.let { feed(it, buffer) } ?: keep(buffer) }
            if (taken == 0) break
            written += taken / format.frameSize
        }
        return !buffer.hasRemaining()
    }

    private fun feed(device: UsbAudioStream, buffer: ByteBuffer): Int {
        val length = minOf(buffer.remaining(), CHUNK_FRAMES * format.frameSize)
        if (scratch.size < length) scratch = ByteArray(length)
        val at = buffer.position()
        buffer.get(scratch, 0, length)
        val taken = try {
            device.write(scratch, 0, length)
        } catch (_: UsbAudioException) {
            0 // closed under this write: [lose] is on its way
        }
        buffer.position(at + taken)
        return taken
    }

    private fun keep(buffer: ByteBuffer): Int {
        val length = minOf(buffer.remaining(), early.size - earlyBytes)
        buffer.get(early, earlyBytes, length)
        earlyBytes += length
        return length
    }

    override fun play() {
        playing = true
        advancing = false
        waitsForPause = false
        owner.play(this)
    }

    override fun pause() {
        playing = false
        owner.pause(this)
    }

    /** The end of the stream: what is queued plays out by itself, followed by silence. */
    override fun stop() {
        stopped = true
    }

    override fun flush() {
        // DefaultAudioSink releases its output at every seek and never flushes it. For whoever does: this stream is over.
        lose()
        owner.release(this)
        written = 0
        played = 0
    }

    override fun release() {
        playing = false
        owner.release(this)
        listeners.forEach { it.onReleased() }
        listeners.clear()
    }

    override fun getPositionUs(): Long {
        // The song's last moment went down with the DAC: call it played, or the queue would wait for it for ever. After an
        // unplug only once the listener has paused and plays on, or the next song would start on the phone's speaker.
        val frames = if (isLost && stopped && !waitsForPause) written else minOf(played, written)
        if (playing && !advancing && frames > 0) {
            advancing = true
            listeners.forEach { it.onPositionAdvancing(System.currentTimeMillis()) }
        }
        return Util.sampleCountToDurationUs(frames, format.sampleRate)
    }

    override fun getBufferSizeInFrames(): Long = (early.size / format.frameSize).toLong()

    override fun getSampleRate(): Int = format.sampleRate

    override fun getAudioSessionId(): Int = audioSessionId

    private var parameters = PlaybackParameters.DEFAULT

    override fun getPlaybackParameters(): PlaybackParameters = parameters

    override fun setPlaybackParameters(playbackParams: PlaybackParameters) {
        parameters = playbackParams
    }

    override fun setVolume(volume: Float) = Unit

    override fun isStalled(): Boolean = false

    override fun isOffloadedPlayback(): Boolean = false

    override fun addListener(listener: AudioOutput.Listener) {
        listeners += listener
    }

    override fun removeListener(listener: AudioOutput.Listener) {
        listeners -= listener
    }

    override fun setOffloadDelayPadding(delayInFrames: Int, paddingInFrames: Int) = Unit

    override fun setOffloadEndOfStream() = Unit

    override fun attachAuxEffect(effectId: Int) = Unit

    override fun setAuxEffectSendLevel(level: Float) = Unit

    override fun setPreferredDevice(preferredDevice: AudioDeviceInfo?) = Unit

    private companion object {
        /** What is taken before the DAC is there. Less than the driver's own queue (250 ms), which it all has to fit in. */
        const val EARLY_MS = 200
        const val CHUNK_FRAMES = 4096
    }
}
