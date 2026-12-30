package com.stash.core.media.equalizer.dsp

import com.stash.core.media.equalizer.EqMath
import com.stash.core.media.equalizer.EqPlan
import com.stash.core.media.equalizer.EqState
import com.stash.core.media.equalizer.LoudnessState
import com.stash.core.media.equalizer.SongVolume
import com.stash.core.media.tuning.SongShift
import com.stash.core.model.TuningMath
import kotlin.math.pow

/**
 * Songs whose own tunings are closer than this join on the one pitch stage, which takes the next song's ratio at
 * the join; further apart, the next song gets a stage of its own ([FloatDspChain.handOver] says why). Three cents
 * is under what is heard as a change of pitch, over the tenth of a second it lasts.
 */
internal const val JOIN_ON_ONE_STAGE_CENTS = 3f

/**
 * Which DSP stages change the signal for a given pref state.
 *
 * The single source of truth for "is the EQ doing anything": [FloatDspChain]
 * gates every stage on it, and the signal-path UI reads it to say whether the
 * output is untouched.
 */
data class DspActivation(
    /** A graphic band is away from 0 dB (the equalizer on). */
    val eq: Boolean,
    /** Bass or Treble is away from 0 dB (the equalizer on). */
    val tone: Boolean,
    val loudness: Boolean,
    /** Tuning's pitch stage is in the path (a reference other than 440 Hz). */
    val tuning: Boolean = false,
    /** Loudness normalization is switched on, whatever this song's gain: any song may be lifted. */
    val loudnessOn: Boolean = false,
    /** The volume boost is up. */
    val boost: Boolean = false,
    /** This song has a volume of its own ([SongVolume]). */
    val songVolume: Boolean = false,
    /** Any song's own volume is above 0, this one's or another's. */
    val songsRaised: Boolean = false,
) {
    /**
     * The settings let something push a peak over full scale, so the limiter ([GuardStage]) and its delay are in the
     * path: the curve shapes the sound (its boosts play as set, and the limiter takes what goes over), loudness
     * normalization is on (any song may be lifted), the volume boost is up, or some song has a volume of its own above
     * 0. Settings only, never this song's own gain, so the delay does not move from one song to the next.
     */
    val guard: Boolean get() = eq || tone || loudnessOn || boost || songsRaised

    /** True when any stage would alter a single sample. */
    val any: Boolean get() = eq || tone || loudness || tuning || boost || songVolume
}

fun dspActivation(
    eq: EqState,
    loudness: LoudnessState,
    tuning: Boolean = false,
    songDb: Float = 0f,
    songsRaised: Boolean = false,
) = DspActivation(
    eq = eq.on && eq.bands.any { it != 0.0 },
    tone = eq.on && (eq.bass != 0.0 || eq.treble != 0.0),
    // Normalization is "on" by default, but a track it hasn't measured (or one
    // already at the target) gets 0 dB — no reason to touch a single sample.
    loudness = loudness.enabled && loudness.currentTrackGainDb != 0f,
    tuning = tuning,
    loudnessOn = loudness.enabled,
    boost = loudness.boostDb > 0f,
    songVolume = songDb != 0f,
    songsRaised = songsRaised,
)

/** [DspActivation.guard] for [plan], [loudness] and [songs], allocating nothing (the playback thread asks on every write). */
internal fun guardWanted(plan: EqPlan, loudness: LoudnessState, songs: SongVolume = SongVolume.NONE): Boolean =
    plan.shapes || loudness.enabled || loudness.boostDb > 0f || songs.anyRaised()

