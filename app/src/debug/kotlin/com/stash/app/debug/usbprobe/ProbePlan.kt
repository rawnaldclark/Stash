package com.stash.app.debug.usbprobe

import com.stash.core.usbaudio.UsbAudioStats
import java.util.Locale

/** DEBUG BUILDS ONLY. What the probe was asked to do, read from the extras of the intent that started it. */
internal sealed interface ProbeCommand {
    /** Started without a command: the screen shows how to use it and nothing runs. */
    data object Help : ProbeCommand

    data object Describe : ProbeCommand

    data class Tone(val rate: Int, val bits: Int, val seconds: Int) : ProbeCommand

    /** Wait for a DAC, describe it, then a tone at each of [rates] it offers. */
    data class Auto(val rates: List<Int>, val bits: Int, val seconds: Int) : ProbeCommand

    /** The test somebody taps through on their own phone (tools/dactest): see [ProbeGuide]. */
    data object Guided : ProbeCommand

    data object Stop : ProbeCommand

    data class Invalid(val why: String) : ProbeCommand
}

/** One tone of the unattended run: played with [bits], or skipped when [bits] is null. [why] goes to the log. */
internal data class AutoStep(val rate: Int, val bits: Int?, val why: String)

/** One tone of the guided test. A [long] one is there to hear whether the DAC and the phone drift apart. */
internal data class GuidedTone(val rate: Int, val bits: Int, val seconds: Int, val long: Boolean = false)

/** DEBUG BUILDS ONLY. The probe's decisions that need no phone: what was asked, which tones to play, what a log line says. */
internal object ProbePlan {
    const val MIN_RATE = 8_000
    const val MAX_RATE = 768_000

    /** No tone is longer than this, whatever is asked. */
    const val MAX_SECONDS = 15
    const val TONE_SECONDS = 5
    const val AUTO_SECONDS = 8
    const val DEFAULT_RATE = 48_000
    const val DEFAULT_BITS = 16
    val AUTO_RATES = listOf(44_100, 48_000, 96_000)

    /** The system starts the probe with this action when it is the handler of an attached DAC (the attach alias). */
    const val ACTION_ATTACHED = "android.hardware.usb.action.USB_DEVICE_ATTACHED"

    /** The guided test's tones: CD rate first, it is what the test is about; then the others; then CD rate for long. */
    val GUIDED_TONES = listOf(
        GuidedTone(44_100, 16, 6),
        GuidedTone(48_000, 16, 6),
        GuidedTone(96_000, 24, 6),
        GuidedTone(44_100, 16, 30, long = true),
    )

    /** How much louder a tone is played again when its listener heard nothing. */
    const val LOUDER_STEP_DB = 7.0

    /** The next level up from [levelDbfs] for somebody who heard nothing at it; null at the loudest the probe goes. */
    fun louder(levelDbfs: Double): Double? =
        (levelDbfs + LOUDER_STEP_DB).takeIf { it <= ProbeTone.LOUDEST_DBFS + 1e-9 }

    private val BIT_DEPTHS = listOf(16, 24, 32)

    /**
     * Reads a command. [extras] are the intent's extras as text (`--es`, `--ei` and `--ez` all arrive the same way):
     * `cmd` (describe, tone, auto, stop), `auto` (true = `cmd auto`), `rate`, `bits`, `seconds`, `rates` (a comma list,
     * for auto).
     */
    fun parse(action: String?, extras: Map<String, String>): ProbeCommand {
        val cmd = extras["cmd"]?.trim()?.lowercase(Locale.ROOT)
        val auto = extras["auto"]?.trim()?.lowercase(Locale.ROOT) in setOf("true", "1", "yes")
        if (cmd == "stop") return ProbeCommand.Stop
        fun number(name: String): Int? = extras[name]?.trim()?.let { it.toIntOrNull() ?: BAD }
        val bits = number("bits") ?: DEFAULT_BITS
        if (bits !in BIT_DEPTHS) return ProbeCommand.Invalid("bits must be 16, 24 or 32, not ${extras["bits"]}")
        val askedSeconds = number("seconds")
        if (askedSeconds == BAD) return ProbeCommand.Invalid("seconds is not a number: ${extras["seconds"]}")
        return when {
            cmd == "describe" -> ProbeCommand.Describe
            cmd == "tone" -> {
                val rate = number("rate") ?: DEFAULT_RATE
                if (rate !in MIN_RATE..MAX_RATE) return ProbeCommand.Invalid("rate must be $MIN_RATE to $MAX_RATE Hz, not ${extras["rate"]}")
                ProbeCommand.Tone(rate, bits, seconds(askedSeconds, TONE_SECONDS))
            }
            cmd == "auto" || (cmd == null && (auto || action == ACTION_ATTACHED)) -> {
                val rates = extras["rates"]?.let { text ->
                    val parsed = text.split(',').map { it.trim() }.filter { it.isNotEmpty() }.map { it.toIntOrNull() }
                    if (parsed.isEmpty() || parsed.any { it == null || it !in MIN_RATE..MAX_RATE }) {
                        return ProbeCommand.Invalid("rates must be a comma list of $MIN_RATE to $MAX_RATE Hz, not $text")
                    }
                    parsed.filterNotNull().distinct()
                } ?: AUTO_RATES
                ProbeCommand.Auto(rates, bits, seconds(askedSeconds, AUTO_SECONDS))
            }
            cmd == null -> ProbeCommand.Help
            else -> ProbeCommand.Invalid("unknown cmd: $cmd (describe, tone, auto, stop)")
        }
    }

