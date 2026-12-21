package com.stash.core.media.output.usb

import com.stash.core.data.prefs.DacLevelPreference
import com.stash.core.media.output.MixerDecision
import com.stash.core.media.output.SampleFormat
import com.stash.core.usbaudio.UsbAudioDevice
import com.stash.core.usbaudio.UsbAudioException
import com.stash.core.usbaudio.UsbAudioOffer
import com.stash.core.usbaudio.UsbAudioStats
import com.stash.core.usbaudio.UsbAudioStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking

/** The USB DAC plugged into the phone. [path] names this plug-in, [key] the model (its level is kept under it), [name] is for people. */
data class AttachedDac(val path: String, val key: String, val name: String)

/** What the DAC is asked to run at for one stream. */
data class DacFormat(val sampleRate: Int, val sample: SampleFormat, val channels: Int) {
    val frameSize: Int get() = sample.frameSize(channels)
}

/** The DAC's volume while Stash has it: what the volume keys and the system's slider move, 0 to [TOP]. */
data class DacVolume(val dac: String, val level: Int) {
    companion object {
        const val TOP = UsbAudioDevice.TOP_LEVEL
    }
}

/** Why a song isn't played by Stash's own USB driver although that is what was chosen; the signal path says it. */
enum class ExclusiveMiss {
    /** Android asks the listener once per plug-in whether Stash may use the DAC: not answered yet, or "no". */
    NOT_ALLOWED,

    /** The driver plays at 1x only. */
    SPEED,

    /** Listen Together nudges the speed all session long. */
    LISTEN_TOGETHER,

    /** The DAC itself has no setting for this song's rate. */
    RATE_NOT_ON_DAC,

    /** The DAC would not work with the driver (the diagnostics bundle says how); not tried again until it is replugged. */
    FAILED,
}

/** The Android side of [ExclusiveDac]; a fake in its tests. */
interface DacHost {
    /** This build and phone can do it at all. */
    val available: Boolean

    /** The DAC plugged in now, or null. */
    fun attached(): AttachedDac?

    fun allowed(dac: AttachedDac): Boolean

    /** What [dac] declares, without taking it from Android. */
    fun offers(dac: AttachedDac): List<UsbAudioOffer>

    /** Takes [dac] from Android; the stream's close gives it back. */
    fun open(dac: AttachedDac): UsbAudioStream

    /** Android lists a USB output. */
    fun androidHasDac(): Boolean

    /** Something other than Stash's own USB stream is playing sound on this phone. */
    fun othersPlaying(): Boolean

    /** Asks the listener, in Android's own dialog, whether Stash may use [dac]; [answered] once they said yes or no. */
    fun ask(dac: AttachedDac, answered: () -> Unit)

    /** See [ExclusiveDac.followOurs]; run on the main thread. */
    var onOurs: ((Boolean) -> Unit)?

    /** Told before the DAC is taken (true) and once Android has it back (false). Returns when [onOurs] has run. */
    fun dacIsOurs(ours: Boolean)

    fun log(line: String)
}

/**
 * Stash's own USB output ([com.stash.core.data.prefs.HiResOutputMode.EXCLUSIVE]): takes the DAC over from Android
 * while a song plays, keeps it fed, and gives it back.
 *
 * One thread of its own does everything with the DAC. Streams ([ExclusiveAudioOutput], one per Media3 audio output) come
 * and go with every seek and song; the DAC stays taken across them, so a seek costs a few milliseconds. One stream plays
 * at a time: another one starting takes the DAC from it, and the first is rebuilt when it plays again.
 *
 * The DAC goes back to Android [IDLE_MS] after the last stream paused or ended, at once when something else on the phone
 * starts to play meanwhile, and on [handBack]. Until Android has it ([returning]) an ordinary stream must not start: it
 * would come out of the phone's speaker.
 *
 * HEARING SAFETY: a level only ever comes from the listener ([setLevel], or what they had on this DAC before); a DAC
 * they never set one on starts quiet, which the driver sees to.
 */
