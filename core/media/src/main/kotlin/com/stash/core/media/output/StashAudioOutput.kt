package com.stash.core.media.output

import android.media.AudioRouting
import android.media.AudioTrack
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.annotation.OptIn
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.audio.AudioOutput
import androidx.media3.exoplayer.audio.AudioTrackAudioOutput
import androidx.media3.exoplayer.audio.ForwardingAudioOutput
import com.stash.core.media.equalizer.dsp.FloatDspChain
import com.stash.core.media.equalizer.dsp.GainRamp
import com.stash.core.media.output.HiResOutputController.Companion.toOutputDevice
import com.stash.core.media.output.usb.ExclusiveAudioOutput
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Stash's own output stage: the last thing the audio passes through before
 * Android's `AudioTrack`.
 *
 * Media3's `DefaultAudioSink` hands us the decoded audio — float for almost
 * everything, since float output is on — and this stage:
 *
 * 1. runs Stash's Tuning / EQ / bass / loudness / limiter on it in float
 *    ([FloatDspChain]), only while a stage is actually doing something;
 * 2. converts to whatever the AudioTrack was opened with: float for the
 *    shared or rate-matched mixer, the DAC's exact integer format for
 *    bit-perfect ([ConvertingWriter] — exact for ≤24-bit sources, TPDF
 *    dither only where a sample genuinely doesn't fit);
 * 3. in bit-perfect mode, applies the player's volume itself (Android applies
 *    none there), so a duck or a sleep-timer fade still works and unity volume
 *    stays bit-perfect.
 *
 * With nothing to do (the default: EQ off, normalization unmeasured, Tuning at
 * 440 Hz, float in and out) the buffer goes straight to the AudioTrack,
 * untouched and uncopied.
 *
 * Frame accounting is exact (see [ConvertingWriter]). Tuning adds latency (its
 * pitch stage delays the audio by 200 ms, frames still 1:1), and so does the
 * limiter's look-ahead (5 ms) while the settings want it (a curve that shapes
 * the sound, loudness normalization on): in from a stream's first frame, the
 * same for every song, and moved under a playing song only by a change of
 * setting, with a crossfade ([com.stash.core.media.equalizer.dsp.GuardStage]);
 * only while they are in the path, so this stage owns the consequences:
 * - [getPositionUs] reports what is being heard, not what was written, so
 *   lyrics and Listen Together's drift measurement stay in time;
 * - [stop] (end of stream) feeds the stage that much silence so the last
 *   200 ms of the song reach the AudioTrack (DefaultAudioSink waits until
 *   the position reaches what it wrote: without the tail the queue's last
 *   song would never end);
 * - Tuning switched on or off mid-stream rebuilds the stream at its current
 *   position ([requestReplan]), since its delay can't change without a jump;
 * - a stream's first frame is held back, briefly and without blocking, while
 *   its song's tuning reading is on its way ([write]), so the song starts at
 *   the pitch it keeps.
 * Otherwise position, gapless and end-of-stream behave as without us. The
 * AudioTrack's own buffer is kept at Media3's 1x size up to 2x speed
 * ([TrackBufferSizing]).
 *
 * Where a USB DAC changes hands, or the stream is to be rebuilt, it may have to
 * wait before it is heard: see [startTrack].
 */
