package com.stash.core.media.output.usb

import com.stash.core.data.prefs.DacLevelPreference
import com.stash.core.usbaudio.UsbAudioDevice
import com.stash.core.usbaudio.UsbAudioException
import com.stash.core.usbaudio.UsbAudioOffer
import com.stash.core.usbaudio.UsbAudioStats
import com.stash.core.usbaudio.UsbAudioStream
import java.io.ByteArrayOutputStream

/** A phone with a DAC on it, on a clock of the test's; every pump of the DAC takes [PUMP_MS] of it. */
internal class FakeHost : DacHost {
    @Volatile var now = 1_000L
    var plugged: AttachedDac? = AttachedDac("/dev/bus/usb/001/002", "2972:0047", "JA11")
    var permitted = true
    var declared = listOf(UsbAudioOffer(24, 2, listOf(44_100, 48_000, 96_000)), UsbAudioOffer(16, 2, listOf(44_100, 48_000)))
    var androidLists = true

    /** Android's music goes to Bluetooth headphones, whatever is plugged in. */
    var elsewhere = false

    /** What Android's volume was brought down to, in dB. */
    val capped = mutableListOf<Double>()
    var others = false
    var openFails: Exception? = null

    /** Rate and bits the open DAC has after all not got. */
    val missing = mutableSetOf<Pair<Int, Int>>()
    val opened = mutableListOf<FakeStream>()

    /** Everything that happened, in order. */
    val events = mutableListOf<String>()
    var question: ((Boolean) -> Unit)? = null

    /** Android puts its question up; else it refuses to. */
    var asks = true

    /** The listener can see it: the phone's screen is on and not locked. */
    var screenOn = true

    /** Android's sound service is starting again: it can't say how loud a volume is. */
    var volumeUnknown = false

    /** Run in the middle of a volume being brought down. */
    var meanwhile: () -> Unit = {}

    val dac: FakeStream get() = opened.last()

    /** The scale the levels of the next DAC opened are on. */
    var scale = UsbAudioDevice.SCALE_DAC

    override val available = true
    override fun attached() = plugged
    override fun allowed(dac: AttachedDac) = permitted
    override fun offers(dac: AttachedDac) = declared
    override fun ask(dac: AttachedDac, answered: (yes: Boolean) -> Unit): Boolean {
        events += "ask"
        question = answered
        return asks
    }

    override fun screenInUse() = screenOn

    override fun open(dac: AttachedDac): UsbAudioStream {
        openFails?.let { throw it }
        events += "open"
        androidLists = false
        return FakeStream(this).also { opened += it }
    }

    override fun androidHasDac() = androidLists
    override fun androidPlaysToDac() = androidLists && !elsewhere
    override fun androidPlaysToPhone() = !androidLists && !elsewhere
    override fun noLouderThan(db: Double): Boolean {
        if (muted) return false
        if (volumeUnknown) throw IllegalStateException("no volume yet")
        meanwhile()
        capped += db
        return true
    }

    /** Android's media volume is muted: by a key, or by Do Not Disturb. */
    var muted = false
        private set

    fun mute(on: Boolean) {
        muted = on
        onMuted?.invoke(on)
    }

    /** Android's volume stays where it is, whatever Stash asks of it. */
    var deaf = false

    /** Android's media volume, with as many steps as the DAC has levels unless [sliderTop] says otherwise. */
    var sliderTop = DacVolume.TOP
    var slider = DacVolume.TOP
    override var onVolume: ((VolumeMove) -> Unit)? = null
    override var onMuted: ((Boolean) -> Unit)? = null
    override fun showLevel(level: () -> Int?) {
        val wanted = level() ?: return
        if (!elsewhere && !muted && !deaf && !AndroidVolume.shows(slider, wanted, sliderTop)) slider = AndroidVolume.indexAt(wanted, sliderTop)
    }

    /** The listener puts Android's media volume at [to], with the slider or the keys. */
    fun turn(to: Int) {
        val from = slider
        slider = to.coerceIn(0, sliderTop)
        if (slider != from) onVolume?.invoke(VolumeMove(from, slider, sliderTop, ofDac = !elsewhere))
    }

    override fun turnVolume(louder: Boolean, level: () -> Int?): Boolean {
        if (elsewhere) return false
        if (deaf) return louder
        showLevel(level)
        turn(if (louder) slider + 1 else slider - 1)
        return true
    }

    override fun step() = if (androidPlaysToDac()) VolumeStep(slider, sliderTop) else null

    override var onUnplugged: ((String) -> Unit)? = null

    /** The DAC is pulled out, whoever has it, and Android says so. */
    fun unplug() {
        val path = plugged!!.path
        plugged = null
        androidLists = false
        permitted = false // it ends with the plug-in
        opened.lastOrNull()?.pulled = true
        onUnplugged?.invoke(path)
    }

    /** A DAC is plugged in, under the name the last one had: the phone starts counting again when its port is empty. */
    fun plugIn(path: String = "/dev/bus/usb/001/002") {
        plugged = AttachedDac(path, "2972:0047", "JA11")
        androidLists = true
    }

