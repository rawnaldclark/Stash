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
import java.util.concurrent.atomic.AtomicInteger
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull

/** The USB DAC plugged into the phone. [path] names this plug-in, [key] the model (its level is kept under it), [name] is for people. */
data class AttachedDac(val path: String, val key: String, val name: String)

/** What the DAC is asked to run at for one stream. */
data class DacFormat(val sampleRate: Int, val sample: SampleFormat, val channels: Int) {
    val frameSize: Int get() = sample.frameSize(channels)
}

/** The DAC's volume while Stash has it, 0 to [TOP]: what Android's media volume stands for meanwhile ([AndroidVolume]). */
data class DacVolume(val dac: String, val level: Int) {
    companion object {
        const val TOP = UsbAudioDevice.TOP_LEVEL
    }
}

/** Why a song isn't played by Stash's own USB driver although that is what was chosen; the signal path says it. */
enum class ExclusiveMiss {
    /** Android asks the listener once per plug-in whether Stash may use the DAC: not answered yet, or "no". */
    NOT_ALLOWED,

    /** The listener said yes, and Android keeps a DAC that has a microphone from every app while microphone access is off. */
    MICROPHONE_OFF,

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

    /** Music Android plays now would come out of its USB output (not of Bluetooth headphones, say). */
    fun androidPlaysToDac(): Boolean

    /** Music Android plays now would come out of the phone itself. */
    fun androidPlaysToPhone(): Boolean

    /**
     * Turns Android's own media volume down, never up, to at most [db] below the USB output's full volume. False: not now, it
     * is muted, or Android wouldn't.
     */
    fun noLouderThan(db: Double): Boolean

    /** Where Android's media volume stands, when it is the one of its USB output; else null. */
    fun step(): VolumeStep?

    /**
     * Told each time the listener moves Android's media volume while the DAC is Stash's ([dacIsOurs]). To where it was: Android
     * moved it, and it is to show the level again. Main thread.
     */
    var onVolume: ((VolumeMove) -> Unit)?

    /**
     * Told when Android's media volume is muted (Do Not Disturb, a mute key), and when no more, from the first time the DAC
     * is Stash's on ([dacIsOurs]). Main thread.
     */
    var onMuted: ((Boolean) -> Unit)?

    /** Has Android's media volume, when it is the one of its USB output, show [level] (asked for when it is set; null: leave it). */
    fun showLevel(level: () -> Int?)

    /**
     * Turns Android's media volume a step up or down from where it shows [level], with its slider on the screen, and has
     * told [onVolume] when it returns. False: that volume isn't the DAC's, and was left alone, or it is as low as it goes
     * and the DAC may not be. True also where all there is to do is to end a mute, or that can't be ended. Main thread.
     */
    fun turnVolume(louder: Boolean, level: () -> Int?): Boolean

    /** Told the [AttachedDac.path] of every USB device that is unplugged. Main thread. */
    var onUnplugged: ((String) -> Unit)?

    /** Something other than Stash's own USB stream is playing sound on this phone, or a call is on. */
    fun othersPlaying(): Boolean

    /**
     * Asks the listener, in Android's own dialog, whether Stash may use [dac]; [answered] with what they said, on the main
     * thread, or never. False: Android would not ask.
     */
    fun ask(dac: AttachedDac, answered: (yes: Boolean) -> Unit): Boolean

    /** The phone's screen is on and not locked: a question of Android's can be seen. */
    fun screenInUse(): Boolean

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
 * would come out of the phone's speaker. When it can't get it (unplugged on the way, or never taken back) the player is
 * told to pause ([lost]), and what was waiting stays silent until it is played again ([losses]).
 *
 * Stash may use a DAC once the listener has said so to Android, at every plug-in anew. The music waits for that answer
 * ([asking]): begun through Android it would move to the driver in the middle, and be as loud as two outputs are.
 *
 * HEARING SAFETY
 * - A level only ever comes from the listener ([moved], or what they had on this DAC before); a DAC they never set one
 *   on starts quiet, which the driver sees to.
 * - The volume keys move Android's own media volume, and the DAC follows ([AndroidVolume]). It may stand at full when the
 *   DAC is taken: it is made to show the DAC's level then, never the other way round, and no press of "quieter" makes
 *   the DAC louder, whatever it shows.
 * - "Quieter" counts from what is heard, at once, also while the level is still on its way up. "Louder", on a DAC the
 *   listener has no level of yet, reaches a press beyond what is heard: a key held down there stops soon after it is let
 *   go ([turn]).
 * - Android moves its volume by itself too: it mutes it and lets it be heard again, and makes up for a step it wanted
 *   confirmed first. None of that is "louder" ([DacHost.onVolume]). While it is muted the DAC is silent, and then where it was.
 * - A level is kept together with the scale it was chosen on, and a louder one only once it has lasted. When the DAC's
 *   volume control did not do as told, only a quieter one is kept: where that control stood is not known.
 * - Android's steps are other decibels than the DAC's levels: its volume is brought down to what was heard last before
 *   anything plays through Android on the DAC again, however long that takes and wherever the DAC was meanwhile
 *   ([settle]). Turned down from there by the listener, it is a level they chose, and Stash starts no louder.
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