/**
 * A song's own volume, Stash's equalizer (ten bands, Bass and Treble), loudness normalization, volume boost and limiter
 * as one float chain, run by the output stage on interleaved float PCM in place.
 *
 * Replaces the old per-stage Media3 AudioProcessors, which could only work on
 * 16-bit audio (Media3 skips user processors on its high-resolution float
 * path) — so 24-bit FLAC was truncated to 16 bits before the EQ ever saw it,
 * and every one of the five stages then converted int16 → float → int16 again,
 * truncating (not rounding, not dithering) each time.
 *
 * Here the audio stays float from decoder to output, the filters run in double
 * precision (a float biquad at 60 Hz / 192 kHz has poles so close to the unit
 * circle that its rounding noise is audible), and when every stage is inactive
 * [process] is never called — the samples go to the output untouched.
 *
 * Two stages delay the audio, frames still 1:1: Tuning's pitch stage
 * ([PitchStage]) and the limiter's look-ahead ([GuardStage]). Together they are
 * [latencyFrames]; the output stage compensates the position for that and
 * drains the tail at end of stream. Tuning is in the path only while
 * [tuningEngaged], decided at stream boundaries ([engageTuning]): at 440 Hz it
 * isn't there at all, so the samples pass untouched and it costs nothing.
 *
 * **The equalizer plays as set, and never clips a boost** ([EqStage]): nothing
 * is made quieter in front of the curve (the shared spec of 12-17), so a boost
 * is louder, as in any equalizer, and on a loud master it goes over full
 * scale: [LookAheadLimiter] behind it (−1 dBFS, true peak) takes only what
 * would. A change glides in eq.rs's order (filters falling before those
 * rising), so no moment is louder than the louder of its two ends. The curve
 * comes worked out ([EqPlan], off this thread): nothing here solves it.
 * The limiter is in the path while the settings say a peak may be pushed up:
 * a curve that shapes the sound, loudness normalization on, the volume
 * boost up, or any song turned up ([DspActivation.guard]). Never this song's own gain: its delay is the same for
 * every song, so a gapless join never moves it, and it changes under a playing
 * song only when the listener changes a setting (a 15 ms crossfade:
 * [GuardStage]). A boost waits for it to be in ([GuardStage.ready], 20 ms): a
 * curve switched on under a song rises only once the limiter, look-ahead and
 * all, is there to catch it, never into the fade's hard clamp. With the equalizer off, loudness off, no volume boost,
 * no song turned up and Tuning at 440, nothing is in the path: no limiter, no delay, not a sample touched.
 *
 * **The volume boost** ([LoudnessState.boostDb]) is the listener's "louder than the phone goes": one gain for every
 * song, behind the equalizer and the song's own loudness gain, in front of the limiter. Where a song leaves room it
 * is simply that much louder; where it doesn't, the limiter takes the peaks, as it does behind a curve that boosts, so
 * a song that is mastered loud gains less. Like a curve, it rises only once the limiter is in ([GuardStage.ready]),
 * and slowly ([BOOST_RAMP_MS]). Whatever it is set to, nothing leaves here over the ceiling.
 *
 * **A song's own volume** ([SongVolume]) is the first thing its frames meet, before Tuning and the equalizer: as if the
 * recording itself were louder or quieter. So where two songs join, each has its own to the frame, also while the pitch
 * stage still plays out the end of the one before; a gain further back would have to be told when that is over. A song
 * that joins the last one takes its own over [JOIN_RAMP_MS] (a step under music that runs on across the join is a click);
 * moved by the listener under a playing song, it glides as the boost does. Up, it waits for the limiter like the boost.
 *
 * **A song's shift never moves while it plays.** How far a song sits from the
 * 440 grid is asked once, at the first frame of its play ([SongShift.cents]),
 * and held to its last. When the next song follows on the same stream (a
 * gapless join) and its ratio is another, the stage is not retuned under the
 * old song's tail: a second stage takes the new song from its first frame while
 * the first plays out what it still holds, and the two are added ([handOver]).
 * Each song goes through one stage at one ratio, start to end. Only the
 * listener moving the reference (432 to 444) changes the ratio of a song that
 * is playing.
 *
 * Order: the song's own volume → Tuning → pre-gain (0 dB, or while comparing the compare level) → 10 bands → bass shelf →
 * treble shelf → loudness gain → volume boost → look-ahead limiter.
 *
 * **Peaks while shifting** ([limitWhileTuned], set for every stream that plays): a
 * tempo-keeping pitch shift grows back the peaks a loud master's limiting took off (2 to 5 dB
 * on real masters). The level is left alone: Tuning changes the pitch and nothing else (the
 * owner, 12-18; it was 3 dB down before). While the audio coming out of the pitch stage is
 * shifted (a ratio other than 1), [LookAheadLimiter] brings down the peaks that go over,
 * without clipping, and only those. It follows the audio, not the input: at a gapless join it
 * switches where the next song comes out of the stage. Its look-ahead is a delay, and part of
 * [latencyFrames] while Tuning is in the path
 * (there it is the one limiter, in from the stream's start, for the equalizer too). Not
 * shifting (Tuning off, or a play at a ratio of exactly 1) it touches no sample on
 * Tuning's account: the output is the Tuning-off output, delayed, sample for sample. (Coming
 * from a shifted song, a reduction the limiter was making lets go, within a second.)
 *
 * State is sampled once per [process] call through the suppliers (a volatile
 * StateFlow read), so a pref change lands within one chunk (~46 ms) of being
 * worked out (the equalizer's a few ms after the change: [EqPlan]).
 * Not thread-safe: one instance per output, used on the playback thread.
 */
