package com.stash.core.media.output

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioMixerAttributes
import android.media.AudioTrack
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import androidx.annotation.RequiresApi
import com.stash.core.common.onThisDevice
import com.stash.core.data.prefs.HiResOutputMode
import com.stash.core.data.prefs.HiResOutputPreference
import com.stash.core.media.equalizer.BitPerfectDac
import com.stash.core.media.equalizer.EqController
import com.stash.core.media.equalizer.EqDacGate
import com.stash.core.media.equalizer.LoudnessController
import com.stash.core.media.equalizer.LoudnessState
import com.stash.core.media.equalizer.SongVolumes
import com.stash.core.media.equalizer.dsp.DspActivation
import com.stash.core.media.equalizer.dsp.dspActivation
import com.stash.core.media.output.usb.ExclusiveDac
import com.stash.core.media.output.usb.ExclusiveMiss
import com.stash.core.media.tuning.TuningController
import com.stash.core.model.TuningMath
import dagger.hilt.android.qualifiers.ApplicationContext
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.atomic.AtomicInteger
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

/**
 * The decision for one output stream: what to write to the AudioTrack and
 * what (if anything) to ask of the USB mixer.
 *
 * [platformMixer] is the `AudioMixerAttributes` to apply (API 34+), kept as
 * `Any` so this class loads on every API level.
 */
class OutputPlan internal constructor(
    val decision: MixerDecision,
    val trackFormat: SampleFormat,
    val device: AudioDeviceInfo?,
    internal val platformMixer: Any?,
    /** Stash's own USB driver was asked for and this stream goes through Android instead, and why. */
    internal val exclusiveMiss: ExclusiveMiss? = null,
) {
    val mixerPath: MixerPath = when (decision) {
        is MixerDecision.Configure -> if (decision.bitPerfect) MixerPath.BIT_PERFECT else MixerPath.MATCHED
        is MixerDecision.Exclusive -> MixerPath.EXCLUSIVE
        is MixerDecision.Shared -> MixerPath.SHARED
    }
    val bitPerfect: Boolean get() = mixerPath == MixerPath.BIT_PERFECT

    /** Played by Stash's own USB driver: no AudioTrack, no mixer, no Android volume. */
    val exclusive: Boolean get() = mixerPath == MixerPath.EXCLUSIVE

    /**
     * Two plans with equal keys configure the hardware identically. Only what
     * the hardware does counts: every shared plan shares one key, whatever its
     * [MixerDecision.Shared.reason] (STANDARD → MATCH on the speaker changes the
     * reason, not the output, and must not rebuild the stream) and whatever its
     * track format (a shared stream opens in the source's own format and Android
     * converts it, so the planned and the live format can differ; keying on it
     * rebuilt the stream on every recheck). The reason stays on [decision] for
     * the signal path.
     */
    val key: String = when (decision) {
        is MixerDecision.Configure -> configuredKey(device?.id, decision.option, trackFormat)
        is MixerDecision.Exclusive -> "usb:${decision.dac.path}:${decision.format}"
        is MixerDecision.Shared -> "shared"
    }

    private val isRejected: Boolean get() = decision == MixerDecision.Shared(MixerDecision.Reason.REJECTED)

    /** Same plan, but the AudioTrack opens in [format] (a shared plan follows the source's own format). */
    internal fun withTrackFormat(format: SampleFormat): OutputPlan =
        OutputPlan(decision, format, device, platformMixer, exclusiveMiss)

    /** Same plan, with why it isn't Stash's own USB driver. */
    internal fun missed(miss: ExclusiveMiss?): OutputPlan =
        if (miss == exclusiveMiss) this else OutputPlan(decision, trackFormat, device, platformMixer, miss)

    /**
     * This plan's stream degraded to the shared mixer after Android or the DAC
     * refused it. [trackFormat] is what the AudioTrack is (or will be) open in.
     */
    internal fun rejected(trackFormat: SampleFormat = this.trackFormat): OutputPlan =
        OutputPlan(MixerDecision.Shared(MixerDecision.Reason.REJECTED), trackFormat, device, null, exclusiveMiss)

    /**
     * Whether a live stream built for this plan must be rebuilt to follow
     * [fresh]. A stream already degraded by a refusal that still stands is
     * left alone even when its track format differs (its AudioTrack was opened
     * for the refused mixer, and the shared mixer takes that format as well):
     * the rebuild would only cost a re-seek.
     */
    internal fun needsRebuildFor(fresh: OutputPlan): Boolean =
        key != fresh.key && !(isRejected && fresh.isRejected)

    internal companion object {
        /** The [key] of a plan that sets the mixer of the device with [deviceId] to [option], written as [trackFormat]. */
        fun configuredKey(deviceId: Int?, option: MixerOption, trackFormat: SampleFormat): String =
            "cfg:$deviceId:${option.index}:${option.sampleRate}:$trackFormat"
    }
}