    override fun othersPlaying() = others
    override var onOurs: ((Boolean) -> Unit)? = null
    override fun dacIsOurs(ours: Boolean) {
        events += if (ours) "ours" else "android's"
        if (ours) onMuted?.invoke(muted)
        onOurs?.invoke(ours)
    }

    override fun log(line: String) = Unit

    companion object {
        const val PUMP_MS = 4L
    }
}

/** A DAC as the driver shows it: a queue of 250 ms, the song's frames counted as they go out, silence otherwise. */
internal class FakeStream(private val host: FakeHost) : UsbAudioStream {
    private var rate = 0
    private var frameSize = 0
    private var capacity = 0
    private val queue = ArrayDeque<Byte>()
    private var framesPlayed = 0L
    private var underruns = 0L

    var format: Pair<Int, Int>? = null
    var playing = false

    /** Volatile, as everything a test on another thread waits for. */
    @Volatile var closed = false
    var pulled = false

    /** The phone no longer finishes what is queued, until the stream is stopped. */
    var stalled = false
    var stops = 0
    var scale = host.scale

    /** What each start was asked for, and each level set since. */
    val starts = mutableListOf<Int>()
    val levels = mutableListOf<Int>()
    val heard = ByteArrayOutputStream()

    private fun check() {
        if (closed) throw UsbAudioException(UsbAudioException.CLOSED, "closed")
        if (pulled) throw UsbAudioException(UsbAudioException.DISCONNECTED, "no such device")
    }

    @Synchronized override fun configure(sampleRate: Int, bits: Int, channels: Int): String {
        check()
        if (sampleRate to bits in host.missing) throw UsbAudioException(UsbAudioException.NO_FORMAT, "no $sampleRate/$bits")
        if (format != sampleRate to bits) framesPlayed = 0
        format = sampleRate to bits
        rate = sampleRate
        frameSize = bits / 8 * channels
        capacity = sampleRate / 4 * frameSize
        queue.clear()
        return "format"
    }

    @Synchronized override fun start(level: Int): Int {
        check()
        starts += level
        playing = true
        return if (level < 0) FIRST_LEVEL else level
    }

    @Synchronized override fun setLevel(level: Int) {
        check()
        levels += level
    }

    override fun levelScale() = scale
    override fun firstLevel() = FIRST_LEVEL

    override fun levelDb(level: Int) = (level - UsbAudioDevice.TOP_LEVEL) * 1.5

    @Synchronized override fun write(data: ByteArray, offset: Int, length: Int): Int {
        if (closed) throw UsbAudioException(UsbAudioException.CLOSED, "closed")
        val taken = minOf(length, capacity - queue.size) / frameSize * frameSize
        for (i in offset until offset + taken) queue += data[i]
        return taken
    }

    override fun endOfStream() = Unit

    @Synchronized override fun pump(waitMs: Int): Boolean {
        host.now += FakeHost.PUMP_MS
        check()
        if (stalled) throw UsbAudioException(UsbAudioException.STALLED, "nothing has come back")
        if (!playing) return false
        val frames = (rate * FakeHost.PUMP_MS / 1000).toInt()
        val got = minOf(frames, queue.size / frameSize)
        repeat(got * frameSize) { heard.write(queue.removeFirst().toInt()) }
        framesPlayed += got
        if (got < frames) underruns++
        return false
    }

    @Synchronized override fun stats() = UsbAudioStats(
        framesPlayed = framesPlayed, silenceFrames = 0, framesInFlight = 0, framesDiscarded = 0, underruns = underruns,
        underrunFrames = 0, lostPackets = 0, transfersCompleted = 0, feedbackReports = 0, feedbackIgnored = 0,
        deviceRateMilliHz = rate * 1000L, packetsOk = 0, packetsFailed = 0, transferErrors = 0, lastErrorStatus = 0,
        lastFeedbackRaw = -1, queuedBytes = queue.size.toLong(), bitPerfect = playing && (levels.lastOrNull() ?: starts.last()) >= 14,
    )

    @Synchronized override fun pause() {
        check()
        playing = false
    }

    @Synchronized override fun resume() {
        check()
        playing = true
    }

    @Synchronized override fun flush(): Long {
        check()
        queue.clear()
        return 0
    }

    @Synchronized override fun stop() {
        check()
        stalled = false
        stops++
        format = null
        playing = false
        queue.clear()
    }

    override fun trace() = ""

    @Synchronized override fun close(): String {
        closed = true
        host.events += "close"
        return "closed"
    }

    companion object {
        const val FIRST_LEVEL = 4
    }
}

internal class FakeLevels(val kept: MutableMap<String, Int> = mutableMapOf()) : DacLevelPreference {
    override suspend fun level(dac: String) = kept[dac]
    override suspend fun setLevel(dac: String, level: Int) {
        kept[dac] = level
    }
}