class FloatDspChain(
    /** The equalizer's settings, worked out ([EqPlan]): read on every buffer, never worked out here. */
    private val eqPlan: () -> EqPlan,
    private val loudnessState: () -> LoudnessState,
    /** Tuning's reference (A4, Hz); 440 keeps the pitch stage out. */
    private val tuningHz: () -> Float = { TuningMath.STANDARD_HZ },
    /** Builds the pitch stage for a stream; [PitchStageFactory.NONE] where there is no engine. */
    private val pitchStages: PitchStageFactory = PitchStageFactory.NONE,
    /**
     * Which play the frames belong to, and how far its song sits from the 440 grid, in cents (its own tuning,
     * as measured; 0 for a standard recording or one with no reading). The stage shifts by the reference over
     * the song's tuning.
     */
    private val song: SongShift = SongShift.STANDARD,
    /** Hears what the pitch stage puts out, to check where it landed; null where nothing listens. */
    private val monitor: com.stash.core.media.tuning.TuningMonitor? = null,
    /**
     * Hears the song itself, before the pitch stage, while [SongShift.measure] says it has no settled reading:
     * a song played for the first time is measured as it plays, for its next play.
     */
    private val songMonitor: com.stash.core.media.tuning.TuningMonitor? = null,
    /** The volume the listener gave the song the frames belong to. */
    private val songVolume: SongVolume = SongVolume.NONE,
) {
    private var sampleRate = 0
    private var channels = 0

    private var tuner: PitchStage? = null
    private var tunerHz = TuningMath.STANDARD_HZ
    private var tunerCents = 0f

    /** The play [tunerCents] was asked for; meaningless until [songBound]. */
    private var boundSerial = 0

    /** False from a stream boundary until its first frame arrives: that frame's play is asked for its offset. */
    private var songBound = false

    /**
     * The second stage of a hand-over: while [draining] is above 0 it is playing out the previous song's last
     * frames at that song's ratio; otherwise it waits, empty, for the next join (null until the first one).
     */
    private var other: PitchStage? = null
    private var draining = 0
    private var silence = FloatArray(0)

    /** The engine couldn't be built for this stream: Tuning stays out of it. */
    private var tunerMissing = false

    /** Whether Tuning's pitch stage is in this stream's path. Changes only through [engageTuning]. */
    var tuningEngaged = false
        private set

    /**
     * How far behind its input the audio coming out is, in frames: the pitch stage's delay and the limiter's while
     * they are in the path (the limiter's from the start of a fade in to the end of a fade out: [GuardStage]); 0
     * with neither.
     */
    val latencyFrames: Int
        get() {
            val limiterLag = if (tuningEngaged && limitWhileTuned) guard.limiter.delayFrames else guard.latencyFrames
            return (if (tuningEngaged) tuner?.latencyFrames ?: 0 else 0) + limiterLag
        }

    /**
     * The reference this stream is retuned to right now, or null when it isn't (no stage, or a
     * stage still in the path at 440 until its rebuild). What the signal path says.
     */
    val retunedToHz: Float? get() = tunerHz.takeIf { tuningEngaged && TuningMath.isRetuned(it) }

    /** The song's own volume, and the play it was last asked for; meaningless until [ownBound] (a stream's first frame). */
    private val own = GainRamp()
    private var ownSerial = 0
    private var ownBound = false

    /** Frames that went into the pitch stage turned up by a song's own volume and haven't all come out: the limiter's to hold. */
    private var raisedInside = 0

    private val eqStage = EqStage()
    private val loudness = GainRamp()
    private val boost = GainRamp()

    /** The one limiter, and its delay's crossfade in and out ([GuardStage]). */
    private val guard = GuardStage()

    /**
     * The limiter on what a pitch shift does to a loud master's peaks (see the class comment). Set once, before
     * [configure], by what builds the chain for a stream that plays
     * ([com.stash.core.media.output.StashAudioOutputProvider]): with Tuning in the path the limiter is then in from
     * the stream's first frame to its last, its delay part of Tuning's. Left false (tests that look at the stage
     * alone), Tuning has no limiter of its own: what a shift adds goes through as it comes.
     */
    var limitWhileTuned = false

    /** The look-ahead limiter limits what goes into it now: anything that may be shifted. */
    private var limitOn = false

    /**
     * A change of [limitOn] to [shiftedNext], due this many frames from the start of the next
     * [process] (where the next song's first frame comes out of the stage); 0 when none is due.
     */
    private var shiftSwitchIn = 0
    private var shiftedNext = false

    val isConfigured: Boolean get() = sampleRate > 0

    /** The pre-gain the equalizer plays at now, in dB (tests). */
    internal val preGainDb: Double get() = eqStage.gainDb

    /** Frames the limiter has turned down since [configure] (tests: "the limiter stayed idle"). */
    internal val limitedFrames: Long get() = guard.limiter.reducedFrames

    fun configure(sampleRate: Int, channels: Int) {
        require(sampleRate > 0 && channels > 0) { "bad format $sampleRate Hz × $channels" }
        if (sampleRate != this.sampleRate || channels != this.channels) {
            // A stage is built for one format: drop it, and let engageTuning build the next.
            releaseTuner()
            tuningEngaged = false
            tunerMissing = false
        }
        this.sampleRate = sampleRate
        this.channels = channels
        own.configure(sampleRate, BOOST_RAMP_MS)
        eqStage.configure(sampleRate, channels)
        loudness.configure(sampleRate)
        boost.configure(sampleRate, BOOST_RAMP_MS)
        guard.configure(sampleRate, channels)
        reset()
    }

    /**
     * A stream boundary (its start, a seek, a flush): filter and envelope state cleared, the
     * limiter emptied and free to take its place at the next frame. Gains jump straight to
     * their targets: a ramp across a seek would just be a fade-in of new audio.
     */
    fun reset() {
        guard.reset()
        shiftSwitchIn = 0
        if (tuningEngaged) tuner?.reset()
        // What comes next is asked for its own offset (the same one, when it is the same song after a seek).
        songBound = false
        draining = 0
        // So is its own volume, which its first frame then has at once.
        ownBound = false
        raisedInside = 0
        own.snapTo(1f)
        eqStage.setTarget(eqPlan())
        eqStage.snap()
        val ld = loudnessState()
        loudness.snapTo(loudnessTarget(ld))
        boost.snapTo(boostTarget(ld))
    }

    /**
     * Frames of this stream went to the output without passing through here (nothing was active, or
     * the stream is bit-perfect): it has started, so the limiter's delay can only fade in from now on, and a song's own
     * volume only glide in.
     */
    fun bypassed() {
        guard.bypassed()
        ownSerial = songVolume.serial()
        ownBound = true
    }

    /**
     * True when [process] would change the signal right now, or the settings want the limiter's delay in the
     * path ([DspActivation.guard]: from a stream's first frame, so it never has to fade in under a song). Cheap,
     * nothing allocated: asked on every write.
     */
    fun isActive(): Boolean {
        if (!isConfigured) return false
        if (tuningEngaged) return true
        val plan = eqPlan()
        val ld = loudnessState()
        // DspActivation.any (loudness's own gain is inside loudness.enabled), and the guard.
        return guardWanted(plan, ld, songVolume) || eqStage.inPath || loudness.isActive || boost.isActive || guard.inPath ||
            own.isActive || songVolume.db() != 0f
    }

    /**
     * Whether Tuning wants the pitch stage in the path right now: a reference other than 440 Hz,
     * and an engine for this stream. The output stage compares it with [tuningEngaged] on each
     * write; a difference mid-stream means a rebuild (the delay can't change without a jump).
     */
    fun tuningWanted(): Boolean = isConfigured && !tunerMissing && TuningMath.isRetuned(tuningHz())

    /**
     * Puts the pitch stage in the path ([on]) or takes it out, empty either way. Only at a stream
     * boundary (before the first frame, or after a flush): the stage's delay moves the audio.
     */
    fun engageTuning(on: Boolean) {
        if (!on) {
            tuningEngaged = false
            releaseTuner()
            guard.reset()
            return
        }
        if (!isConfigured) return
        val stage = tuner ?: runCatching { pitchStages.create(sampleRate, channels) }.getOrNull()
        if (stage == null) {
            tunerMissing = true
            tuningEngaged = false
            return
        }
        tuner = stage
        stage.reset()
        tunerHz = TuningMath.sanitize(tuningHz())
        // The song's own offset is asked at its first frame ([startSong]), not here: a stream is built before
        // its song's reading may have arrived, and the output stage holds the first frame back for it.
        tunerCents = 0f
        stage.setFactor(TuningMath.factor(tunerHz, tunerCents))
        songBound = false
        draining = 0
        guard.reset()
        shiftSwitchIn = 0
        monitor?.restart()
        tuningEngaged = true
    }

    /** Frees the pitch stage (the output was released). */
    fun release() {
        tuningEngaged = false
        releaseTuner()
    }

    private fun releaseTuner() {
        tuner?.release()
        tuner = null
        other?.release()
        other = null
        draining = 0
        songBound = false
    }

    /** The factor the stage is shifting by right now (1 without it): tests, and the proof scripts. */
    internal val appliedFactor: Float get() = if (tuningEngaged && tuner != null) TuningMath.factor(tunerHz, tunerCents) else 1f

    /**
     * Processes [frames] interleaved frames of [samples] in place.
     *
     * @param tail the frames are the silence that carries a stream's last frames out of the pitch stage at its
     *   end ([com.stash.core.media.output.StashAudioOutput.stop]): they belong to the song that just ended,
     *   whatever the player has moved on to since, so no song is asked about.
     */
    fun process(samples: FloatArray, frames: Int, tail: Boolean = false) {
        if (!isConfigured || frames <= 0) return
        val plan = eqPlan()
        val ld = loudnessState()
        // A sample that is not a number is taken as silence, whichever stages are in: it would poison a filter's
        // state, or reach the output as it is behind a gain alone (finite samples are not touched).
        for (i in 0 until frames * channels) if (!samples[i].isFinite()) samples[i] = 0f

        // What pushes the sound up waits while the limiter fills and fades in (its first 20 ms).
        val tunedNet = tuningEngaged && limitWhileTuned
        val wanted = guardWanted(plan, ld, songVolume)
        val netReady = tunedNet || guard.ready || !wanted

        val raised = playSongVolume(samples, frames, tail, netReady)

        // Then Tuning, so the limiter at the end catches what it adds.
        var stage = tuner
        if (tuningEngaged && stage != null) {
            if (!tail) {
                val serial = song.serial()
                if (!songBound) {
                    startSong(stage, serial)
                } else if (serial != boundSerial) {
                    handOver(serial)
                    stage = tuner ?: stage
                }
                if (songMonitor != null && song.measure()) songMonitor.offer(samples, frames, channels, sampleRate)
            }
            // The listener moved the reference (432 to 444): that changes the factor at once, with the song's
            // offset as it was fixed. 440 while still engaged (Tuning was just switched off) is factor 1 until
            // the rebuild. Nothing else moves the factor of a song that is playing.
            val hz = TuningMath.sanitize(tuningHz())
            if (hz != tunerHz) {
                tunerHz = hz
                val factor = TuningMath.factor(tunerHz, tunerCents)
                stage.setFactor(factor)
                shiftComesOut(factor != 1f, inPlace = true)
                monitor?.restart() // what was heard was at the old factor
            }
            stage.process(samples, frames)
            if (draining > 0) addPreviousSongsTail(samples, frames)
            monitor?.offer(samples, frames, channels, sampleRate)
        }

        // The ten bands, Bass and Treble (and the compare level), gliding to any change in eq.rs's order. A change
        // that would bring the curve in waits for the limiter: the boost rises once it, look-ahead and all, is there to
        // take what goes over. Until then only the song's own peaks over the ceiling meet the fade's clamp, never a boost.
        if (netReady) eqStage.setTarget(plan)
        eqStage.process(samples, 0, frames)

        loudness.setTarget(loudnessTarget(ld))
        if (loudness.isActive) loudness.apply(samples, frames, channels)
        // The volume boost waits for the limiter as a curve does.
        if (netReady) boost.setTarget(boostTarget(ld))
        if (boost.isActive) boost.apply(samples, frames, channels)

        // The limiter limits while something can push this song's peaks up: the curve as set (while it waits for the
        // limiter to be in, too: the fade in is held under the ceiling as it always was), the curve gliding to flat,
        // the compare level, loudness lifting it, the volume boost, or its own volume. That follows the song and costs
        // nothing to change. Its delay follows the settings only (the curve, loudness switched on, the boost, any song
        // turned up): this song's own gain never moves it.
        val limit = plan.shapes || eqStage.shaping || (ld.enabled && ld.currentTrackGainDb > 0f) || loudness.current > 1f ||
            ld.boostDb > 0f || boost.current > 1f || raised
        if (tuningEngaged && limitWhileTuned) {
            // Tuning's limiter is in from the stream's start: the equalizer's net is the same one.
            limitTuned(samples, frames, limit)
        } else {
            guard.process(samples, 0, frames, wanted = wanted || limit, limit = limit, frozen = tail)
        }
    }

    /**
     * The song's own volume on the frames as they come in (see the class comment); a stream's [tail] is silence, and
     * belongs to no song.
     *
     * @param netReady the limiter is there to take what goes over: until then nothing is turned up.
     * @return something turned up is on its way out of here with these frames (through the pitch stage, later than it
     *   went in): the limiter has to limit.
     */
    private fun playSongVolume(samples: FloatArray, frames: Int, tail: Boolean, netReady: Boolean): Boolean {
        val before = own.current
        if (!tail) {
            val serial = songVolume.serial()
            val db = songVolume.db()
            val target = if (db != 0f) dbToLinear(db) else 1f
            when {
                !ownBound -> own.snapTo(target)
                target > before && !netReady -> Unit
                else -> own.setTarget(target, if (serial != ownSerial) JOIN_RAMP_MS else BOOST_RAMP_MS)
            }
            ownBound = true
            ownSerial = serial
        }
        if (own.isActive) own.apply(samples, frames, channels)
        if (before > 1f || own.current > 1f) {
            raisedInside = frames + if (tuningEngaged) tuner?.latencyFrames ?: 0 else 0
        }
        val raised = raisedInside > 0
        raisedInside = (raisedInside - frames).coerceAtLeast(0)
        return raised
    }

    /**
     * What goes into the pitch stage from here is [shifted] or not. The limiter goes to that where it
     * comes out, [PitchStage.latencyFrames] from here: at a join, where the next song's first frame is heard,
     * so a song is limited (or left alone) from its own first frame, not from the last one's last fifth of
     * a second.
     *
     * @param inPlace the one stage takes the new ratio now (songs within [JOIN_ON_ONE_STAGE_CENTS], the reference
     *   moved): what it still holds of before comes out at the new ratio too, so the limiter takes that on at
     *   once. A hand-over plays it out at its own ratio, as it was limited.
     */
    private fun shiftComesOut(shifted: Boolean, inPlace: Boolean) {
        // A switch still on its way (a song shorter than the stage's delay) may be shifted audio yet to come out.
        if (shiftSwitchIn > 0 && shiftedNext) limitOn = true
        if (inPlace && shifted) limitOn = true
        shiftedNext = shifted
        shiftSwitchIn = (tuner?.latencyFrames ?: 0).coerceAtLeast(1)
    }

    /**
     * The look-ahead limiter on what comes out of the pitch stage (see the class comment): it limits shifted
     * audio, and anything while [eqWants] it.
     */
    private fun limitTuned(samples: FloatArray, frames: Int, eqWants: Boolean) {
        var at = 0
        while (at < frames) {
            val n = if (shiftSwitchIn > 0) minOf(shiftSwitchIn, frames - at) else frames - at
            guard.limiter.process(samples, n, channels, from = at, limit = limitOn || eqWants)
            at += n
            if (shiftSwitchIn > 0) {
                shiftSwitchIn -= n
                if (shiftSwitchIn == 0) {
                    limitOn = shiftedNext
                }
            }
        }
    }

    /** The first frame of a stream (or the first after a flush): its play's offset is asked, and held. */
    private fun startSong(stage: PitchStage, serial: Int) {
        boundSerial = serial
        songBound = true
        tunerCents = song.cents()
        val factor = TuningMath.factor(tunerHz, tunerCents)
        stage.setFactor(factor)
        // The stage is empty: what comes out of it from here is this song's (after its delay of silence).
        limitOn = factor != 1f
        shiftSwitchIn = 0
        monitor?.restart()
        // The song's own measurement carries on across a seek inside it: only a new play starts a new one.
        if (songMonitor != null && songMonitor.measuring != serial) songMonitor.restart(serial)
    }

    /**
     * The next frame is the first of another play on the same stream: a gapless join. Its song's offset is asked
     * (and held); when that makes another ratio, the new song starts in the second stage, empty and already at
     * its ratio, while the stage that held the previous song plays out its last [PitchStage.latencyFrames] frames
     * on silence at the previous song's ratio ([addPreviousSongsTail]). Both delay by the same amount, so the
     * sum is the previous song to its last frame and the new one from its first, frames in still frames out.
     *
     * Retuning the one stage at the join instead bends the end of the previous song: its last tenth of a second
     * is still inside the stage and comes out at the new song's ratio (the native pitch test measures both: the
     * last 80 ms 40 cents off for songs 40 cents apart, against 0.1 with the hand-over, and a 3.6 dB dip in
     * level against 0.7).
     *
     * Songs within [JOIN_ON_ONE_STAGE_CENTS] of each other are the exception: there the one stage takes the new
     * ratio at the join. Two stages are two renderings that don't share a phase, and adding them over music
     * that runs on across the join (a live album, a mix) moves its level by 1 to 3 dB for a few hundredths of a
     * second, whatever the gap (measured on three real songs, 20 ms windows). One stage retuned by under 3 cents
     * mostly moves it less (under 0.8 dB on two of the three), and at no gap at all it is no join to the stage;
     * a bend of the last tenth of a second by under 3 cents is not heard as a change of pitch. The next song
     * still has its own ratio from its first frame.
     */
    private fun handOver(serial: Int) {
        val current = tuner ?: return
        boundSerial = serial
        val cents = song.cents()
        songMonitor?.restart(serial)
        monitor?.restart()
        val factor = TuningMath.factor(tunerHz, cents)
        val gap = kotlin.math.abs(cents - tunerCents)
        tunerCents = cents
        if (gap < JOIN_ON_ONE_STAGE_CENTS) {
            // The same ratio or nearly (an album's songs, two with no reading): the stage carries on.
            current.setFactor(factor)
            shiftComesOut(factor != 1f, inPlace = true)
            return
        }
        val next = other ?: runCatching { pitchStages.create(sampleRate, channels) }.getOrNull()
        if (next == null || next.latencyFrames != current.latencyFrames) {
            // No second stage to be had: the one there is takes the new ratio from this frame on.
            next?.release()
            other = null
            draining = 0
            current.setFactor(factor)
            shiftComesOut(factor != 1f, inPlace = true)
            return
        }
        shiftComesOut(factor != 1f, inPlace = false)
        // (A join inside the last one's 200 ms cuts that older tail short: a song that brief has no tail to speak of.)
        next.reset()
        next.setFactor(factor)
        tuner = next
        other = current
        draining = current.latencyFrames
    }

    /** Adds what the previous song's stage still holds to the first frames of [samples] (see [handOver]). */
    private fun addPreviousSongsTail(samples: FloatArray, frames: Int) {
        val previous = other ?: run { draining = 0; return }
        val n = minOf(frames, draining)
        val count = n * channels
        if (silence.size < count) silence = FloatArray(count) else silence.fill(0f, 0, count)
        previous.process(silence, n)
        for (i in 0 until count) samples[i] += silence[i]
        draining -= n
    }

    private fun loudnessTarget(ld: LoudnessState): Float =
        if (ld.enabled && ld.currentTrackGainDb != 0f) dbToLinear(ld.currentTrackGainDb) else 1f

    private fun boostTarget(ld: LoudnessState): Float = if (ld.boostDb > 0f) dbToLinear(ld.boostDb) else 1f

    companion object {
        /** How long the volume boost takes to a new value: a rise the ear can follow, also when the slider's end is tapped. */
        const val BOOST_RAMP_MS = 120

        /** How long a song that joins the last one takes to its own volume: no click, and over before the ear is in it. */
        const val JOIN_RAMP_MS = GainRamp.RAMP_MS

        fun dbToLinear(db: Float): Float = 10f.pow(db / 20f)
    }
}