/** Per-player facts the output stage needs but Media3's output config doesn't carry. */
class OutputSession(
    /**
     * This player is Stash's main playback (the service's master or its
     * crossfade spare): its streams are planned, applied to the USB mixer and
     * published as the signal path. False for any other player built on the
     * same output stage — the search preview — which keeps the EQ but plays
     * over the shared mixer and never touches the DAC, the signal path or
     * [HiResOutputController.bitPerfectEngaged].
     */
    val mainPlayback: Boolean,
    /** The clock a starting song's waits are counted on (for its tuning reading, for its rebuild); the tests hand in their own. */
    val nowMs: () -> Long = { System.nanoTime() / 1_000_000L },
) {
    /** What the player's decoder is being fed (from AnalyticsListener.onAudioInputFormatChanged). */
    @Volatile var source: SourceFormat? = null

    /** The player's current speed; bit-perfect is only possible at 1x. */
    @Volatile var speed: Float = 1f

    /**
     * Loudness gain for THIS player's current song, overriding the shared
     * LoudnessController value. During a crossfade the two players play
     * different songs; with one shared gain the incoming song faded in at the
     * outgoing song's level and then stepped (up to ~10 dB) at the swap.
     * Null until the player's first song has been looked up.
     *
     * From the song's own measurement only. It stands in for [level] while that has no answer: see [loudness].
     */
    @Volatile var trackGainDb: Float? = null

    /**
     * What this player's output stage plays by: the settings ([shared]) with the gain of its own song, the one that song
     * took at its first frame ([level]). What the service sets ([trackGainDb]) stands in while [level] has no answer:
     * the song's row is still being read, or the player can't name the song. A stream that has only its service's word
     * for how loud it is gets no gain unless the listener has streamed songs evened out
     * ([com.stash.core.media.equalizer.LoudnessState.streams]). Playback thread only.
     */
    fun loudness(shared: LoudnessState): LoudnessState {
        val own = level.gainDb(shared.streams) ?: trackGainDb
        return if (own == null || own == shared.currentTrackGainDb) shared else shared.copy(currentTrackGainDb = own)
    }

    /** Which song the frames this player writes belong to, to the frame; fed by its renderers and its sink. */
    val songs = com.stash.core.media.tuning.SongStreams()

    /** The loudness gain of THIS player's current song, fixed at its first frame and held to its last. */
    val level = com.stash.core.media.equalizer.SongLevelHold(songs)

    /**
     * How far THIS player's current song sits from the 440 grid (true tuning), fixed at the song's first frame
     * and held to its last: Tuning shifts by the chosen reference over the song's own tuning. Per player for
     * the reason [trackGainDb] is: a crossfade plays two songs at once, each at its own. Until the playback
     * service gives it somewhere to read from ([com.stash.core.media.tuning.SongShiftHold.readings]) every
     * song is a standard recording, as in the previews.
     */
    val shift = com.stash.core.media.tuning.SongShiftHold(songs, nowMs = nowMs)
}

/**
 * Owns Stash's side of Android's audio routing for hi-res output:
 *
 * - **Plans** each new output stream ([prepare]): for a USB DAC on Android 14+
 *   with Hi-Res output on, picks the USB mixer configuration that matches the
 *   song (see [MixerSelection]); otherwise the shared mixer.
 * - **Applies** the plan when that stream starts playing ([activate]) — not
 *   when it is created, because the crossfade's spare player creates its
 *   output seconds before the seam, and reopening the USB output then would
 *   resample the end of the song still playing.
 * - **Re-plans** live streams when the route or the mode changes (a DAC is
 *   plugged in mid-song, the user flips the setting), by asking the stream to
 *   be rebuilt ([StashAudioOutput.requestReplan]).
 * - **Publishes** what is actually happening for the signal-path UI.
 *
 * Only the main playback's streams do any of this ([OutputSession.mainPlayback]);
 * the search preview's are ignored, so a preview can neither retune the DAC
 * under the paused song nor leave its own path (and a bit-perfect crossfade
 * hold) published after it ends.
 *
 * With Stash's own USB driver chosen ([HiResOutputMode.EXCLUSIVE]) none of Android's mixers is asked: the stream goes to
 * [exclusiveDac], which takes the DAC over while it plays. Whatever the driver can't play (another speed than 1x, a Listen
 * Together session, a DAC it may not use yet) is planned as rate matching, and the signal path says why. While Android asks
 * the listener whether Stash may use the DAC, the music waits for the answer ([mustWait]).
 *
 * Mixer preferences are tied to Stash's uid by Android, so they only ever
 * affect Stash's own playback; they are cleared when the mode goes back to
 * Standard and dropped by Android when the DAC is unplugged.
 */