@Singleton
class ExclusiveDac internal constructor(
    private val host: DacHost,
    private val levels: DacLevelPreference,
    private val nowMs: () -> Long,
    private val scope: CoroutineScope,
    /** False in tests, which run the thread's work themselves ([runPending], [step]). */
    private val ownThread: Boolean,
) {
    @Inject constructor(host: AndroidDacHost, levels: DacLevelPreference) : this(
        host, levels, { System.nanoTime() / 1_000_000L }, CoroutineScope(SupervisorJob() + Dispatchers.IO), ownThread = true,
    )

    private val _volume = MutableStateFlow<DacVolume?>(null)

    /** The DAC's volume while Stash has the DAC, or null while Android has it. */
    val volume: StateFlow<DacVolume?> = _volume.asStateFlow()

    private val _untouched = MutableStateFlow(false)

    /** The samples Stash's output stage hands over reach the DAC as they are: the DAC itself does the volume. */
    val untouched: StateFlow<Boolean> = _untouched.asStateFlow()

    private val _lost = MutableSharedFlow<Unit>(extraBufferCapacity = 1)

    /** The DAC was unplugged under the music, or never came back to Android: whoever plays must pause, as for headphones. */
    val lost: SharedFlow<Unit> = _lost.asSharedFlow()

    val available: Boolean get() = host.available

    /** Stash has the DAC, or is about to. */
    @Volatile var holds: Boolean = false
        private set

    /** Set the moment a hand-back is asked for. */
    @Volatile private var leaving = false

    /** The hand-back's two deadlines on [nowMs]; 0: none is under way. */
    @Volatile private var returnedAt = 0L

    /** What the driver refused, by plug-in: "path" for the DAC as a whole, "path:rate:format:channels" for one format. */
    private val refused = ConcurrentHashMap<String, String>()
    private val offers = ConcurrentHashMap<String, List<UsbAudioOffer>>()

    /** The plug-ins Android's question was put up for: once each, whatever the answer. */
    private val asked = ConcurrentHashMap.newKeySet<String>()

    // ---- planning (any thread) -----------------------------------------------------------------------------

    /** What this DAC would play a song with, or why it won't. Null: no DAC, or not a phone or build that can. */
    sealed interface Answer {
        data class Yes(val dac: AttachedDac, val format: DacFormat) : Answer
        data class No(val dac: AttachedDac, val miss: ExclusiveMiss) : Answer
    }

    /**
     * How a song of [sampleRate] and [channels] would play. 24 bits when the DAC has them, for a 16-bit song too: its
     * samples are the same with zeros below, and the EQ and a software volume have room. Takes nothing.
     */
    fun answer(sampleRate: Int, channels: Int): Answer? {
        if (!host.available) return null
        val dac = host.attached() ?: return null
        if (!host.allowed(dac)) return Answer.No(dac, ExclusiveMiss.NOT_ALLOWED)
        if (refused.containsKey(dac.path)) return Answer.No(dac, ExclusiveMiss.FAILED)
        val offered = offers[dac.path] ?: runCatching { host.offers(dac) }
            .onFailure { host.log("the DAC's descriptors make no sense: $it") }
            .getOrDefault(emptyList())
            .also { offers[dac.path] = it }
        if (offered.isEmpty()) return Answer.No(dac, ExclusiveMiss.FAILED)
        for (sample in WIDTHS) {
            val format = DacFormat(sampleRate, sample, channels)
            val has = offered.any { it.bits >= sample.bits && it.channels >= channels && it.mayRunAt(sampleRate) }
            if (has && !refused.containsKey(format.on(dac))) return Answer.Yes(dac, format)
        }
        return Answer.No(dac, ExclusiveMiss.RATE_NOT_ON_DAC)
    }

    private fun DacFormat.on(dac: AttachedDac) = "${dac.path}:$sampleRate:$sample:$channels"

    /** The mode was chosen again: what was refused, by the DAC or by the listener, gets another try. */
    fun forgetRefusals() {
        refused.clear()
        offers.clear()
        asked.clear()
    }

    /** Has Android ask whether Stash may use the DAC, unless it may or was asked since it was plugged in. */
    fun askOnce(answered: () -> Unit) {
        if (!host.available) return
        val dac = host.attached() ?: return
        if (!host.allowed(dac) && asked.add(dac.path)) host.ask(dac, answered)
    }

    /** Android lists a USB output: the only clue to where music goes before Android 13. */
    val androidHasDac: Boolean get() = host.androidHasDac()

    /** The DAC is on its way back to Android: an ordinary stream started now would play on the phone's speaker. */
    fun returning(): Boolean {
        if (leaving) return true
        val at = returnedAt
        if (at == 0L) return false
        val since = nowMs() - at
        val done = when {
            since < SETTLE_MS -> false
            since > RETURN_MS + PAUSE_MS -> true
            else -> host.androidHasDac() || host.attached() == null
        }
        if (done) returnedAt = 0L
        return !done
    }

    // ---- the streams' side (playback threads) and the listener's (main) ------------------------------------

    /** A stream for what was planned ([answer]); nothing is taken before it plays. */
    internal fun stream(plan: MixerDecision.Exclusive, audioSessionId: Int) =
        ExclusiveAudioOutput(this, plan.dac, plan.format, audioSessionId)

    /** A stream is playing on the DAC right now. */
    internal val busy: Boolean get() = playing != null && held?.idleSince == null

    /**
     * While Stash has the DAC, an "headphones unplugged" from Android is nothing but Android losing its own route to it,
     * and no player of Stash's may pause for it. [change] is told so (true) before the DAC is taken and when it counts
     * again (false), on the main thread; [ours] is how things stand now.
     */
    fun followOurs(change: ((Boolean) -> Unit)?) {
        host.onOurs = change
    }

    val ours: Boolean get() = toldOurs

    internal fun play(stream: ExclusiveAudioOutput) {
        holds = true // before Android can say the DAC is gone, and be believed
        post { doPlay(stream) }
    }

    internal fun pause(stream: ExclusiveAudioOutput) = post { doPause(stream) }

    internal fun release(stream: ExclusiveAudioOutput) = post { doRelease(stream) }

    /** Gives the DAC back to Android now, whatever plays on it. */
    fun handBack() {
        if (!holds) return
        leaving = true
        post { giveBack("asked for") }
    }

    /** The listener wants the DAC at [level]. */
    fun setLevel(level: Int) {
        val wanted = level.coerceIn(0, DacVolume.TOP)
        _volume.update { it?.copy(level = wanted) }
        post { held?.run { target = wanted; chosen = true } }
    }

    // ---- the DAC's thread ----------------------------------------------------------------------------------

    private class Held(val dac: AttachedDac, val stream: UsbAudioStream) {
        var configured = false

        /** The level the DAC is at (below 0: not started yet, and none was ever chosen on it) and the one it is moving to. */
        var level = UsbAudioDevice.NO_LEVEL
        var target = UsbAudioDevice.NO_LEVEL

        /** [target] is the listener's own choice, to be kept; the quiet first level isn't. */
        var chosen = false
        var saved = UsbAudioDevice.NO_LEVEL
        var movedAt = 0L

        /** Since when nothing plays; null while something does. */
        @Volatile var idleSince: Long? = null
        var checkedAt = 0L

        /** Frames the DAC had played of earlier streams when the present one began. */
        var base = 0L
        var underruns = 0L
        var untouchedSince = 0L
    }

    private val tasks = LinkedBlockingQueue<() -> Unit>()
    private var thread: Thread? = null
    @Volatile private var held: Held? = null
    @Volatile private var playing: ExclusiveAudioOutput? = null

    /** [DacHost.dacIsOurs] was last told true. */
    @Volatile private var toldOurs = false

    /** Android was given up on for this hand-back, and the player told. */
    private var gaveUp = false

    private fun post(task: () -> Unit) {
        tasks += task
        if (ownThread) synchronized(tasks) {
            if (thread == null) thread = Thread(::loop, "StashUsbDac").also { it.isDaemon = true; it.start() }
        }
    }

    private fun loop() {
        try {
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_URGENT_AUDIO)
        } catch (_: RuntimeException) {
            // Refused on some builds: the default has to do.
        }
        while (true) {
            val task = when {
                held?.configured == true -> tasks.poll() // the pump below does the waiting
                held != null || toldOurs -> tasks.poll(TICK_MS, TimeUnit.MILLISECONDS)
                else -> tasks.take()
            }
            if (task != null) run(task) else step()
        }
    }

    private fun run(task: () -> Unit) {
        try {
            task()
        } catch (e: UsbAudioException) {
            failed(e)
        } catch (e: RuntimeException) {
            failed(UsbAudioException("internal", e.toString()))
        }
    }

    /** For tests: runs everything asked for so far on the calling thread. */
    internal fun runPending() {
        while (true) run(tasks.poll() ?: return)
    }

    /** One turn of the DAC's thread with nothing asked of it: feed the DAC, move its volume, see whether to give it back. */
    internal fun step() {
        val h = held
        if (h == null) {
            finishReturn()
            return
        }
        try {
            if (h.configured) {
                h.stream.pump(PUMP_WAIT_MS)
                published(h, h.stream.stats())
                moveLevel(h)
            }
        } catch (e: UsbAudioException) {
            failed(e)
            return
        }
        val idle = h.idleSince ?: return
        val now = nowMs()
        if (now - h.checkedAt < TICK_MS) return
        h.checkedAt = now
        when {
            now - idle > IDLE_MS -> giveBack("nothing played for ${IDLE_MS / 1000} s")
            // Not in the first moment: a seek or a new song leaves the DAC idle just as briefly.
            now - idle > IDLE_GRACE_MS && host.othersPlaying() -> giveBack("something else plays")
        }
    }

    private fun published(h: Held, stats: UsbAudioStats) {
        lastStats = stats
        playing?.onPlayed(stats.framesPlayed - h.base, stats.underruns - h.underruns)
        h.underruns = stats.underruns
        // Only what lasts is told: every start, pause and volume step fades for a moment.
        if (playing == null || h.idleSince != null || stats.bitPerfect == _untouched.value) {
            h.untouchedSince = 0L
        } else if (h.untouchedSince == 0L) {
            h.untouchedSince = nowMs()
        } else if (nowMs() - h.untouchedSince > UNTOUCHED_AFTER_MS) {
            _untouched.value = stats.bitPerfect
        }
    }

    /** Down at once, up one level at a time: a slider flung to the top is still a second and a half of getting louder. */
    private fun moveLevel(h: Held) {
        val now = nowMs()
        if (h.level != h.target) {
            if (h.target > h.level && now - h.movedAt < LEVEL_UP_MS) return
            h.level = if (h.target < h.level) h.target else h.level + 1
            h.stream.setLevel(h.level)
            h.movedAt = now
        } else if (h.chosen && h.saved != h.level && now - h.movedAt > SAVE_AFTER_MS) {
            save(h)
        }
    }

    private fun save(h: Held) {
        if (!h.chosen || h.saved == h.target) return
        h.saved = h.target
        val (key, level) = h.dac.key to h.target
        scope.launch { runCatching { levels.setLevel(key, level) }.onFailure { host.log("the level was not kept: $it") } }
    }

    private fun doPlay(stream: ExclusiveAudioOutput) {
        if (stream.isLost) {
            holds = held != null
            return // its next write asks for another one
        }
        try {
            begin(stream)
        } catch (e: UsbAudioException) {
            stream.lose(gone = e.kind == UsbAudioException.DISCONNECTED)
            throw e
        } catch (e: RuntimeException) {
            stream.lose()
            throw e
        }
    }

    private fun begin(stream: ExclusiveAudioOutput) {
        leaving = false
        val h = held?.takeIf { it.dac.path == stream.dac.path } ?: take(stream) ?: return
        h.idleSince = null
        if (playing === stream) {
            h.stream.resume()
            return
        }
        playing?.lose(taken = true)
        playing = null
        h.stream.flush()
        if (!configure(h, stream)) return
        val stats = h.stream.stats()
        h.base = stats.framesPlayed
        h.underruns = stats.underruns
        stream.attach(h.stream)
        playing = stream
        val at = h.stream.start(h.target)
        if (h.target < 0) {
            h.target = at
            host.log("no level was ever chosen on this DAC: it starts quiet, at $at of ${DacVolume.TOP}")
        }
        h.level = at
        _volume.value = DacVolume(h.dac.name, h.target)
        // Told right away for a new stream: what the last one was says nothing about this one.
        h.untouchedSince = 0L
    }

    /** Puts the DAC in [stream]'s format. False when it can't: the stream is lost and will be planned again. */
    private fun configure(h: Held, stream: ExclusiveAudioOutput): Boolean {
        try {
            lastFormat = h.stream.configure(stream.format.sampleRate, stream.format.sample.bits, stream.format.channels)
            h.configured = true
            host.log("playing on ${h.dac.name}: ${stream.format}")
            return true
        } catch (e: UsbAudioException) {
            if (e.kind != UsbAudioException.NO_FORMAT) throw e
            // Only the open DAC knows (a UAC2 clock's rates). The narrower format is tried here and now, so that the
            // stream is rebuilt once, not once for each.
            h.configured = false
            refused[stream.format.on(h.dac)] = e.message.orEmpty()
            val narrower = WIDTHS.getOrNull(WIDTHS.indexOf(stream.format.sample) + 1)
            if (narrower != null) {
                val next = stream.format.copy(sample = narrower)
                try {
                    h.stream.configure(next.sampleRate, next.sample.bits, next.channels)
                } catch (e2: UsbAudioException) {
                    if (e2.kind != UsbAudioException.NO_FORMAT) throw e2
                    refused[next.on(h.dac)] = e2.message.orEmpty()
                }
            }
            host.log("${h.dac.name} does not run at ${stream.format}: ${e.message}")
            h.idleSince = nowMs()
            stream.lose()
            return false
        }
    }

    private fun take(stream: ExclusiveAudioOutput): Held? {
        held?.let { giveBack("another DAC") }
        val dac = host.attached()?.takeIf { it.path == stream.dac.path && host.allowed(it) }
        if (dac == null) {
            holds = false
            stream.lose()
            return null
        }
        holds = true
        returnedAt = 0L
        gaveUp = false
        if (!toldOurs) {
            toldOurs = true
            host.dacIsOurs(true)
        }
        val opened = try {
            host.open(dac)
        } catch (e: UsbAudioException) {
            refused[dac.path] = e.toString()
            lastFailure = e.toString()
            host.log("${dac.name} can't be taken over: $e")
            holds = false
            returnedAt = nowMs()
            stream.lose()
            return null
        }
        val before = runBlocking { runCatching { levels.level(dac.key) }.getOrNull() }
        return Held(dac, opened).also {
            it.target = before ?: UsbAudioDevice.NO_LEVEL
            it.saved = it.target
            held = it
        }
    }

    private fun doPause(stream: ExclusiveAudioOutput) {
        if (playing !== stream) return
        val h = held ?: return
        h.stream.pause()
        h.idleSince = nowMs()
    }

    private fun doRelease(stream: ExclusiveAudioOutput) {
        if (playing !== stream) {
            // Never got as far as the DAC (played and released at once, or lost): nothing to take from it.
            if (held == null) holds = false
            return
        }
        playing = null
        val h = held ?: return
        h.idleSince = h.idleSince ?: nowMs()
        h.stream.pause()
        h.stream.flush()
    }

    private fun failed(e: UsbAudioException) {
        lastFailure = e.toString()
        val h = held
        host.log("the USB driver failed: $e")
        if (h == null) {
            holds = false
            leaving = false
            return
        }
        if (e.kind == UsbAudioException.DISCONNECTED || host.attached()?.path != h.dac.path) {
            drop(h, gone = true)
            holds = false
            leaving = false
            _lost.tryEmit(Unit)
        } else {
            refused[h.dac.path] = e.toString()
            giveBack("the driver failed")
        }
    }

    private fun giveBack(why: String) {
        val h = held
        if (h != null) {
            host.log("giving ${h.dac.name} back to Android: $why")
            drop(h, gone = false)
            gaveUp = false
            returnedAt = nowMs()
        }
        holds = false
        leaving = false
    }

    private fun drop(h: Held, gone: Boolean) {
        save(h)
        playing?.lose(gone)
        playing = null
        held = null
        _volume.value = null
        _untouched.value = false
        lastTrace = runCatching { h.stream.close() }.getOrElse { it.toString() }
    }

    /** After a hand-back: once Android has the DAC, its "headphones unplugged" counts again. */
    private fun finishReturn() {
        val at = returnedAt
        if (!gaveUp && at != 0L && nowMs() - at > RETURN_MS && returning()) {
            // Android never took it back. What waits for it would come out of the speaker: pause instead. The waiting
            // goes on for PAUSE_MS more, so that the pause is there before it ends.
            gaveUp = true
            host.log("Android did not take the DAC back within ${RETURN_MS / 1000} s")
            _lost.tryEmit(Unit)
        }
        if (toldOurs && !returning()) {
            toldOurs = false
            host.dacIsOurs(false)
        }
    }

    // ---- diagnostics ---------------------------------------------------------------------------------------

    @Volatile private var lastFormat: String? = null
    @Volatile private var lastStats: UsbAudioStats? = null
    @Volatile private var lastFailure: String? = null
    @Volatile private var lastTrace: String? = null

    /** The driver's lines of the diagnostics bundle: the DAC as it describes itself, no serial number, no address. */
    fun diagnostics(): String = buildString {
        append("Stash's USB driver:     ")
        append(if (!host.available) "not on this phone" else UsbAudioDevice.version() ?: "not in this build")
        val dac = host.attached()
        appendLine().append("  DAC: ${dac?.let { "${it.name} (${it.key})" } ?: "none"}")
        if (dac != null) {
            append(", ").append(if (host.allowed(dac)) "Stash may use it" else "Stash may not use it yet")
            offers[dac.path]?.forEach { o ->
                val rates = if (o.ratesUnknown) "rates only the open DAC knows" else (o.rates + o.ranges).joinToString("/")
                appendLine().append("  declares ${o.bits}-bit, ${o.channels} ch: $rates")
            }
        }
        append("\n  now: ").append(if (holds) "Stash has it, volume ${_volume.value?.level} of ${DacVolume.TOP}" else "Android has it")
        refused.forEach { (what, why) -> append("\n  refused ${what.substringAfter(':', "the DAC")}: ${why.lineSequence().first()}") }
        lastFormat?.let { append("\n  last format:\n").append(it.prependIndent("    ")) }
        lastStats?.let { append("\n  last numbers: $it") }
        lastFailure?.let { append("\n  last failure:\n").append(it.prependIndent("    ")) }
        lastTrace?.let { append("\n  last hand-back:\n").append(it.prependIndent("    ")) }
    }

    internal companion object {
        /** What is asked of the DAC, best first. */
        val WIDTHS = listOf(SampleFormat.INT24, SampleFormat.INT16)

        /** How long the DAC is kept after a pause. */
        const val IDLE_MS = 30_000L
        const val IDLE_GRACE_MS = 1_000L
        const val TICK_MS = 100L

        /** The driver's transfers come back every 4 ms; this is only the limit for a stalled bus. */
        const val PUMP_WAIT_MS = 10

        /** After a hand-back the kernel's driver sets the DAC up again; Android can't open it before that. */
        const val SETTLE_MS = 600L
        const val RETURN_MS = 4_000L

        /** How long a pause asked of the player may take to arrive. */
        const val PAUSE_MS = 500L
        const val LEVEL_UP_MS = 40L
        const val SAVE_AFTER_MS = 1_000L
        const val UNTOUCHED_AFTER_MS = 300L
    }
}