    private const val BAD = Int.MIN_VALUE

    /** How long a tone plays: what was asked, at least 1 second and never more than [MAX_SECONDS]. */
    fun seconds(asked: Int?, default: Int): Int = (asked ?: default).coerceIn(1, MAX_SECONDS)

    /** True when one of a device's interfaces (class, subclass) is USB audio streaming: class 1, subclass 2. */
    fun hasAudioStreaming(interfaces: List<Pair<Int, Int>>): Boolean = interfaces.any { it.first == 1 && it.second == 2 }

    private val FORMAT_LINE = Regex("""^\s+(\d+) Hz (\d+)-bit: (.*)$""")

    /**
     * Reads the table "which setting carries which stereo format" of the driver's description (`report::describe` in
     * core/usbaudio/jni): for every rate it has a line for, the bit depths a setting carries. A rate with an empty
     * set is one the DAC refuses. Null when the description has no such table (then nothing is known).
     */
    fun carried(report: String): Map<Int, Set<Int>>? {
        val lines = report.lines()
        val start = lines.indexOfFirst { it.startsWith("== which setting carries which stereo format") }
        if (start < 0) return null
        val table = LinkedHashMap<Int, MutableSet<Int>>()
        for (line in lines.drop(start + 1)) {
            if (line.startsWith("==")) break
            val match = FORMAT_LINE.matchEntire(line) ?: continue
            val rate = match.groupValues[1].toIntOrNull() ?: continue
            val bits = match.groupValues[2].toIntOrNull() ?: continue
            val set = table.getOrPut(rate) { LinkedHashSet() }
            if (!match.groupValues[3].startsWith("NO SETTING")) set += bits
        }
        return table
    }

    /**
     * The tones of the unattended run, in order: one for each of [rates], at [preferredBits] when the DAC carries
     * that, else at the narrowest depth it does carry; a rate the DAC does not list or carries in no setting is
     * skipped, with the reason. When the description has no table every rate is tried and the driver decides.
     */
    fun auto(report: String, rates: List<Int> = AUTO_RATES, preferredBits: Int = DEFAULT_BITS): List<AutoStep> {
        val table = carried(report)
        return rates.map { rate ->
            val depths = table?.get(rate)
            when {
                table == null -> AutoStep(rate, preferredBits, "the description has no format table: trying $rate Hz anyway")
                depths == null -> AutoStep(rate, null, "the DAC does not list $rate Hz")
                depths.isEmpty() -> AutoStep(rate, null, "the DAC has no setting that carries $rate Hz stereo (the reasons are in the description)")
                preferredBits in depths -> AutoStep(rate, preferredBits, "the DAC carries $rate Hz $preferredBits-bit")
                else -> {
                    val bits = depths.min()
                    AutoStep(rate, bits, "the DAC does not carry $rate Hz $preferredBits-bit: using $bits-bit")
                }
            }
        }
    }

    /**
     * How a tone of the guided test is played on the DAC of [report]. The long one goes to 48 kHz when the DAC lacks its
     * rate: what it is there for (hearing drift) can be heard at any rate.
     */
    fun guidedStep(report: String, tone: GuidedTone): AutoStep {
        val steps = auto(report, if (tone.long) listOf(tone.rate, DEFAULT_RATE) else listOf(tone.rate), tone.bits)
        return steps.firstOrNull { it.bits != null } ?: steps.first()
    }