    /**
     * The DAC was unplugged under the music, or under a song that waited for it, or never came back to Android: whoever plays
     * must pause, as for headphones.
     */
    val lost: SharedFlow<Unit> = _lost.asSharedFlow()

    val available: Boolean get() = host.available

    /** Stash has the DAC, or is about to. */
    @Volatile var holds: Boolean = false
        private set

    /** Hand-backs asked for so far, and those the DAC's thread is done with. */
    private val handBacks = AtomicInteger()
    @Volatile private var handBacksDone = 0

    /** The DAC is between Stash and Android. Only the DAC's thread moves this. */
    @Volatile private var away = false

    /** Goes up each time the DAC is lost; see [lost]. A stream that was waiting for the DAC then stays silent. */
    val losses: Int get() = lossesSoFar.get()
    private val lossesSoFar = AtomicInteger()

    /** The DAC Android was asked to take back although Stash never had it, by plug-in: once each. */
    private val rescued = ConcurrentHashMap.newKeySet<String>()

    /** What the driver refused, by plug-in: "path" for the DAC as a whole, "path:rate:format:channels" for one format. */
    private val refused = ConcurrentHashMap<String, String>()
    private val offers = ConcurrentHashMap<String, List<UsbAudioOffer>>()

    /** The plug-ins Android's question was put up for: once each, whatever the answer. */
    private val asked = ConcurrentHashMap.newKeySet<String>()

    /** The plug-ins the answer was yes for and Android keeps from Stash all the same. */
    private val blocked = ConcurrentHashMap.newKeySet<String>()

    /** Android's question about the DAC at [path], which the music waits for until [until]. */
    private class Question(val path: String, val until: Long) {
        /** When to see again whether the listener can still see it. */
        @Volatile var lookAt = 0L
    }