/**
 * A linear gain that glides to a new target over [RAMP_MS] (or what [configure] is told) instead of
 * stepping (a step in gain is a click). Ramps per frame, so both channels of
 * a frame always get the same gain — the old stage advanced per sample, which
 * skewed the stereo image during every ramp.
 */
internal class GainRamp {
    var current = 1f
        private set
    private var target = 1f
    private var step = 0f
    private var remaining = 0
    private var sampleRate = 0
    private var rampMs = RAMP_MS

    val isActive: Boolean get() = remaining > 0 || current != 1f

    fun configure(sampleRate: Int, rampMs: Int = RAMP_MS) {
        this.sampleRate = sampleRate
        this.rampMs = rampMs
    }

    fun snapTo(value: Float) {
        target = value
        current = value
        remaining = 0
        step = 0f
    }

    /** Glides to [value] from here, over [overMs]. */
    fun setTarget(value: Float, overMs: Int = rampMs) {
        if (value == target) return
        target = value
        remaining = (sampleRate * overMs / 1000).coerceAtLeast(1)
        step = (target - current) / remaining
    }

    fun apply(samples: FloatArray, frames: Int, channels: Int) = apply(samples, 0, frames, channels)

    /** As [apply], on the [frames] frames from frame [from] on. */
    fun apply(samples: FloatArray, from: Int, frames: Int, channels: Int) {
        var i = from * channels
        if (remaining == 0) {
            val g = current
            val n = i + frames * channels
            while (i < n) { samples[i] *= g; i++ }
            return
        }
        for (f in 0 until frames) {
            val g = current
            for (c in 0 until channels) { samples[i] *= g; i++ }
            if (remaining > 0) {
                remaining--
                current = if (remaining == 0) target else current + step
            }
        }
    }

    companion object {
        const val RAMP_MS = 15
    }
}