    /** One line of numbers for the log, once a second while a tone plays. */
    fun statsLine(seconds: Int, stats: UsbAudioStats): String {
        val rate = stats.deviceRateHz?.let { String.format(Locale.ROOT, "%.3f Hz", it) } ?: "none"
        val feedback = if (stats.lastFeedbackRaw < 0) "none" else String.format(Locale.ROOT, "0x%08x", stats.lastFeedbackRaw)
        return "stats t=${seconds}s frames=${stats.framesPlayed} silence=${stats.silenceFrames} " +
            "packets ok=${stats.packetsOk} failed=${stats.packetsFailed} lost=${stats.lostPackets} " +
            "transfer_errors=${stats.transferErrors} last_error=${stats.lastErrorStatus} " +
            "underruns=${stats.underruns} (${stats.underrunFrames} frames) " +
            "dac_rate=$rate feedback reports=${stats.feedbackReports} ignored=${stats.feedbackIgnored} last=$feedback " +
            "queued=${stats.queuedBytes}B bit_perfect=${if (stats.bitPerfect) "yes" else "no"}"
    }

    private val RELEASE_LINE = Regex("""release interface (\d+).* -> (.*)$""")
    private val CONNECT_LINE = Regex("""interface (\d+): CONNECT (.*); now (.*)$""")

    /**
     * What the driver's closing log says about handing the DAC back, in one line: how many interfaces were released,
     * and which kernel driver each has afterwards (the driver asks the kernel, USBDEVFS_GETDRIVER). "CONFIRMED" only
     * when an interface reports a kernel driver again.
     */
    fun handBack(closeLog: String): String {
        var released = 0
        var failed = 0
        val drivers = ArrayList<String>()
        var confirmed = false
        for (line in closeLog.lines()) {
            RELEASE_LINE.find(line)?.let { if (it.groupValues[2].trim() == "ok") released += 1 else failed += 1 }
            CONNECT_LINE.find(line)?.let {
                val now = it.groupValues[3].trim()
                drivers += "interface ${it.groupValues[1]}: $now"
                if (now.startsWith("driver \"") && !now.startsWith("driver \"usbfs\"")) confirmed = true
            }
        }
        if (released + failed == 0) return "hand-back: the closing log names no released interface (was the DAC unplugged?)"
        val verdict = when {
            confirmed -> "CONFIRMED: the kernel's driver holds the DAC again"
            drivers.isEmpty() -> "NOT CONFIRMED: the kernel was not asked, or did not say, which driver holds the DAC now"
            else -> "NOT CONFIRMED: no interface reports a kernel driver"
        }
        return "hand-back: released $released of ${released + failed} interfaces" +
            (if (drivers.isEmpty()) "" else "; " + drivers.joinToString(", ")) + ". $verdict"
    }

    /** 44100 -> "44.1 kHz", 48000 -> "48 kHz". */
    fun khz(rate: Int): String =
        (if (rate % 1000 == 0) "${rate / 1000}" else String.format(Locale.ROOT, "%.1f", rate / 1000.0)) + " kHz"

    /**
     * One mode Android offers for a USB output, in words. [encoding] is an `AudioFormat.ENCODING_*` value and
     * [behavior] an `AudioMixerAttributes.MIXER_BEHAVIOR_*` one.
     */
    fun mixerMode(rate: Int, encoding: Int, channelMask: Int, channelIndexMask: Int, behavior: Int): String {
        val format = when (encoding) {
            2 -> "16-bit"
            4 -> "32-bit float"
            21 -> "24-bit"
            22 -> "32-bit"
            else -> "encoding $encoding"
        }
        val channels = if (channelMask != 0) "channels 0x%x".format(Locale.ROOT, channelMask) else "channel index 0x%x".format(Locale.ROOT, channelIndexMask)
        val how = when (behavior) {
            0 -> "shared"
            1 -> "BIT-PERFECT"
            else -> "behavior $behavior"
        }
        return "$rate Hz $format $channels $how"
    }

    /** Bytes as lines of hexadecimal, 32 to a line, each with its offset. */
    fun hexLines(bytes: ByteArray): List<String> = bytes.toList().chunked(32).mapIndexed { index, chunk ->
        String.format(Locale.ROOT, "%04x: ", index * 32) + chunk.joinToString(" ") { String.format(Locale.ROOT, "%02x", it.toInt() and 0xff) }
    }
}