@Singleton
class HiResOutputController @Inject constructor(
    @ApplicationContext context: Context,
    preference: HiResOutputPreference,
    private val eqController: EqController,
    loudnessController: LoudnessController,
    private val tuning: TuningController,
    private val eqDacGate: EqDacGate,
    /** Stash's own USB driver, for [HiResOutputMode.EXCLUSIVE]. */
    val exclusiveDac: ExclusiveDac,
    songVolumes: SongVolumes,
) {
    private val audioManager: AudioManager = context.getSystemService(AudioManager::class.java)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    @Volatile var mode: HiResOutputMode = HiResOutputMode.STANDARD
        private set

    /** Asking Android for the DAC's rate (rate matching, bit-perfect) needs Android 14's preferred mixer attributes. */
    val isSupported: Boolean get() = Build.VERSION.SDK_INT >= 34

    private val _output = MutableStateFlow<OutputPathState?>(null)

    /** The audible output's path, or null before anything has played. */
    val output: StateFlow<OutputPathState?> = _output.asStateFlow()

    private val _dacRates = MutableStateFlow<DacRates?>(null)

    /** The USB DAC that is plugged in and what it takes, or null: for matching downloads to it in Settings. */
    val dacRates: StateFlow<DacRates?> = _dacRates.asStateFlow()

    private val _source = MutableStateFlow<SourceFormat?>(null)
    val source: StateFlow<SourceFormat?> = _source.asStateFlow()

    /** What is shaping the sound, as the output hears it: the equalizer, normalization, the volume boost, the song's own volume. */
    private val dsp: StateFlow<DspActivation> =
        combine(eqController.heard, loudnessController.state, eqController.keepsBitPerfect, songVolumes.playing) { e, l, kept, song ->
            dspActivation(e, l.heard(kept), songDb = if (kept) 0f else song)
        }.stateIn(scope, SharingStarted.Eagerly, DspActivation(eq = false, tone = false, loudness = false))

    /** True while the audible output is bit-perfect: EQ, normalization and crossfade are bypassed. */
    val bitPerfectEngaged: StateFlow<Boolean> =
        output.map { it?.mixer == MixerPath.BIT_PERFECT }
            .stateIn(scope, SharingStarted.Eagerly, false)

    /** True while the audible output takes one stream only, so that two songs can't fade into each other. */
    val crossfadeHeld: StateFlow<Boolean> =
        output.map { it?.mixer == MixerPath.BIT_PERFECT || it?.mixer == MixerPath.EXCLUSIVE }
            .stateIn(scope, SharingStarted.Eagerly, false)

    /**
     * The listener-facing explanation of [output], ready for the signal-path sheet. Tuning as the
     * stream really does it ([OutputPathState.tuningHz]), not as chosen: a stream whose stage
     * couldn't be built, or a paused one still waiting for its rebuild, isn't called retuned.
     */
    val signalPath: StateFlow<SignalVerdict?> =
        combine(source, output, dsp, exclusiveDac.untouched) { s, o, d, untouched ->
            SignalPathExplainer.explain(
                s, o, dspActive = d.eq || d.tone || d.loudness, tuningHz = o?.tuningHz, untouched = untouched, boosted = d.boost,
                songVolume = d.songVolume,
            )
        }.stateIn(scope, SharingStarted.Eagerly, null)

    /** Listen Together holds bit-perfect off for its session; see [setBitPerfectHeld]. */
    @Volatile private var bitPerfectHeld = false

    private val live = CopyOnWriteArraySet<StashAudioOutput>()
    @Volatile private var active: StashAudioOutput? = null

    /**
     * Guards [active] together with [_output]: the two players' playback
     * threads and main all publish, and a delayed clear ([unregister]) must
     * never wipe a stream that started after it was scheduled.
     */
    private val publishLock = Any()

    /** How many times the audible stream was released; a pending clear acts only for the latest. Under [publishLock]. */
    private var activeReleases = 0L

    /** USB devices Stash has set a mixer preference on: id → what was applied. */
    private val applied = ConcurrentHashMap<Int, Applied>()

    private class Applied(
        val device: AudioDeviceInfo,
        val attributes: AudioAttributes,
        val mixer: Any,
        /** When it was set ([SystemClock.elapsedRealtime]). */
        val at: Long = SystemClock.elapsedRealtime(),
    )

    /**
     * Held while a mixer preference is set, cleared or compared with what Android holds: a change
     * Android reports ([onPreferenceChanged], on main) is judged against [applied] as it stands after
     * a set under way on the playback thread, never in the middle of it.
     */
    private val mixerLock = Any()

    /** Device id → how many times in a row Android dropped a preference right after Stash set it there. */
    private val preferencesLost = ConcurrentHashMap<Int, Int>()

    /** Every preference Android changed under Stash this app run, for the diagnostics bundle. */
    private val preferencesLostInAll = AtomicInteger()

    /** Configurations Android or the DAC refused; [prepare] plans the next one, or the shared fallback. */
    private val refusals = RefusedConfigurations()

    /** What Android last said it offers for the USB output, and what was last planned: for the log and the diagnostics bundle. */
    @Volatile private var lastQuery: MixerQuery? = null
    @Volatile private var lastPlanLine: String? = null

    init {
        scope.launch { preference.mode.collect(::onModeChanged) }
        // Tuning on or off changes what a bit-perfect request can get. (The streams themselves
        // notice the change on their next write and rebuild; see StashAudioOutput.)
        scope.launch {
            tuning.effectiveHz.map { TuningMath.isRetuned(it) }.distinctUntilChanged().drop(1)
                .collect { onTuningChanged() }
        }
        // A stream whose pitch stage couldn't be built plays untuned: plan again without tuning
        // (back to bit-perfect where that was given up for it).
        // The equalizer came to play on a bit-perfect DAC (its answer "Use equalizer"), or stopped: bit-perfect steps
        // aside for it, or comes back, as for Tuning. Its settings only: a held compare or a dragged band never moves it.
        scope.launch {
            eqController.plan.map { it.shapes }.distinctUntilChanged().drop(1).collect {
                Log.i(TAG, if (it) "equalizer on: bit-perfect steps aside" else "equalizer off")
                recheckLiveOutputs()
            }
        }
        scope.launch {
            tuning.stageFailures.drop(1).collect {
                Log.w(TAG, "tuning stage unavailable for a stream: replanning without it")
                recheckLiveOutputs()
            }
        }
        audioManager.registerAudioDeviceCallback(
            object : AudioDeviceCallback() {
                override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>) {
                    // A re-attached DAC gets another try at what it refused.
                    addedDevices.forEach {
                        refusals.forgetDevice(it.id)
                        preferencesLost.remove(it.id)
                    }
                    settleDac()
                    publishDac()
                    publishDacRates()
                    recheckLiveOutputs()
                }
                override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) {
                    // Android drops the preference itself when the device goes away.
                    removedDevices.forEach {
                        applied.remove(it.id)
                        refusals.forgetDevice(it.id)
                        preferencesLost.remove(it.id)
                    }
                    settleDac()
                    publishDac()
                    publishDacRates()
                    recheckLiveOutputs()
                }
            },
            Handler(Looper.getMainLooper()),
        )
        if (Build.VERSION.SDK_INT >= 34) {
            val main = Handler(Looper.getMainLooper())
            MixerApi34.onPreferenceChanged(audioManager, { main.post(it) }) { device -> onPreferenceChanged(device) }
        }
    }

    /**
     * Plans a new output stream for [session]'s player, at its current speed.
     * Side-effect free; called on the playback thread.
     */
    fun prepare(sampleRate: Int, channelCount: Int, session: OutputSession, attributes: AudioAttributes): OutputPlan {
        // A preview plays over the shared mixer whatever the mode: it must never retune the DAC.
        if (!session.mainPlayback) {
            return OutputPlan(MixerDecision.Shared(MixerDecision.Reason.NOT_MAIN_PLAYBACK), SampleFormat.FLOAT, null, null)
        }
        val m = mode
        val device = routedDevice(attributes)
        fun shared(reason: MixerDecision.Reason) =
            OutputPlan(MixerDecision.Shared(reason), SampleFormat.FLOAT, device, null)
        if (m == HiResOutputMode.STANDARD) return shared(MixerDecision.Reason.MODE_STANDARD)
        if (m == HiResOutputMode.EXCLUSIVE && attributes.usage == AudioAttributes.USAGE_MEDIA) {
            val (exclusive, miss) = planExclusive(device, sampleRate, channelCount, session.speed)
            if (exclusive != null) {
                notePlan(exclusive, sampleRate, channelCount, session.speed)
                return OutputPlan(exclusive, exclusive.format.sample, null, null)
            }
            return planMixer(device, m, sampleRate, channelCount, session, attributes, ::shared).missed(miss)
        }
        return planMixer(device, m, sampleRate, channelCount, session, attributes, ::shared)
    }

    /**
     * Stash's own USB driver for this stream, or why not (nothing at all where the music doesn't go to a DAC). While Stash
     * has the DAC, or it is on its way back, Android lists no USB output: then Stash's own word counts.
     */
    private fun planExclusive(
        device: AudioDeviceInfo?, sampleRate: Int, channelCount: Int, speed: Float,
    ): Pair<MixerDecision.Exclusive?, ExclusiveMiss?> {
        val toDac = exclusiveDac.holds || exclusiveDac.returning() ||
            (if (Build.VERSION.SDK_INT >= 33) device?.isUsb() == true else exclusiveDac.androidPlaysToDac) ||
            exclusiveDac.stranded()
        if (!toDac) return null to null
        val notNow = when {
            bitPerfectHeld -> ExclusiveMiss.LISTEN_TOGETHER
            speed != 1f -> ExclusiveMiss.SPEED
            else -> null
        }
        return when (val answer = exclusiveDac.answer(sampleRate, channelCount)) {
            null -> null to null
            // Before the permission: nobody is asked for a DAC that isn't going to be used.
            is ExclusiveDac.Answer.No -> null to if (answer.miss == ExclusiveMiss.NOT_ALLOWED) notNow ?: answer.miss else answer.miss
            is ExclusiveDac.Answer.Yes -> if (notNow != null) null to notNow else MixerDecision.Exclusive(answer.dac, answer.format) to null
        }
    }

    /** A plan among the mixer configurations Android offers for the USB output. */
    private fun planMixer(
        device: AudioDeviceInfo?, m: HiResOutputMode, sampleRate: Int, channelCount: Int, session: OutputSession,
        attributes: AudioAttributes, shared: (MixerDecision.Reason) -> OutputPlan,
    ): OutputPlan {
        if (Build.VERSION.SDK_INT < 34) return shared(MixerDecision.Reason.UNSUPPORTED_ANDROID)
        if (attributes.usage != AudioAttributes.USAGE_MEDIA) return shared(MixerDecision.Reason.NOT_MEDIA_USAGE)
        if (device == null || !device.isUsb()) return shared(MixerDecision.Reason.NOT_USB)
        val (plan, query) = MixerApi34.plan(
            audioManager, device, m, sampleRate, channelCount, session.speed, bitPerfectHeld,
            tuning.isRetunedFor(sampleRate, channelCount),
            equalizer = eqController.plan.value.shapes,
            refused = { option, format -> refusals.isRefused(device.id, option, format) },
        )
        note(query, plan, sampleRate, channelCount, session.speed)
        return refusals.screen(plan)
    }

    /**
     * Writes to the log what Android offers for the USB output and what was planned from it, each
     * once per change: a report of "resampled" could not be told apart from the log before (an empty
     * list, a failed question and a missing rate all read the same, and none was written down).
     */
    private fun note(query: MixerQuery, plan: OutputPlan, sampleRate: Int, channelCount: Int, speed: Float) {
        if (query != lastQuery) {
            lastQuery = query
            Log.i(TAG, "Android offers for the USB output: ${query.summary()}")
            query.entries.forEach { Log.i(TAG, "  $it") }
        }
        notePlan(plan.decision, sampleRate, channelCount, speed)
    }

    private fun notePlan(decision: MixerDecision, sampleRate: Int, channelCount: Int, speed: Float) {
        val line = "$sampleRate Hz × $channelCount ch at ${speed}x → ${describe(decision)}"
        if (line != lastPlanLine) {
            lastPlanLine = line
            Log.i(TAG, "plan: $line")
        }
    }

    /**
     * Applies [output]'s plan to the USB mixer and makes it the published,
     * audible output. Called from [StashAudioOutput.play] just before the
     * AudioTrack starts. A rejected preference degrades the stream to the
     * shared mixer rather than failing playback. A preview's stream is ignored.
     *
     * False: the stream has to wait ([mustWait]), and this is to be called
     * again before it starts. While Android's question about the DAC is open
     * nothing is asked of the mixer: with a "yes" that would be for nothing,
     * and in Android 14 and the first 15 a preference that was used can bring
     * the audio service down when the DAC is unplugged later.
     */
    fun activate(output: StashAudioOutput): Boolean {
        val plan = output.plan
        // Any stream of Stash's that Android plays, a preview too, needs the DAC back with Android.
        if (!plan.exclusive) {
            exclusiveDac.handBack(rescue = mode == HiResOutputMode.EXCLUSIVE && output.session.mainPlayback)
            exclusiveDac.settle()
        }
        if (!output.session.mainPlayback) return !mustWait(output)
        if (plan.exclusiveMiss == ExclusiveMiss.NOT_ALLOWED) askForDac()
        val device = plan.device
        if (Build.VERSION.SDK_INT >= 34 && device != null && !awaitsAnswer(output)) {
            val attributes = output.platformAttributes
            val ok = when (plan.decision) {
                is MixerDecision.Configure -> applyMixer(device, attributes, plan.platformMixer!!)
                is MixerDecision.Shared -> { clearMixer(device, attributes); true }
                is MixerDecision.Exclusive -> true // no mixer: never here, its plan names no Android device
            }
            if (!ok) {
                refusals.remember(plan)
                output.onMixerRejected()
                // Another format of the same rate may be taken where this one was not: plan again
                // (on main, as every recheck). With none left this is the shared mixer, and nothing moves.
                scope.launch { recheck(output) }
            }
        }
        synchronized(publishLock) {
            active = output
            _output.value = output.pathState()
        }
        output.session.source?.let { _source.value = it }
        return !mustWait(output)
    }

    /**
     * [output] goes through Android and can't play there yet: Android has no way to the DAC before it has it back, and the
     * song would come out of the phone's speaker; or the listener is being asked whether Stash may use the DAC.
     */
    internal fun mustWait(output: StashAudioOutput): Boolean =
        !output.plan.exclusive && (awaitsAnswer(output) || exclusiveDac.returning())

    /** The answer to Android's question about the DAC decides where [output] plays ([ExclusiveDac.asking]). */
    internal fun awaitsAnswer(output: StashAudioOutput): Boolean =
        mode == HiResOutputMode.EXCLUSIVE && output.session.mainPlayback && !output.plan.exclusive && exclusiveDac.asking()

    /** A new stream exists; only the main playback's are rechecked on route and mode changes. */
    fun register(output: StashAudioOutput) {
        if (output.session.mainPlayback) live += output
    }

    /**
     * [output] was released. If it was the audible stream, another of the
     * main playback's streams that is still playing takes over at once (the
     * outgoing song, when a crossfade is handed back and the incoming one is
     * stopped). Otherwise its path is cleared, unless a stream starts within
     * [RELEASE_GRACE_MS]: a seek, a rebuild (a route, mode or speed change) or
     * the next song at another rate releases one stream just before the next
     * starts, and clearing in between would blink the signal path and flick
     * crossfade's bit-perfect hold off and on. Before, a stopped player's path
     * stayed published for good: the Equalizer screen kept saying "bypassed
     * for bit-perfect" and crossfade stayed held off with nothing playing.
     */
    fun unregister(output: StashAudioOutput) {
        live -= output
        val release = synchronized(publishLock) {
            if (active !== output) return
            val stillPlaying = live.firstOrNull { it.playing }
            if (stillPlaying != null) {
                active = stillPlaying
                _output.value = stillPlaying.pathState()
                stillPlaying.session.source?.let { _source.value = it }
                return
            }
            active = null
            ++activeReleases
        }
        scope.launch {
            delay(RELEASE_GRACE_MS)
            synchronized(publishLock) {
                if (active == null && activeReleases == release) _output.value = null
            }
        }
    }

    /**
     * Holds bit-perfect off while a Listen Together session runs: the service
     * sets it on entering the session and clears it on leaving.
     *
     * Bit-perfect only holds at exactly 1x, and drift correction nudges the
     * speed between 0.97x and 1.03x every few seconds. Each nudge flipped the
     * plan between bit-perfect and matched, and each flip rebuilt the stream
     * (a re-seek), which made more drift and more nudges. Held, Bit-perfect
     * mode plans rate matching at every speed: the DAC still runs at the
     * song's rate, and a nudge no longer changes the plan.
     */
    fun setBitPerfectHeld(held: Boolean) {
        if (held == bitPerfectHeld) return
        bitPerfectHeld = held
        // Logged at the wiring site: unit tests prove the planning, not that the service calls this.
        Log.i(TAG, if (held) "bit-perfect held off for Listen Together" else "bit-perfect hold released")
        recheckLiveOutputs()
    }

    /** Tuning came on or went off: a bit-perfect stream must step down to matched, or back up. */
    fun onTuningChanged() {
        Log.i(TAG, if (tuning.isRetuned()) "tuning on: bit-perfect steps aside" else "tuning off")
        recheckLiveOutputs()
    }

    /** The player behind [session] started decoding a new source. */
    fun onSourceFormat(session: OutputSession, source: SourceFormat) {
        session.source = source
        if (active?.session === session) _source.value = source
    }

    /** [output]'s AudioTrack moved to another device (playback thread). */
    fun onRouted(output: StashAudioOutput) {
        if (!output.session.mainPlayback) return
        publishDac()
        publishIfActive(output)
        recheck(output)
    }

    /** [output]'s speed changed; bit-perfect can only hold at 1x. */
    fun onSpeedChanged(output: StashAudioOutput) {
        recheck(output)
    }

    /** An AudioTrack wouldn't open in [plan]'s format (playback thread); see [StashAudioOutputProvider]. */
    internal fun onTrackRefused(plan: OutputPlan) = refusals.remember(plan)

    /** Clears every mixer preference Stash set and gives the DAC back (service shutdown). */
    fun releaseAll() {
        exclusiveDac.handBack()
        clearMixers()
    }

    private fun clearMixers() {
        if (Build.VERSION.SDK_INT < 34) return
        applied.keys.toList().forEach { id -> applied[id]?.let { clearMixer(it.device) } }
    }

    private fun onModeChanged(newMode: HiResOutputMode) {
        if (newMode == mode) return
        mode = newMode
        if (newMode != HiResOutputMode.EXCLUSIVE) exclusiveDac.handBack() else exclusiveDac.forgetRefusals()
        if (newMode == HiResOutputMode.STANDARD) clearMixers()
        publishDac()
        // A new mode asks for different things: let refused configurations be tried again.
        refusals.clear()
        preferencesLost.clear()
        recheckLiveOutputs()
        // The driver goes past Android's mixer: nothing may stay set there for it, but for what plays on as it is.
        if (newMode == HiResOutputMode.EXCLUSIVE && live.none { it.playsOnMatched }) clearMixers()
    }

    /**
     * Outputs came or went: Android's volume for the DAC may be louder than the DAC was heard last ([ExclusiveDac.settle]).
     * Android may list an output a moment before it sends the music there.
     */
    private fun settleDac() {
        exclusiveDac.settle()
        scope.launch {
            repeat(3) {
                delay(ExclusiveDac.ROUTE_MS / 3)
                exclusiveDac.settle()
            }
        }
    }

    /** Android asks the listener whether Stash may use the DAC, once per plug-in; "yes" moves the song over. */
    private fun askForDac() = exclusiveDac.askOnce(answered = ::recheckLiveOutputs)

    private fun recheckLiveOutputs() = live.forEach(::recheck)

    private fun recheck(output: StashAudioOutput) {
        if (!output.session.mainPlayback) return
        val fresh = runCatching {
            prepare(output.streamSampleRate, output.channelCount, output.session, output.platformAttributes)
        }.getOrNull() ?: return
        val current = output.plan
        when {
            // Same hardware set-up: keep the stream, but take the fresh plan's
            // reason and device so the signal path tells today's story.
            fresh.key == current.key -> {
                output.adopt(fresh)
                publishIfActive(output)
                // Chosen, or the DAC plugged in, under a playing song.
                if (fresh.exclusiveMiss == ExclusiveMiss.NOT_ALLOWED && output.playing) askForDac()
            }
            current.needsRebuildFor(fresh) -> output.requestReplan()
        }
    }

    /** [output] started or stopped being retuned, or moved to another reference (playback thread). */
    internal fun onTuningApplied(output: StashAudioOutput) = publishIfActive(output)

    /** Republishes [output]'s path when it is the audible stream. */
    private fun publishIfActive(output: StashAudioOutput) {
        synchronized(publishLock) {
            if (active === output) _output.value = output.pathState()
        }
    }

    @RequiresApi(34)
    private fun applyMixer(device: AudioDeviceInfo, attributes: AudioAttributes, mixer: Any): Boolean {
        synchronized(mixerLock) {
            return applyMixerLocked(device, attributes, mixer)
        }
    }

    @RequiresApi(34)
    private fun applyMixerLocked(device: AudioDeviceInfo, attributes: AudioAttributes, mixer: Any): Boolean {
        val current = applied[device.id]
        if (current != null && current.mixer == mixer) return true
        var ok = try {
            audioManager.setPreferredMixerAttributes(attributes, device, mixer as AudioMixerAttributes)
        } catch (e: RuntimeException) {
            Log.w(TAG, "setPreferredMixerAttributes failed", e)
            false
        }
        // "Set" is believed only when Android holds it: a preference that reads back as another one
        // (or none) is not what the signal path would go on to call matched or bit-perfect. A read
        // that fails says nothing either way, and the "set" stands (phones where it works today
        // must not lose it to a question Android would not answer).
        if (ok && MixerApi34.holds(audioManager, attributes, device, mixer) == false) {
            Log.w(TAG, "mixer preference set, but Android holds ${MixerApi34.held(audioManager, attributes, device)}: taking it back")
            runCatching { audioManager.clearPreferredMixerAttributes(attributes, device) }
            ok = false
        }
        if (ok) applied[device.id] = Applied(device, attributes, mixer)
        else applied.remove(device.id)
        Log.i(TAG, "mixer preference ${if (ok) "set" else "REJECTED"}: $mixer on ${device.productName}")
        return ok
    }

    @RequiresApi(34)
    private fun clearMixer(device: AudioDeviceInfo, attributes: AudioAttributes? = null) {
        synchronized(mixerLock) { clearMixerLocked(device, attributes) }
    }

    @RequiresApi(34)
    private fun clearMixerLocked(device: AudioDeviceInfo, attributes: AudioAttributes?) {
        val current = applied.remove(device.id)
        // Not tracked (the app restarted since it was set): still clear whatever Android holds.
        val attrs = current?.attributes ?: attributes ?: return
        try {
            if (audioManager.getPreferredMixerAttributes(attrs, device) != null) {
                audioManager.clearPreferredMixerAttributes(attrs, device)
                Log.i(TAG, "cleared a leftover mixer preference on ${device.productName}")
            }
        } catch (e: RuntimeException) {
            Log.w(TAG, "clearPreferredMixerAttributes failed", e)
        }
    }

    /**
     * Android says the mixer preference for [device] changed (main thread). Stash's own sets and
     * clears are reported here too, so the report is only a prompt to look: what Android holds now
     * is read and compared with what Stash set. When they differ, Android (or the DAC going through
     * a reset, or another player taking the DAC) changed it under a stream that is still published
     * as matched or bit-perfect. The stream is rebuilt, which sets the preference again. Only a
     * preference dropped within [QUICK_LOSS_MS] of being set, twice in a row, is taken as a refusal:
     * that is Android not keeping it, and it would otherwise cost a re-seek for every drop. One lost
     * later is someone else's change (another player used the DAC in between) and is never held
     * against the configuration.
     */
    @RequiresApi(34)
    private fun onPreferenceChanged(device: AudioDeviceInfo) {
        val lost = synchronized(mixerLock) {
            val mine = applied[device.id] ?: return
            // Only a clear "no" counts: a read that fails leaves things as they are.
            if (MixerApi34.holds(audioManager, mine.attributes, device, mine.mixer) != false) return
            applied.remove(device.id)
            Log.w(
                TAG,
                "Android changed the mixer preference under Stash: holds " +
                    "${MixerApi34.held(audioManager, mine.attributes, device)}, Stash set ${mine.mixer}",
            )
            val quick = SystemClock.elapsedRealtime() - mine.at < QUICK_LOSS_MS
            if (quick) (preferencesLost[device.id] ?: 0) + 1 else 0
        }
        preferencesLost[device.id] = lost
        preferencesLostInAll.incrementAndGet()
        live.filter { it.plan.device?.id == device.id && it.plan.decision is MixerDecision.Configure }.forEach { output ->
            if (lost > 1) {
                refusals.remember(output.plan)
                output.onMixerRejected()
                publishIfActive(output)
            } else {
                output.requestReplan()
            }
        }
        if (lost > 1) recheckLiveOutputs()
    }

    /**
     * The "Hi-Res output" lines of the diagnostics bundle: the mode, the USB output as Android
     * describes it, the mixer configurations Android offers for it (asked now, not remembered), what
     * Android holds as Stash's preference, the last plan and the shared mixer's rate. A USB device's
     * product name is its maker's ("JadeAudio JA11"), read from the device itself, never a name the
     * listener gave it; no address or serial number is written.
     */
    fun diagnostics(): String = buildString {
        appendLine("Hi-Res output:          " + when (mode) {
            HiResOutputMode.STANDARD -> "Standard"
            HiResOutputMode.MATCH_RATE -> "Match USB DAC to each song"
            HiResOutputMode.BIT_PERFECT -> "Bit-perfect USB"
            HiResOutputMode.EXCLUSIVE -> "Stash USB driver"
        })
        if (mode == HiResOutputMode.EXCLUSIVE) appendLine(exclusiveDac.diagnostics())
        val music = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
            .build()
        val device = routedDevice(music)?.takeIf { it.isUsb() }
        if (device == null) {
            appendLine("USB output:             none (media is not going to a USB device)")
        } else {
            appendLine("USB output:             " + HiResDiagnostics.device(device))
            if (Build.VERSION.SDK_INT >= 34) {
                val query = MixerApi34.query(audioManager, device)
                appendLine("Android offers for it:  " + query.summary())
                query.entries.forEach { appendLine("  $it") }
                appendLine("Preference Android holds: " + MixerApi34.held(audioManager, music, device))
            } else {
                appendLine("Android offers for it:  not asked (needs Android 14)")
            }
        }
        appendLine("Last plan:              " + (lastPlanLine ?: "none this app run"))
        appendLine("Shared mixer rate:      " + (sharedMixerSampleRate()?.let { "$it Hz" } ?: "unknown"))
        append("Refused this app run:   ${refusals.size} configuration(s), ${preferencesLostInAll.get()} preference(s) lost")
    }

    private fun describe(decision: MixerDecision): String = when (decision) {
        is MixerDecision.Configure ->
            (if (decision.bitPerfect) "bit-perfect" else "matched") +
                " at ${decision.option.sampleRate} Hz, mixer ${decision.option.format?.label}, track ${decision.trackFormat.label}" +
                (decision.bitPerfectMiss?.let { " (bit-perfect missed: $it)" } ?: "")
        is MixerDecision.Exclusive -> "Stash's USB driver, ${decision.format.sample.label}"
        is MixerDecision.Shared ->
            "shared mixer (${decision.reason}" +
                (if (decision.offeredRates.isEmpty()) "" else "; offered ${decision.offeredRates.joinToString(", ")}") + ")"
    }

    /**
     * Tells the equalizer which DAC the music goes to when it could play bit-perfect there ([EqDacGate]: it asks the
     * DAC once whether the equalizer may take bit-perfect from it): Bit-perfect mode, Android 14, the media route a
     * USB device that offers a bit-perfect mixer. Null anywhere else.
     */
    private fun publishDac() {
        eqDacGate.setDac(runCatching { bitPerfectDac() }.getOrNull())
    }

    /** Looks at the USB outputs anew. While Stash's own driver has the DAC Android lists none: what it said before stays. */
    private fun publishDacRates() {
        val listed = runCatching {
            audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS).filter { it.isUsb() }
                .mapNotNull { DacRates.of(it.productName, it.sampleRates) }
                .maxByOrNull { it.maxRateHz }
        }.getOrNull()
        if (listed != null || !exclusiveDac.holds) _dacRates.value = listed
    }

    private fun bitPerfectDac(): BitPerfectDac? {
        if (mode != HiResOutputMode.BIT_PERFECT || Build.VERSION.SDK_INT < 34) return null
        val music = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
            .build()
        val device = routedDevice(music) ?: return null
        if (!device.isUsb() || !MixerApi34.offersBitPerfect(audioManager, device)) return null
        val name = device.productName?.toString()?.trim()?.takeIf { it.isNotEmpty() } ?: "USB DAC"
        return BitPerfectDac(key = "usb:$name", name = name)
    }

    private fun routedDevice(attributes: AudioAttributes): AudioDeviceInfo? =
        if (Build.VERSION.SDK_INT >= 33) {
            runCatching { audioManager.getAudioDevicesForAttributes(attributes).firstOrNull() }.getOrNull()
        } else {
            null
        }

    /** The shared mixer's rate for music right now (what Android resamples to). */
    internal fun sharedMixerSampleRate(): Int? =
        runCatching { AudioTrack.getNativeOutputSampleRate(AudioManager.STREAM_MUSIC) }
            .getOrNull()?.takeIf { it > 0 }

    companion object {
        private const val TAG = "HiResOutput"

        /** A preference Android drops this soon after Stash set it was not kept, rather than changed by someone else. */
        private const val QUICK_LOSS_MS = 5_000L

        /** How long a released stream's path stays published waiting for its successor (see [unregister]). */
        internal const val RELEASE_GRACE_MS = 1_000L

        fun AudioDeviceInfo.isUsb(): Boolean = type == AudioDeviceInfo.TYPE_USB_DEVICE ||
            type == AudioDeviceInfo.TYPE_USB_HEADSET ||
            type == AudioDeviceInfo.TYPE_USB_ACCESSORY

        fun AudioDeviceInfo.toOutputDevice(): OutputDevice {
            val kind = when (type) {
                AudioDeviceInfo.TYPE_USB_DEVICE, AudioDeviceInfo.TYPE_USB_HEADSET,
                AudioDeviceInfo.TYPE_USB_ACCESSORY -> OutputDeviceKind.USB
                AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, AudioDeviceInfo.TYPE_BLE_HEADSET,
                AudioDeviceInfo.TYPE_BLE_SPEAKER, AudioDeviceInfo.TYPE_BLE_BROADCAST,
                AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> OutputDeviceKind.BLUETOOTH
                AudioDeviceInfo.TYPE_WIRED_HEADPHONES, AudioDeviceInfo.TYPE_WIRED_HEADSET,
                AudioDeviceInfo.TYPE_LINE_ANALOG, AudioDeviceInfo.TYPE_AUX_LINE -> OutputDeviceKind.WIRED
                AudioDeviceInfo.TYPE_BUILTIN_SPEAKER, AudioDeviceInfo.TYPE_BUILTIN_EARPIECE,
                AudioDeviceInfo.TYPE_BUILTIN_SPEAKER_SAFE -> OutputDeviceKind.SPEAKER
                else -> OutputDeviceKind.OTHER
            }
            val name = when (kind) {
                OutputDeviceKind.SPEAKER -> "Phone speaker".onThisDevice()
                OutputDeviceKind.WIRED -> "Wired headphones"
                else -> productName?.toString()?.takeIf { it.isNotBlank() } ?: "Audio device"
            }
            return OutputDevice(kind, name)
        }

        internal fun platformEncodingOf(format: SampleFormat): Int = when (format) {
            SampleFormat.INT16 -> AudioFormat.ENCODING_PCM_16BIT
            SampleFormat.INT24 -> AudioFormat.ENCODING_PCM_24BIT_PACKED
            SampleFormat.INT32 -> AudioFormat.ENCODING_PCM_32BIT
            SampleFormat.FLOAT -> AudioFormat.ENCODING_PCM_FLOAT
        }
    }
}