@OptIn(UnstableApi::class)
class StashAudioOutput(
    private val inner: AudioOutput,
    private val inFormat: SampleFormat,
    private val outFormat: SampleFormat,
    val channelCount: Int,
    /** The stream's sample rate (named apart from AudioOutput.getSampleRate, the track's). */
    val streamSampleRate: Int,
    plan: OutputPlan,
    private val dsp: FloatDspChain,
    private val controller: HiResOutputController,
    val session: OutputSession,
    val platformAttributes: android.media.AudioAttributes,
    /** The speed tier the AudioTrack's buffer was sized for ([TrackBufferSizing.tierFor]). */
    private val bufferTier: Int,
) : ForwardingAudioOutput(inner) {

    /** The plan this stream was built for; degraded to shared if Android rejects the mixer request. */
    @Volatile var plan: OutputPlan = plan
        private set

    private val writer = ConvertingWriter(inFormat, outFormat, channelCount)
    private val inFrameSize = inFormat.frameSize(channelCount)
    private val volume = GainRamp().apply { configure(streamSampleRate) }
    private var playerVolume = 1f
    private var framesWritten = 0L
    private var lastPresentationTimeUs = 0L

    /**
     * Silence still to be pushed through Tuning's stage at end of stream, carrying out the
     * song's last frames; null otherwise. See [stop].
     */
    private var tail: ByteBuffer? = null

    /** [stop] came for this stream (end of stream); only a flush starts it again. */
    private var stopping = false

    @Volatile private var replanRequested = false

    /** The reference this stream is audibly retuned to (null: not retuned), as last published. */
    @Volatile private var publishedTuningHz: Float? = null

    /** Between play() and pause() or release(); see [HiResOutputController.unregister]. */
    @Volatile internal var playing = false
        private set

    private val audioTrack: AudioTrack? = (inner as? AudioTrackAudioOutput)?.audioTrack
    private val routingListener = AudioRouting.OnRoutingChangedListener { controller.onRouted(this) }

    init {
        dsp.configure(streamSampleRate, channelCount)
        dsp.engageTuning(tuningWantedHere())
        publishedTuningHz = if (bitPerfect) null else dsp.retunedToHz
        try {
            controller.register(this)
            Looper.myLooper()?.let { audioTrack?.addOnRoutingChangedListener(routingListener, Handler(it)) }
        } catch (t: Throwable) {
            dsp.release() // nobody will release a stream that never finished being built
            throw t
        }
    }

    private val bitPerfect: Boolean get() = plan.bitPerfect

    /** Android puts no volume on this stream (a bit-perfect mixer, or none at all), so it is done here. */
    private val ownVolume: Boolean get() = plan.bitPerfect || plan.exclusive

    /** play() came, and this stream isn't to be heard yet; see [startTrack]. */
    private var trackWaits = false

    /** [com.stash.core.media.output.usb.ExclusiveDac.losses] when play() came, or the wait began. */
    private var lossesAtPlay = 0

    /** stop() came while [trackWaits]. */
    private var stopWaits = false

    /** The rebuild that was asked for is all this stream still waits for, and since when (below 0: it doesn't). */
    private var rebuildSince = -1L

    /** The rebuild was asked of the player while the stream waited: what is still polled of it until then doesn't start it. */
    private var givenUp = false

    /** This stream is on Stash's own USB driver. */
    private val usb = inner as? ExclusiveAudioOutput

    /** Tuning belongs in this stream: wanted, and not bit-perfect (whose plan never has it). */
    private fun tuningWantedHere(): Boolean = !bitPerfect && dsp.tuningWanted()

    /** How far behind what was written the listener is, from Tuning's stage (0 without it). */
    private val latencyUs: Long
        get() = dsp.latencyFrames.let { if (it == 0) 0L else it * 1_000_000L / streamSampleRate }

    /**
     * Asks for this stream to be rebuilt with a fresh plan (route or mode
     * changed under it). Honoured on the next write while it plays by failing
     * it as "recoverable": ExoPlayer then recreates the audio output in place
     * (a seek to the current position — the same path it uses when Android
     * kills an AudioTrack), and [StashAudioOutputProvider] plans the new one.
     *
     * Only while playing: ExoPlayer turns a second recoverable error into a
     * fatal one until the player is READY again, and a paused or buffering
     * player (one re-buffering after the last rebuild, or a seek) still writes
     * to pre-fill its track. A fatal error would skip the song or switch it to
     * streaming. play() comes only once READY, so the rebuild waits for it.
     */
    fun requestReplan() {
        replanRequested = true
    }

    /** This stream plays through a mixer set to its rate, and goes on doing so. */
    internal val playsOnMatched: Boolean get() = playing && !replanRequested && plan.decision is MixerDecision.Configure

    /** Android refused the mixer preference: carry on, honestly, on the shared mixer. */
    internal fun onMixerRejected() {
        plan = plan.rejected()
        inner.setVolume(playerVolume)
    }

    /**
     * Takes [fresh] in place of the current plan when it configures the
     * hardware identically (equal [OutputPlan.key]), so the signal path shows
     * the current reason and device without rebuilding the stream. Equal keys
     * mean the same mixer path, so volume and DSP handling don't change.
     */
    internal fun adopt(fresh: OutputPlan) {
        if (fresh.key == plan.key) plan = fresh
    }

    override fun write(buffer: ByteBuffer, encodedAccessUnitCount: Int, presentationTimeUs: Long): Boolean {
        lastPresentationTimeUs = presentationTimeUs
        if (!startTrack() && rebuildSince < 0) return false
        // Tuning switched on or off under this stream. Before its first frame (or after a
        // flush) the stage just steps in or out; mid-stream its delay would skip or repeat a
        // moment, so the stream is rebuilt at its position instead, like a route change: once it
        // plays (see requestReplan). Until then it carries on as it is, and a change undone in the
        // meantime (432, then back to 440, while re-buffering) rebuilds nothing.
        if (dsp.tuningEngaged != tuningWantedHere()) {
            if (framesWritten == 0L) dsp.engageTuning(!dsp.tuningEngaged) else if (playing) replanRequested = true
        }
        // A retuned song is shifted by one amount from its first frame to its last. While that amount is
        // still being looked up (its row read, a piece of it measured), nothing of the stream is written yet:
        // "not taken" here is what a full AudioTrack answers, and DefaultAudioSink offers the same buffer again
        // on the player's next pass. The wait is bounded (SongShiftHold.START_WAIT_MS) and only where the
        // frame would follow silence anyway: a stream's first, or the next song's after the player ran dry
        // waiting for it (a stream found late). Never mid-song, never at a gapless join.
        if (dsp.tuningEngaged && !bitPerfect && !stopping && !session.shift.isSettled()) {
            if ((framesWritten == 0L || ranDry()) && !session.shift.readyToStart()) return false
        }
        // The DAC went from under the stream: what follows is another output's, planned from what is known by now.
        if (usb?.mustRebuild == true) replanRequested = true
        // DefaultAudioSink only treats the error as recoverable once audio has
        // been written; before that it would be fatal, so wait one buffer.
        if (replanRequested && framesWritten > 0 && playing) {
            replanRequested = false
            givenUp = trackWaits
            throw AudioOutput.WriteException(AudioTrack.ERROR_DEAD_OBJECT, /* isRecoverable= */ true)
        }
        val dspOn = !bitPerfect && dsp.isActive()
        val softVolume = ownVolume && (playerVolume != 1f || volume.isActive)
        val before = buffer.position()
        val handled = if (!writer.hasPending && !dspOn && !softVolume && inFormat == outFormat) {
            inner.write(buffer, encodedAccessUnitCount, presentationTimeUs)
        } else {
            writer.write(
                buffer,
                process = { samples, frames ->
                    if (dspOn) dsp.process(samples, frames)
                    if (softVolume) volume.apply(samples, frames, channelCount)
                },
                sink = { out -> inner.write(out, 1, presentationTimeUs) },
            )
        }
        framesWritten += (buffer.position() - before) / inFrameSize
        // Frames went out without the chain: the stream has started, so a limiter wanted later fades its delay in.
        if (!dspOn && buffer.position() > before) dsp.bypassed()
        publishTuning()
        return handled
    }

    /**
     * True when the AudioTrack has played all it was given: the listener hears silence, so the next frame
     * needn't follow at once. (What Tuning's stage still holds of the last song comes out with the next frames.)
     */
    private fun ranDry(): Boolean {
        val handedOver = framesWritten - dsp.latencyFrames
        if (handedOver <= 0) return true
        val played = super.getPositionUs()
        return played >= handedOver * 1_000_000L / streamSampleRate - RAN_DRY_SLACK_US
    }

    /** Tells the controller when what this stream is retuned to changed (the signal path says it). */
    private fun publishTuning() {
        val hz = if (bitPerfect) null else dsp.retunedToHz
        if (hz != publishedTuningHz) {
            publishedTuningHz = hz
            controller.onTuningApplied(this)
        }
    }

    override fun play() {
        playing = true
        lossesAtPlay = controller.exclusiveDac.losses
        rebuildSince = -1L
        givenUp = false
        trackWaits = rebuildComes() || !controller.activate(this)
        if (!trackWaits) playNow()
    }

    private fun playNow() {
        super.play()
        if (stopWaits) {
            stopWaits = false
            stop()
        }
    }

    /**
     * Starts a stream that play() came for and that had to wait. Polled from [write] and [getPositionUs]. False: it isn't to
     * be heard yet, and nothing is taken meanwhile. It waits
     * - for the DAC to be back with Android, or for the listener's answer to Android's question about it
     *   ([HiResOutputController.mustWait]). When the DAC goes instead, for ever: the song would start on the phone's speaker.
     *   The listener's next play() starts it wherever it goes then;
     * - for the rebuild that was asked for while it was paused, or that the answer brought: begun as it is, a moment of the
     *   song would come out of an output that is over, as loud as that one is.
     *
     * A song that already plays falls silent for the question as well, and goes on from there.
     */
    private fun startTrack(): Boolean {
        if (!trackWaits) {
            val losses = controller.exclusiveDac.losses
            if (!playing || stopping || !controller.awaitsAnswer(this)) return true
            lossesAtPlay = losses
            trackWaits = true
            super.pause()
            return false
        }
        // In this order: a question that is over because the DAC went has been counted as a loss by then, and one that was
        // answered has had this stream planned again.
        if (givenUp || controller.mustWait(this) || controller.exclusiveDac.losses != lossesAtPlay) {
            rebuildSince = -1L
            return false
        }
        if (rebuildComes() || !controller.activate(this)) return false
        trackWaits = false
        playNow()
        return true
    }

    /**
     * This stream is about to be rebuilt: the next write sees to it ([requestReplan]). No write follows when all of the song
     * was written before, or when its source has dried up: then it plays what it has.
     */
    private fun rebuildComes(): Boolean {
        val now = session.nowMs()
        if (!replanRequested || stopping || stopWaits) {
            rebuildSince = -1L
        } else if (rebuildSince < 0) {
            rebuildSince = now
        } else if (now - rebuildSince > REBUILD_WAIT_MS) {
            rebuildSince = -1L
            return false
        }
        return rebuildSince >= 0
    }

    override fun pause() {
        playing = false
        trackWaits = false
        super.pause()
    }

    override fun flush() {
        // Mirrors DefaultAudioSink, which zeroes its written-frame count on
        // flush: a replan thrown before any new audio is written after a seek
        // would reach it as NON-recoverable and stop playback.
        framesWritten = 0
        tail = null
        stopping = false
        stopWaits = false
        writer.flush()
        dsp.reset()
        volume.snapTo(playerVolume)
        super.flush()
    }

    override fun setVolume(volume: Float) {
        playerVolume = volume
        if (ownVolume) {
            // Android applies no volume to a bit-perfect stream, nor to one on
            // Stash's own USB driver: do it here, ramped, and keep the track itself at unity.
            this.volume.setTarget(volume)
            inner.setVolume(1f)
        } else {
            inner.setVolume(volume)
        }
    }

    override fun setPlaybackParameters(playbackParams: PlaybackParameters) {
        super.setPlaybackParameters(playbackParams)
        val speed = playbackParams.speed
        if (session.speed != speed) {
            session.speed = speed
            // Crossing 2x either way: a track sized for its new speed. Above
            // that this buffer would run thin; below, the doubled one only
            // delays the EQ. Listen Together's nudges and 0.5–2x never cross.
            if (TrackBufferSizing.tierFor(speed) != bufferTier) requestReplan()
            controller.onSpeedChanged(this)
        }
    }

    /**
     * The listener's position: the AudioTrack's, less Tuning's delay while its stage is in the
     * path. DefaultAudioSink uses this for the playback position (lyrics, seeking, Listen
     * Together's drift) and for "has everything played", so it must be the audible one.
     *
     * At end of stream it also feeds the AudioTrack the rest of the tail as room frees up
     * ([stop]); the sink polls this until the position reaches what it wrote.
     */
    override fun getPositionUs(): Long {
        if (startTrack() && tail != null && pushTail()) super.stop()
        val position = super.getPositionUs()
        val lag = latencyUs
        return if (lag == 0L || position <= 0L) position else maxOf(0L, position - lag)
    }

    /**
     * End of stream: with Tuning in the path, the song's last 200 ms are still inside its stage.
     * Feed it as much silence as its delay, through the same writer, so they reach the AudioTrack
     * and the written and played frame counts meet; only then stop the AudioTrack (which plays out
     * what it holds). What the AudioTrack has no room for yet goes in from [getPositionUs], which
     * the sink keeps polling. Without Tuning this is the plain stop.
     */
    override fun stop() {
        if (stopping) return
        if (trackWaits) {
            stopWaits = true
            return
        }
        stopping = true
        val lag = dsp.latencyFrames
        if (lag > 0 && !bitPerfect) {
            tail = ByteBuffer.allocateDirect(lag * inFrameSize).order(ByteOrder.nativeOrder())
            if (!pushTail()) return
        }
        super.stop()
    }

    /** Writes what the AudioTrack takes of [tail]; true once all of it is in. */
    private fun pushTail(): Boolean {
        val t = tail ?: return true
        val done = try {
            writer.write(
                t,
                process = { samples, frames -> dsp.process(samples, frames, tail = true) },
                sink = { out -> inner.write(out, 1, lastPresentationTimeUs) },
            )
        } catch (e: Exception) {
            // The AudioTrack is gone (or refused the write): nothing more can be played from it.
            Log.w(TAG, "tuning tail not written: ${e.javaClass.simpleName}")
            true
        }
        if (done) tail = null
        return done
    }

    override fun release() {
        try {
            playing = false
            trackWaits = false
            tail = null
            audioTrack?.removeOnRoutingChangedListener(routingListener)
            controller.unregister(this)
            super.release()
        } finally {
            dsp.release() // the pitch stage's native memory, whatever happened above
        }
    }

    private companion object {
        const val TAG = "StashAudioOutput"

        /** [ranDry] calls the AudioTrack empty this close to its end: one player pass, nothing a listener hears as a gap. */
        const val RAN_DRY_SLACK_US = 20_000L

        /** How long a stream that is to be rebuilt waits for the write that does it. The player's come every 10 ms or so. */
        const val REBUILD_WAIT_MS = 1_000L
    }

    /** What this stream looks like right now, for the signal path. */
    internal fun pathState(): OutputPathState {
        val p = plan
        val decision = p.decision
        val routed = audioTrack?.routedDevice ?: p.device
        return OutputPathState(
            sampleRate = streamSampleRate,
            channelCount = channelCount,
            decodedFormat = inFormat,
            trackFormat = outFormat,
            mixer = p.mixerPath,
            mixerSampleRate = when (decision) {
                is MixerDecision.Configure -> decision.option.sampleRate
                is MixerDecision.Exclusive -> decision.format.sampleRate
                is MixerDecision.Shared -> controller.sharedMixerSampleRate()
            },
            mixerFormat = when (decision) {
                is MixerDecision.Configure -> decision.option.format
                is MixerDecision.Exclusive -> decision.format.sample
                is MixerDecision.Shared -> null
            },
            device = (decision as? MixerDecision.Exclusive)?.let { OutputDevice(OutputDeviceKind.USB, it.dac.name) }
                ?: routed?.toOutputDevice(),
            mode = controller.mode,
            bitPerfectMiss = (decision as? MixerDecision.Configure)?.bitPerfectMiss,
            sharedReason = (decision as? MixerDecision.Shared)?.reason,
            offeredRates = (decision as? MixerDecision.Shared)?.offeredRates.orEmpty(),
            tuningHz = publishedTuningHz,
            exclusiveMiss = p.exclusiveMiss,
        )
    }
}