    /** The one that isn't answered yet, for as long as the music waits; see [asking]. */
    @Volatile private var question: Question? = null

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
        if (!host.allowed(dac)) {
            return Answer.No(dac, if (dac.path in blocked) ExclusiveMiss.MICROPHONE_OFF else ExclusiveMiss.NOT_ALLOWED)
        }
        // A permission ends with the plug-in; when it is missing again, that is a new one.
        asked -= dac.path
        blocked -= dac.path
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
        rescued.clear()
        refused.clear()
        offers.clear()
        asked.clear()
        blocked.clear()
        question = null
    }

    /** What is remembered of a plug-in ends with it. The next one may well come under the same name. */
    private fun unplugged(path: String) {
        rescued -= path
        refused.keys.removeAll { it == path || it.startsWith("$path:") }
        offers -= path
        asked -= path
        blocked -= path
        if (question?.path != path) return
        // The song that waits for the answer would start on the phone's speaker now.
        lossesSoFar.incrementAndGet()
        question = null // in this order: who waits looks for the question first
        _lost.tryEmit(Unit)
    }

    /**
     * Has Android ask whether Stash may use the DAC, unless it may or was asked since it was plugged in. [answered] is run
     * on the main thread before the music that waits goes on ([asking]): by then what follows from the answer is known.
     */
    fun askOnce(answered: () -> Unit) {
        if (!host.available) return
        val dac = host.attached() ?: return
        if (host.allowed(dac) || !asked.add(dac.path)) return
        // Before a locked phone, or one with its screen off, nobody can answer: the music doesn't wait for it then.
        val put = if (host.screenInUse()) Question(dac.path, nowMs() + ANSWER_MS) else null
        question = put
        val asks = host.ask(dac) { yes ->
            if (host.attached()?.path != dac.path) {
                unplugged(dac.path) // the question went with the DAC, and that may be heard of here first
            } else {
                if (yes && !host.allowed(dac)) blocked += dac.path
                answered()
                if (question === put) question = null
            }
        }
        if (!asks) question = null
    }

    /**
     * The listener has Android's question whether Stash may use the DAC before them: until they have answered it, none of
     * Stash's music plays through Android. That ends for good when they can't see it any more, or haven't answered for
     * [ANSWER_MS]; a later yes still moves the song over.
     */
    fun asking(): Boolean {
        val open = question ?: return false
        val now = nowMs()
        val seen = now < open.lookAt || host.screenInUse().also { open.lookAt = now + LOOK_MS }
        if (seen && now < open.until) return true
        if (question === open) question = null
        return false
    }

    /** Music Android plays now would come out of its USB output: the only clue before Android 13. */
    val androidPlaysToDac: Boolean get() = host.androidPlaysToDac()

    /**
     * A DAC is plugged in that Stash may use and Android has not got: it never took it back, or Stash was killed while it
     * had it. Music would come out of the phone, which nobody with a DAC plugged in wants.
     */
    fun stranded(): Boolean {
        if (!host.available || host.androidHasDac()) return false
        val dac = host.attached() ?: return false
        return host.allowed(dac) && host.androidPlaysToPhone()
    }

    /** The DAC is on its way back to Android: an ordinary stream started now would play on the phone's speaker. */
    // The counters first: [away] is set before a hand-back counts as done.
    fun returning(): Boolean = handBacksDone != handBacks.get() || away

    // ---- the streams' side (playback threads) and the listener's (main) ------------------------------------

    /** A stream for what was planned ([answer]); nothing is taken before it plays. */
    internal fun stream(plan: MixerDecision.Exclusive, audioSessionId: Int) =
        ExclusiveAudioOutput(this, plan.dac, plan.format, audioSessionId)

    /** A stream is playing on the DAC right now. */
    internal val busy: Boolean get() = playing != null && held?.idleSince == null

    /**
     * While Stash has the DAC, an "headphones unplugged" from Android is nothing but Android losing its own route to it,
     * and no player of Stash's may pause for it. [change] is told so (true) before the DAC is taken and when it counts
     * again (false), and at once how things stand now ([ours]). Main thread.
     */
    fun followOurs(change: ((Boolean) -> Unit)?) {
        host.onOurs = change
        change?.invoke(ours) // it may have changed since whoever follows was built
    }

    val ours: Boolean get() = toldOurs

    internal fun play(stream: ExclusiveAudioOutput) {
        val asked = handBacks.get()
        holds = true // before Android can say the DAC is gone, and be believed
        post { doPlay(stream, asked) }
    }

    internal fun pause(stream: ExclusiveAudioOutput) = post { doPause(stream) }

    internal fun release(stream: ExclusiveAudioOutput) = post { doRelease(stream) }

    /**
     * Gives the DAC back to Android now, whatever plays on it; what was asked to play before this doesn't any more.
     * [rescue]: also when Stash hasn't got it but Android hasn't either ([stranded]), once per plug-in.
     */
    fun handBack(rescue: Boolean = false) {
        val stranded = if (holds || !rescue) null else host.attached()?.takeIf { stranded() && rescued.add(it.path) }
        if (!holds && stranded == null) return
        val number = handBacks.incrementAndGet()
        post {
            try {
                giveBack("asked for")
                if (stranded != null && !away) rescue(stranded)
            } finally {
                handBacksDone = number
            }
        }
    }

    /** [handBack], and back when Android has the DAC, or won't get it. */
    suspend fun handBackAndWait() {
        handBack()
        withTimeoutOrNull(RETURN_MS + 2 * PAUSE_MS) { while (returning()) delay(RETURN_TICK_MS) }
    }

    init {
        host.onVolume = ::moved
        host.onMuted = ::muted
        host.onUnplugged = ::unplugged
    }

    /**
     * A volume key was pressed on one of Stash's own screens; [repeat]: it is still held down. True: it was the DAC's,
     * and is dealt with.
     *
     * While a song plays on the DAC nothing plays through Android, and Android gives the keys by what plays: the first
     * press only brings up its slider, and on some phones (Samsung's, when so set) they turn the ringtone. Where
     * Android's volume isn't the DAC's, because it has lost sight of the DAC, the key moves the level by itself.
     *
     * "Louder" held down waits for the DAC: the next press counts once the last one is heard.
     */
    fun volumeKey(louder: Boolean, repeat: Boolean = false): Boolean {
        if (!busy) return false
        val level = _volume.value?.level ?: return true // the DAC is only just starting
        if (louder && repeat && (held?.let(::heard) ?: level) < level) return true
        if (!host.turnVolume(louder) { _volume.value?.level }) {
            turn(louder, PRESS) { (if (louder) it + PRESS else it - PRESS).coerceIn(0, DacVolume.TOP) }
        }
        return true
    }

    /** The listener moved Android's media volume: the DAC follows. */
    private fun moved(move: VolumeMove) {
        if (move.to == move.from) showSoon()
        else turn(louder = move.to > move.from, AndroidVolume.press(move.top)) { AndroidVolume.moved(it, move) }
    }

    /** Android has its media volume muted, or no more. The level stays what it was. */
    @Volatile private var muted = false

    private fun muted(now: Boolean) {
        if (now != muted && holds) {
            host.log(if (now) "Android has the media volume muted: the DAC is silent until that ends" else "Android's media volume is not muted any more")
        }
        muted = now
        if (!now) settle() // it may stand anywhere now
    }

    /** Has Android's volume show the level once the listener is done with it, should it say something else by then. */
    private fun showSoon() {
        synchronized(volumeLock) { held?.showAt = nowMs() + SHOW_MS }
    }

    /** The level the listener hears, or would if Android hadn't muted it; below 0: none yet. */
    private fun heard(h: Held): Int = if (muted) h.level else h.at

    /**
     * The listener wants it [louder], or quieter: [to] tells from the level it is at which one they mean.
     *
     * Quieter is quieter than what is heard, not than where the level is still climbing to. Louder, on a DAC they have no
     * level of yet, goes no further than a press ([press] levels) beyond what is heard: the level climbs slowly there, and
     * a key held down would have it climb on to the top long after it was let go.
     */
    private fun turn(louder: Boolean, press: Int, to: (Int) -> Int) {
        synchronized(volumeLock) {
            val now = _volume.value ?: return
            val h = held ?: return
            val heard = heard(h).takeIf { it >= 0 } ?: now.level
            val level = when {
                !louder -> to(minOf(now.level, heard))
                !h.isNew -> to(now.level)
                else -> minOf(to(now.level), maxOf(now.level, heard + maxOf(REACH, press + 1)))
            }
            h.showAt = nowMs() + SHOW_MS
            if (level == now.level) return
            wanted = level
            _volume.value = now.copy(level = level)
        }
        post { held?.let(::takeWanted) }
    }

    /** Guards [wanted] and every change of [_volume]: what is shown is always the listener's last word. */
    private val volumeLock = Any()

    /** The level the listener asked for that the DAC's thread hasn't taken up yet; below 0: none. */
    private var wanted = UsbAudioDevice.NO_LEVEL

    private fun takeWanted(h: Held) = synchronized(volumeLock) {
        if (wanted >= 0) {
            h.target = wanted
            h.chosen = true
        }
        wanted = UsbAudioDevice.NO_LEVEL
    }

    private fun showVolume(h: Held?) = synchronized(volumeLock) {
        if (h == null) wanted = UsbAudioDevice.NO_LEVEL
        _volume.value = h?.let {
            DacVolume(it.dac.name, if (wanted >= 0) wanted else if (it.target >= 0) it.target else it.level)
        }
    }

    // ---- the DAC's thread ----------------------------------------------------------------------------------

    private class Held(
        val dac: AttachedDac,
        val stream: UsbAudioStream,
        /** Where the listener turned Android's volume down to while it had the DAC, as a level; below 0: they didn't. */
        val turnedDownTo: Int,
    ) {
        var configured = false

        /** The level the DAC is at (below 0: not started yet), and the listener's, which it moves to (below 0: they chose none). */
        @Volatile var level = UsbAudioDevice.NO_LEVEL
        var target = UsbAudioDevice.NO_LEVEL

        /** What the driver was last told: [level], but for a volume that is muted or on its way back from that. */
        @Volatile var at = UsbAudioDevice.NO_LEVEL
        var atSince = 0L

        /** [target] was chosen since the DAC was taken, and [level] has moved since it was last kept. */
        var chosen = false
        var unkept = false

        /** What was kept for this DAC before; below 0: nothing, the listener is new to it. */
        @Volatile var before = UsbAudioDevice.NO_LEVEL

        /** Where the driver starts this DAC by itself, and what its levels move ([UsbAudioStream.levelScale]). */
        @Volatile var first = UsbAudioDevice.NO_LEVEL
        @Volatile var scale = UsbAudioDevice.SCALE_REFUSED

        /**
         * How loud this DAC gets is still to be found out: the listener has no level of it, or one no louder than it starts
         * by itself, while it has a volume control of its own. Those that do nothing are the ones that are turned down.
         */
        val isNew: Boolean get() = before < 0 || scale == UsbAudioDevice.SCALE_DAC && before <= first

        var movedAt = 0L

        /** When Android's volume is to show the level, should it say something else by then; 0: not. */
        @Volatile var showAt = 0L

        /** Since when nothing plays; null while something does. */
        @Volatile var idleSince: Long? = null
        var checkedAt = 0L

        /** Frames the DAC had played of earlier streams when the present one began. */
        var base = 0L
        var underruns = 0L
        var untouchedSince = 0L

        /** When the stream stalled lately ([restart]). */
        val stalls = ArrayDeque<Long>()
    }

    private val tasks = LinkedBlockingQueue<() -> Unit>()
    private var thread: Thread? = null
    @Volatile private var held: Held? = null
    @Volatile private var playing: ExclusiveAudioOutput? = null

    /** [DacHost.dacIsOurs] was last told true. */
    @Volatile private var toldOurs = false

    /** While [away]: when the DAC was let go, when Android first had it again, and when it was lost instead (0: not). */
    private var returnedAt = 0L
    private var androidSince = 0L
    private var lostAt = 0L

    /** The DAC that is on its way. */
    private var leaving: AttachedDac? = null

    /** Guards the two below: [settle] is called from every thread that has something to play. */
    private val owedLock = Any()

    /** How far below its full volume the DAC was heard last, for as long as Android's volume may be louder; else null. */
    @Volatile private var owedDb: Double? = null

    /** Where Android's volume stood when Stash was through with it: lower the next time, the listener turned it down. */
    private var left: VolumeStep? = null

    /** The listener's levels as last read or kept, by [levelKey]; ahead of [levels], which is written later. */
    private val kept = ConcurrentHashMap<String, Int>()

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
                away -> tasks.poll(RETURN_TICK_MS, TimeUnit.MILLISECONDS)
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
            failed(UsbAudioException(INTERNAL, e.toString()))
        }
    }

    /** For tests: runs everything asked for so far on the calling thread. */
    internal fun runPending() {
        while (true) run(tasks.poll() ?: return)
    }

    /** One turn of the DAC's thread with nothing asked of it: feed the DAC, move its volume, see whether to give it back. */
    internal fun step() {
        val h = held
        if (h == null) run(::finishReturn) else run { feed(h) }
    }

    private fun feed(h: Held) {
        if (h.configured) {
            h.stream.pump(PUMP_WAIT_MS)
            published(h, h.stream.stats())
            moveLevel(h)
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

    /**
     * Down at once, up one level at a time: as fast as a held key moves Android's volume, so that what is heard is what the
     * slider says, and a slider flung to the top still is most of a second of getting louder. Much more slowly on a DAC
     * the listener has no level of yet: some have a volume control that does nothing, and are at full volume well before
     * the top.
     */
    private fun moveLevel(h: Held) {
        val now = nowMs()
        if (h.showAt != 0L && synchronized(volumeLock) { (now >= h.showAt).also { if (it) h.showAt = 0L } }) {
            host.showLevel { _volume.value?.level }
        }
        val pace = if (h.isNew) LEVEL_UP_NEW_MS else LEVEL_UP_MS
        val together = h.at == h.level
        if (h.target >= 0 && h.level != h.target) {
            if (h.target < h.level || now - h.movedAt >= pace) {
                h.level = if (h.target < h.level) h.target else h.level + 1
                h.unkept = true
                h.movedAt = now
            }
        } else if (h.unkept && now - h.movedAt > (if (h.level > usual(h)) KEEP_LOUDER_MS else KEEP_QUIETER_MS)) {
            h.unkept = false
            host.log("the listener has ${h.dac.name} at ${h.level} of ${DacVolume.TOP}")
            keep(h)
        }
        // What was muted comes back the way a level is raised.
        val at = when {
            muted -> 0
            together || h.level < h.at -> h.level
            now - h.atSince >= pace -> h.at + 1
            else -> h.at
        }
        if (at != h.at) {
            h.at = at
            h.atSince = now
            h.stream.setLevel(at)
        }
    }

    private fun levelKey(dac: AttachedDac, scale: Int) =
        dac.key + if (scale == UsbAudioDevice.SCALE_SOFTWARE) "/software" else "/dac"

    /** Any more than this is louder than the listener has had it: than what they kept, or where the driver starts by itself. */
    private fun usual(h: Held): Int = kept[levelKey(h.dac, h.stream.levelScale())] ?: h.first

    /** Keeps the level that is heard for the next time, unless it is louder than before and may not be meant (see the class). */
    private fun keep(h: Held) {
        if (!h.chosen || h.level < 0) return
        val scale = h.stream.levelScale()
        val key = levelKey(h.dac, scale)
        val level = minOf(h.level, h.target)
        val before = usual(h)
        if (level == before) return
        // One chosen on a control that doesn't do as told is another loudness the next time.
        if (scale == UsbAudioDevice.SCALE_REFUSED && (level > before || kept[key] == null)) return
        val lasted = h.level == h.target && nowMs() - h.movedAt > KEEP_LOUDER_MS
        if (level > before && !lasted) return
        kept[key] = level
        h.before = level
        // What is newest when it is written, whichever of two writes comes last.
        scope.launch {
            runCatching { levels.setLevel(key, kept.getValue(key)) }.onFailure { host.log("the level was not kept: $it") }
        }
    }

    /**
     * What the listener had on this DAC before, on the scale it has in the format just set, or where they turned Android's
     * volume down to since, if that is quieter.
     */
    private fun recall(h: Held) {
        val scale = h.stream.levelScale()
        if (h.target >= 0 || scale == UsbAudioDevice.SCALE_REFUSED) return
        val key = levelKey(h.dac, scale)
        val before = kept[key] ?: runBlocking { runCatching { levels.level(key) }.getOrNull() } ?: return
        kept[key] = before
        h.before = before
        h.target = before
        if (h.turnedDownTo in 0 until before) {
            h.target = h.turnedDownTo
            h.chosen = true
            h.unkept = true
            h.movedAt = nowMs()
        }
    }

    /** [asked]: the hand-backs asked for when this was. */
    private fun doPlay(stream: ExclusiveAudioOutput, asked: Int) {
        if (asked != handBacks.get()) stream.lose() // one came after it: that is the last word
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
        takeWanted(h)
        recall(h)
        // In the middle of getting louder, a new song goes on from there. With nothing chosen the driver decides, each time.
        val level = if (h.level >= 0 && h.target >= 0) minOf(h.level, h.target) else h.target
        if (level in 0 until h.level) { // turned down in this very moment: to be kept like any other
            h.unkept = true
            h.movedAt = nowMs()
        }
        val silent = muted
        h.at = h.stream.start(if (silent) 0 else level)
        h.atSince = nowMs()
        // Asked only now: a start is when a DAC's control shows that it doesn't do as told.
        h.scale = h.stream.levelScale()
        h.first = h.stream.firstLevel()
        h.level = if (!silent) h.at else if (level >= 0) level else h.first
        if (h.target < 0) host.log("no level was ever chosen on this DAC: it starts quiet, at ${h.level} of ${DacVolume.TOP}")
        showVolume(h)
        host.showLevel { _volume.value?.level }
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
        away = false
        // Asked now: once the DAC is Stash's, Android may not have a volume for it.
        val turnedDownTo = host.step()
            ?.takeIf { now -> synchronized(owedLock) { left?.let { now.at < it.at } == true } }
            ?.let { AndroidVolume.levelAt(it.at, it.top) } ?: UsbAudioDevice.NO_LEVEL
        if (!toldOurs) {
            toldOurs = true
            host.dacIsOurs(true)
        }
        val opened = try {
            host.open(dac)
        } catch (e: Exception) {
            refused[dac.path] = e.toString()
            lastFailure = e.toString()
            host.log("${dac.name} can't be taken over: $e")
            holds = false
            letGo(dac)
            stream.lose()
            return null
        }
        return Held(dac, opened, turnedDownTo).also { held = it }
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
            return
        }
        if (e.kind == UsbAudioException.DISCONNECTED || host.attached()?.path != h.dac.path) {
            lose()
            drop(h, gone = true)
            holds = false
        } else if (e.kind != UsbAudioException.STALLED || !restart(h)) {
            refused[h.dac.path] = e.toString()
            giveBack("the driver failed")
        }
    }

    /**
     * The phone no longer finishes what is queued for the DAC. Set up again the stream has a new queue: the player builds
     * another output at its position and the DAC stays Stash's, which costs a moment of silence. False when that doesn't
     * work, or keeps happening: then the song is better off with Android.
     */
    private fun restart(h: Held): Boolean {
        val now = nowMs()
        stalledInAll++
        while (h.stalls.isNotEmpty() && now - h.stalls.first() > STALLS_MS) h.stalls.removeFirst()
        if (h.stalls.size >= STALLS) return false
        h.stalls += now
        try {
            h.stream.stop()
        } catch (e: UsbAudioException) {
            host.log("nor could the stream be stopped: $e")
            return false
        }
        h.configured = false
        h.idleSince = h.idleSince ?: now
        playing?.lose()
        playing = null
        return true
    }

    private fun giveBack(why: String) {
        val h = held
        if (h != null) {
            host.log("giving ${h.dac.name} back to Android: $why")
            letGo(h.dac) // before the DAC is dropped: nothing may start in between
            drop(h, gone = false)
        }
        holds = false
    }

    private fun drop(h: Held, gone: Boolean) {
        takeWanted(h)
        runCatching { keep(h) }
        if (h.level >= 0) {
            var heard = if (h.target >= 0) minOf(h.level, h.target) else h.level
            // Pulled out it may well have been too loud: what they had before counts then, if that is quieter.
            if (gone && h.before >= 0) heard = minOf(heard, h.before)
            val db = runCatching { h.stream.levelDb(heard) }.getOrDefault(QUIET_DB)
            synchronized(owedLock) {
                owedDb = db
                left = null
            }
        }
        playing?.lose(gone)
        playing = null
        held = null
        showVolume(null)
        _untouched.value = false
        lastTrace = runCatching { h.stream.close() }.getOrElse { it.toString() }
        returnedAt = nowMs() // Android can only begin now
    }

    /** From here until [finishReturn] is through with it, [dac] is on its way back to Android. */
    private fun letGo(dac: AttachedDac) {
        leaving = dac
        returnedAt = nowMs()
        androidSince = 0L
        lostAt = 0L
        away = true
    }

    /** Has the driver take a DAC nobody has and give it straight back, which makes Android's own driver look at it. */
    private fun rescue(dac: AttachedDac) {
        host.log("Android hasn't got ${dac.name} although it is plugged in: asking it to take it")
        letGo(dac)
        runCatching { host.open(dac).close() }.onFailure { host.log("that did not work: $it") }
        returnedAt = nowMs()
    }

    /**
     * Pauses whoever plays, or waits to: the song would go on over the phone's speaker. [returning] stays true for
     * [PAUSE_MS] more, so that the pause is there before anything can start.
     */
    private fun lose() {
        lossesSoFar.incrementAndGet()
        lostAt = nowMs()
        away = true
        _lost.tryEmit(Unit)
    }

    /** With the DAC on its way: sees whether it has arrived. Then Android's "headphones unplugged" counts again. */
    private fun finishReturn() {
        if (away && !arrived()) return
        away = false
        if (toldOurs) {
            toldOurs = false
            host.dacIsOurs(false)
        }
    }

    private fun arrived(): Boolean {
        val now = nowMs()
        if (lostAt != 0L) return now - lostAt > PAUSE_MS
        if (host.attached()?.path != leaving?.path) {
            host.log("the DAC was unplugged on its way back to Android")
            lose()
            return false
        }
        if (now - returnedAt < SETTLE_MS) return false
        if (!host.androidHasDac()) {
            if (now - returnedAt > RETURN_MS) {
                host.log("Android did not take the DAC back within ${RETURN_MS / 1000} s")
                lose()
            }
            return false
        }
        if (androidSince == 0L) androidSince = now
        settle()
        // Its volume can only be told once its music goes there. It may not: with Bluetooth headphones on, say.
        return owedDb == null || now - androidSince >= ROUTE_MS
    }

    /**
     * Brings Android's own volume for the DAC down to what was heard last, once that is the volume in force: while the DAC
     * is unplugged, or Android's music goes to Bluetooth headphones, it is another one, and while it is muted nobody knows
     * where it stands. So this is asked for whenever outputs come and go, when a mute ends, and before Android plays anything
     * of Stash's. What could not be read or set stays owed: Android's sound service may be starting again right then, and
     * knows no volumes for a moment.
     *
     * While Stash has the DAC, Android's volume may have become the DAC's again: then it is to show the level.
     */
    fun settle() {
        if (holds) return showSoon()
        if (owedDb == null) return
        synchronized(owedLock) {
            val db = owedDb ?: return
            // Looked at before and after: with the music on its way to another output it may have been that one's volume.
            if (!host.androidPlaysToDac()) return
            if (!runCatching { host.noLouderThan(db) }.getOrDefault(false)) return
            if (!host.androidPlaysToDac()) return
            owedDb = null
            left = host.step()
        }
    }

    // ---- diagnostics ---------------------------------------------------------------------------------------

    @Volatile private var lastFormat: String? = null
    @Volatile private var lastStats: UsbAudioStats? = null
    @Volatile private var lastFailure: String? = null
    @Volatile private var lastTrace: String? = null
    @Volatile private var stalledInAll = 0

    /** The driver's lines of the diagnostics bundle: the DAC as it describes itself, no serial number, no address. */
    fun diagnostics(): String = buildString {
        append("Stash's USB driver:     ")
        append(if (!host.available) "not on this phone" else UsbAudioDevice.version() ?: "not in this build")
        append(", kernel ${System.getProperty("os.version")}") // whose USB code the driver's packets go through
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
        if (holds && muted) append(", silent: Android has the media volume muted")
        refused.forEach { (what, why) -> append("\n  refused ${what.substringAfter(':', "the DAC")}: ${why.lineSequence().first()}") }
        lastFormat?.let { append("\n  last format:\n").append(it.prependIndent("    ")) }
        lastStats?.let { append("\n  last numbers: $it") }
        if (stalledInAll > 0) append("\n  stalled: $stalledInAll times")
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

        /** The driver's transfers come back every 2 to 4 ms; this is only the limit for a stalled bus. */
        const val PUMP_WAIT_MS = 10

        /** After a hand-back the kernel's driver sets the DAC up again; Android can't open it before that. */
        const val SETTLE_MS = 600L
        const val RETURN_MS = 4_000L
        const val RETURN_TICK_MS = 20L

        /** How long Android may take to send its music to the DAC once it lists it. */
        const val ROUTE_MS = 1_500L

        /** How long a pause asked of the player may take to arrive. */
        const val PAUSE_MS = 500L

        /** How long the music waits for the answer to Android's question, and how often it is seen to that it can be given. */
        const val ANSWER_MS = 30_000L
        const val LOOK_MS = 250L

        /** From one level to the next, louder. Android repeats a held key every 50 ms, and a step is up to 3 levels. */
        const val LEVEL_UP_MS = 20L

        /** The same on a DAC the listener has no level of yet. */
        const val LEVEL_UP_NEW_MS = 150L

        /** How many levels beyond what is heard "louder" may ask for there, at least; see [turn]. */
        const val REACH = 4

        /** What a volume key is worth where Android's volume isn't the DAC's: as much as one of 15 steps. */
        const val PRESS = 3

        /** How long after the listener's last move Android's volume is made to show the level. Not under their finger. */
        const val SHOW_MS = 700L

        /** How long a level lasts before it is kept. A louder one longer: it may have been a slip. */
        const val KEEP_QUIETER_MS = 1_000L
        const val KEEP_LOUDER_MS = 5_000L

        /** What is taken for the last level when the driver can't say: the driver's own quiet start. */
        const val QUIET_DB = -30.0
        const val INTERNAL = "internal"
        const val UNTOUCHED_AFTER_MS = 300L

        /** A stream that stalled is set up again this many times in [STALLS_MS]. */
        const val STALLS = 3
        const val STALLS_MS = 60_000L
    }
}