/** Everything that touches API 34 classes, isolated so older devices never load it. */
@RequiresApi(34)
private object MixerApi34 {
    fun plan(
        audioManager: AudioManager,
        device: AudioDeviceInfo,
        mode: HiResOutputMode,
        sampleRate: Int,
        channelCount: Int,
        speed: Float,
        bitPerfectHeld: Boolean,
        tuned: Boolean,
        equalizer: Boolean,
        refused: (MixerOption, SampleFormat) -> Boolean,
    ): Pair<OutputPlan, MixerQuery> {
        val (platform, query) = ask(audioManager, device)
        val options = platform.mapIndexed { i, a ->
            val f = a.format
            MixerOption(
                format = when (f.encoding) {
                    AudioFormat.ENCODING_PCM_16BIT -> SampleFormat.INT16
                    AudioFormat.ENCODING_PCM_24BIT_PACKED -> SampleFormat.INT24
                    AudioFormat.ENCODING_PCM_32BIT -> SampleFormat.INT32
                    // What Android reports as float here can be 8.24 fixed point underneath (the two share
                    // one public encoding): bit-perfect ranks it after the integer formats for that reason.
                    AudioFormat.ENCODING_PCM_FLOAT -> SampleFormat.FLOAT
                    else -> null
                },
                sampleRate = f.sampleRate,
                channelCount = f.channelCount,
                bitPerfect = a.mixerBehavior == AudioMixerAttributes.MIXER_BEHAVIOR_BIT_PERFECT,
                index = i,
                layoutMatches = f.channelMask == HiResDiagnostics.trackChannelMask(f.channelCount),
            )
        }
        val plan = when (
            val d = MixerSelection.choose(options, mode, sampleRate, channelCount, speed, bitPerfectHeld, tuned, equalizer, refused)
        ) {
            is MixerDecision.Configure -> OutputPlan(d, d.trackFormat, device, platform[d.option.index])
            is MixerDecision.Shared, is MixerDecision.Exclusive -> OutputPlan(d, SampleFormat.FLOAT, device, null)
        }
        return plan to query
    }

    /** What Android offers for [device], and the same as lines for the log; a failed question is kept as such, not as an empty list. */
    private fun ask(audioManager: AudioManager, device: AudioDeviceInfo): Pair<List<AudioMixerAttributes>, MixerQuery> =
        try {
            val list = audioManager.getSupportedMixerAttributes(device)
            list to MixerQuery(
                deviceId = device.id,
                entries = list.map {
                    val f = it.format
                    HiResDiagnostics.entry(
                        f.sampleRate, f.encoding, f.channelCount, f.channelMask, f.channelIndexMask,
                        it.mixerBehavior == AudioMixerAttributes.MIXER_BEHAVIOR_BIT_PERFECT,
                    )
                },
                error = null,
            )
        } catch (e: RuntimeException) {
            Log.w("HiResOutput", "getSupportedMixerAttributes failed", e)
            emptyList<AudioMixerAttributes>() to
                MixerQuery(device.id, emptyList(), "${e.javaClass.simpleName}: ${e.message}")
        }

    fun query(audioManager: AudioManager, device: AudioDeviceInfo): MixerQuery = ask(audioManager, device).second

    /**
     * Whether the preference Android holds for [device] is [mixer]: the same rate, encoding, channels
     * and behaviour (compared field by field, since two descriptions of one configuration need not be
     * `equals`). Null when Android would not say.
     */
    fun holds(audioManager: AudioManager, attributes: AudioAttributes, device: AudioDeviceInfo, mixer: Any): Boolean? =
        try {
            val want = mixer as AudioMixerAttributes
            val held = audioManager.getPreferredMixerAttributes(attributes, device)
            held != null &&
                held.mixerBehavior == want.mixerBehavior &&
                held.format.sampleRate == want.format.sampleRate &&
                held.format.encoding == want.format.encoding &&
                held.format.channelCount == want.format.channelCount
        } catch (e: RuntimeException) {
            Log.w("HiResOutput", "getPreferredMixerAttributes failed", e)
            null
        }

    /** The preference Android holds for Stash on [device], as a line. */
    fun held(audioManager: AudioManager, attributes: AudioAttributes, device: AudioDeviceInfo): String =
        try {
            val held = audioManager.getPreferredMixerAttributes(attributes, device)
            if (held == null) {
                "none"
            } else {
                val f = held.format
                HiResDiagnostics.entry(
                    f.sampleRate, f.encoding, f.channelCount, f.channelMask, f.channelIndexMask,
                    held.mixerBehavior == AudioMixerAttributes.MIXER_BEHAVIOR_BIT_PERFECT,
                )
            }
        } catch (e: RuntimeException) {
            "unknown (${e.javaClass.simpleName}: ${e.message})"
        }

    /** Calls [changed] (through [post]) whenever Android reports a preferred-mixer change for a device. */
    fun onPreferenceChanged(audioManager: AudioManager, post: (Runnable) -> Unit, changed: (AudioDeviceInfo) -> Unit) {
        runCatching {
            audioManager.addOnPreferredMixerAttributesChangedListener({ post(it) }) { _, device, _ -> changed(device) }
        }.onFailure { Log.w("HiResOutput", "no report of mixer preference changes", it) }
    }

    /** [device] offers a bit-perfect mixer at some rate. */
    fun offersBitPerfect(audioManager: AudioManager, device: AudioDeviceInfo): Boolean =
        runCatching { audioManager.getSupportedMixerAttributes(device) }.getOrDefault(emptyList())
            .any { it.mixerBehavior == AudioMixerAttributes.MIXER_BEHAVIOR_BIT_PERFECT }
}
