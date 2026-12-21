package com.stash.app.debug.usbprobe

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbManager
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import androidx.core.content.ContextCompat
import com.stash.core.usbaudio.UsbAudioDevice
import com.stash.core.usbaudio.UsbAudioException
import com.stash.core.usbaudio.UsbAudioPump
import java.io.File
import java.io.FileWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * DEBUG BUILDS ONLY (app/src/debug). The hardware probe for Stash's own USB audio driver (`:core:usbaudio`): it runs
 * the driver against a real DAC and writes down everything that happened, to logcat (tag `UsbProbe`), to a file
 * under `getExternalFilesDir(null)/usb-probe/` and to [UsbProbeActivity]'s screen. `core/usbaudio/README.md` has
 * the adb lines.
 *
 * One command runs at a time, on one thread of its own. `stop`, closing the screen, and the screen going out of
 * sight (another app, the display off) end it; however a run ends (done, refused, unplugged, permission denied,
 * stopped), the driver is closed, which releases the DAC and asks the kernel's driver back, and the connection is
 * closed.
 *
 * HEARING SAFETY: somebody may have headphones on. A tone only ever starts through the driver's first-start rule
 * (`UsbAudioDevice.startFirst`: the DAC's own volume at -40 dB or lower, else software gain at -30 dB, fading in),
 * the tone itself is at -20 dBFS ([ProbeTone]), and nothing here sets or raises a volume. When the driver refuses a
 * start, the reason is logged and nothing is played.
 */
internal object UsbProbe {
    const val TAG = "UsbProbe"
    private const val ACTION_PERMISSION = "com.stash.app.debug.usbprobe.USB_PERMISSION"

    /** How long a grant made without a dialog (the attach handler, the shell helper) is waited for before asking. */
    private const val PRE_GRANT_WAIT_MS = 4_000L

    /** How long an answer to the system's dialog is waited for. Nobody may be there to tap it. */
    private const val PERMISSION_WAIT_MS = 300_000L

    /** How long the guided test waits for somebody to say what they heard. */
    private const val ANSWER_WAIT_MS = 300_000L

    private val USB_TYPES = setOf(AudioDeviceInfo.TYPE_USB_DEVICE, AudioDeviceInfo.TYPE_USB_HEADSET, AudioDeviceInfo.TYPE_USB_ACCESSORY)

    /** How long a DAC is left alone after it appears, so that Android finishes setting it up first. */
    private const val SETTLE_MS = 2_000L

    private const val BACKLOG_LINES = 3_000

    /** How long the probe's screen may be out of sight before a run is ended. */
    private const val HIDDEN_GRACE_MS = 3_000L

    private val worker = Executors.newSingleThreadExecutor { Thread(it, "UsbProbe") }
    private val running = AtomicReference<String?>(null)

    /** Why the run in progress must end, when it must. */
    @Volatile private var cancel: String? = null

    /** The answer of the system's permission dialog: the device's name and whether it was granted. */
    private val permissionAnswer = AtomicReference<Pair<String?, Boolean>?>(null)
    private var receiverRegistered = false

    private val screens = CopyOnWriteArraySet<(String) -> Unit>()
    private val backlog = ArrayDeque<String>()

    private val main = Handler(Looper.getMainLooper())
    private val screensInSight = AtomicInteger(0)
    private val endWhenHidden = Runnable {
        if (screensInSight.get() <= 0 && running.get() != null) {
            // Android may freeze an app nobody sees, in the middle of a tone and with the DAC taken: end the run
            // and release the DAC instead.
            stop("the probe's screen is no longer showing")
        }
    }

    /** The probe's screen came into sight ([UsbProbeActivity.onStart]). */
    fun screenInSight() {
        screensInSight.incrementAndGet()
        main.removeCallbacks(endWhenHidden)
    }

    /** The probe's screen went out of sight ([UsbProbeActivity.onStop]): a run ends unless it is back in a moment. */
    fun screenOutOfSight() {
        if (screensInSight.decrementAndGet() <= 0) main.postDelayed(endWhenHidden, HIDDEN_GRACE_MS)
    }

    /** Shows every line from now on; returns the lines so far. */
    fun addScreen(screen: (String) -> Unit): List<String> {
        screens += screen
        return synchronized(backlog) { backlog.toList() }
    }

    fun removeScreen(screen: (String) -> Unit) {
        screens -= screen
    }

    /** A line for logcat and the screen (and, during a run, the file: see [Run.log]). */
    fun say(line: String) {
        // Logcat cuts an entry at about 4000 bytes: longer lines go in pieces.
        line.chunked(900).forEach { Log.i(TAG, it) }
        synchronized(backlog) {
            backlog.addLast(line)
            while (backlog.size > BACKLOG_LINES) backlog.removeFirst()
        }
        screens.forEach { it(line) }
    }

    /** Ends the run in progress, if there is one. */
    fun stop(reason: String) {
        if (running.get() == null) {
            say("stop: nothing is running")
        } else {
            say("stop: $reason")
            cancel = reason
        }
    }

    /** Runs [command], unless one is running already. Returns at once. */
    fun submit(context: Context, command: ProbeCommand) {
        val name = when (command) {
            is ProbeCommand.Describe -> "describe"
            is ProbeCommand.Tone -> "tone"
            is ProbeCommand.Auto -> "auto"
            is ProbeCommand.Guided -> "guided"
            is ProbeCommand.Stop -> return stop("cmd stop")
            is ProbeCommand.Invalid -> return say("not run: ${command.why}")
            is ProbeCommand.Help -> return
        }
        if (!running.compareAndSet(null, name)) {
            say("not run: $name was asked for while ${running.get()} is running (send cmd stop first)")
            return
        }
        cancel = null
        val app = context.applicationContext
        registerReceiver(app)
        worker.execute {
            val run = Run(app, name)
            try {
                run.header(command)
                when (command) {
                    is ProbeCommand.Describe -> run.describe()
                    is ProbeCommand.Tone -> run.tone(command)
                    is ProbeCommand.Auto -> run.auto(command)
                    is ProbeCommand.Guided -> run.guided()
                }
            } catch (e: Throwable) {
                // Nothing here may take the app down: a probe that crashes tells nobody anything.
                run.log("the probe FAILED with ${e.javaClass.name}: ${e.message}")
                Log.e(TAG, "probe failure", e)
                run.failed()
            } finally {
                run.log("== $name ended ==")
                run.closeFile()
                running.set(null)
                if (command is ProbeCommand.Guided) ProbeGuide.show(run.outcome())
            }
        }
    }

    @Synchronized
    private fun registerReceiver(app: Context) {
        if (receiverRegistered) return
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                val granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
                val device: UsbDevice? = if (Build.VERSION.SDK_INT >= 33) {
                    intent.getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(UsbManager.EXTRA_DEVICE)
                }
                permissionAnswer.set(device?.deviceName to granted)
            }
        }
        // Not exported: the answer comes as this app's own PendingIntent, sent by the system.
        ContextCompat.registerReceiver(app, receiver, IntentFilter(ACTION_PERMISSION), ContextCompat.RECEIVER_NOT_EXPORTED)
        receiverRegistered = true
    }

    private enum class ToneEnd { PLAYED, REFUSED, FAILED, GONE, STOPPED }

    /** One command from start to end, with its file. */
    private class Run(private val app: Context, private val name: String) {
        private val usb = app.getSystemService(Context.USB_SERVICE) as UsbManager
        private val audio = app.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        private val clock = SimpleDateFormat("HH:mm:ss.SSS", Locale.ROOT)
        private var writer: FileWriter? = null
        private var file: File? = null

        init {
            val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.ROOT).format(Date())
            for (dir in listOfNotNull(app.getExternalFilesDir(null), app.filesDir)) {
                try {
                    val folder = File(dir, "usb-probe").apply { mkdirs() }
                    val target = File(folder, "usb-probe-$stamp-$name.txt")
                    writer = FileWriter(target, true)
                    file = target
                    break
                } catch (e: Exception) {
                    say("no log file in $dir: ${e.message}")
                }
            }
        }

        /** A line (or several) to logcat, the screen and the file. The file is flushed line by line: a run may end with an unplug or worse. */
        fun log(text: String) {
            for (line in text.lines()) {
                say(line)
                try {
                    writer?.apply {
                        write("${clock.format(Date())} $line\n")
                        flush()
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "the log file cannot be written: ${e.message}")
                    writer = null
                }
            }
        }

        fun closeFile() {
            try {
                writer?.close()
            } catch (_: Exception) {
            }
            writer = null
        }

        fun header(command: ProbeCommand) {
            log("== USB probe: $command ==")
            log("file: ${file?.absolutePath ?: "none"}")
            log(
                "phone: ${Build.MANUFACTURER} ${Build.MODEL} (${Build.DEVICE}), Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT}), " +
                    "hardware ${Build.HARDWARE}" + (if (Build.VERSION.SDK_INT >= 31) ", SoC ${Build.SOC_MANUFACTURER} ${Build.SOC_MODEL}" else "") +
                    ", kernel ${System.getProperty("os.version")}, ABIs ${Build.SUPPORTED_ABIS.joinToString("/")}",
            )
            log("driver: ${UsbAudioDevice.version() ?: "NOT IN THIS BUILD (built with -Pstash.usbaudio=skip, or no library for this ABI)"}")
            log("safety: a tone is ${ProbeTone.LEVEL_DBFS} dBFS and only starts through the driver's first-start rule; the probe raises no volume of the DAC")
        }

        // ---- the commands ----------------------------------------------------------------------------------

        private val findings = ArrayList<String>()
        private var trouble: String? = null
        private var notStarted = false

        fun failed() {
            trouble = "The test itself ran into an error. The report says which."
        }

        /** How the guided test ended, for its last screen. */
        fun outcome(): GuideStage.Done {
            // A test the listener stopped has no trouble to report; what it found up to there still counts.
            return GuideStage.Done(findings.toList(), trouble, stopped = cancel != null, notStarted, report = file)
        }

        /**
         * The test somebody taps through: what Android offers for the DAC, then the DAC as the driver reads it, then
         * tones, each followed by the question what was heard. The answers go in the log with everything else.
         */
        fun guided() {
            ProbeGuide.show(GuideStage.Working("Looking for your DAC"))
            val device = attachedDac()
            if (device == null) {
                trouble = "No USB DAC was found. Plug it in and try again."
                notStarted = true
                return
            }
            offered()?.let { findings += it }
            if (!usb.hasPermission(device)) ProbeGuide.show(GuideStage.Working("Tap OK when Android asks about the DAC"))
            if (!permission(device, unattended = false)) {
                trouble = "Android did not give this app access to the DAC, so nothing was played."
                notStarted = true
                return
            }
            ProbeGuide.show(GuideStage.Working("Reading the DAC"))
            var opened = false
            session(device) { dac ->
                opened = true
                val report = description(dac)
                var level = ProbeTone.LEVEL_DBFS
                for (planned in ProbePlan.GUIDED_TONES) {
                    if (cancel != null) break
                    val step = ProbePlan.guidedStep(report, planned)
                    val tone = planned.copy(rate = step.rate)
                    val name = ProbePlan.khz(tone.rate) + if (tone.long) ", long tone" else ""
                    if (step.bits == null) {
                        log("guided: SKIPPING $name: ${step.why}")
                        if (!tone.long) findings += "Stash's driver, $name: this DAC does not have it"
                        continue
                    }
                    var heard: GuideAnswer? = null
                    while (heard == null) {
                        ProbeGuide.show(GuideStage.Playing(tone, step.bits))
                        val end = play(dac, tone.rate, step.bits, tone.seconds, level)
                        if (cancel != null) break
                        if (end != ToneEnd.PLAYED) {
                            findings += "Stash's driver, $name: did not play"
                            break
                        }
                        val answer = ask(tone) ?: break
                        log("guided: $name at $level dBFS: the listener says: ${answer.words}")
                        val next = if (answer == GuideAnswer.NOTHING) ProbePlan.louder(level) else null
                        if (next != null) level = next else heard = answer
                    }
                    if (heard != null) findings += "Stash's driver, $name: ${heard.words}"
                    if (!attached(device)) {
                        trouble = "The DAC was unplugged before the test was over."
                        break
                    }
                }
                ProbeGuide.show(GuideStage.Working("Giving the DAC back to Android"))
            }
            if (!opened && cancel == null) trouble = "Stash's driver could not take over the DAC. The report says why."
        }

        /** Shows the question and waits for its answer. Null when the test is stopped or nobody answers. */
        private fun ask(tone: GuidedTone): GuideAnswer? {
            ProbeGuide.ask(tone)
            val deadline = SystemClock.elapsedRealtime() + ANSWER_WAIT_MS
            while (SystemClock.elapsedRealtime() < deadline) {
                ProbeGuide.takeAnswer()?.let { return it }
                if (!pause(50)) return null
            }
            stop("nobody answered for ${ANSWER_WAIT_MS / 1000} s")
            return null
        }

        /** Android's own list for the USB output (Android 14 and later): logged in full, and in a line for the screen. */
        private fun offered(): String? {
            if (Build.VERSION.SDK_INT < 34) {
                log("Android's list for the DAC: only Android 14 and later has one")
                return null
            }
            return try {
                val output = audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS).firstOrNull { it.type in USB_TYPES }
                if (output == null) {
                    log("Android's list for the DAC: Android has no USB output")
                    return "Android has no sound output for this DAC"
                }
                val all = audio.getSupportedMixerAttributes(output)
                val modes = all.map {
                    ProbePlan.mixerMode(it.format.sampleRate, it.format.encoding, it.format.channelMask, it.format.channelIndexMask, it.mixerBehavior)
                }.distinct()
                log("Android's list for the DAC: ${modes.size} mode(s) (${all.size} entries, repeats left out):")
                modes.forEach { log("  $it") }
                output.audioProfiles.forEach {
                    log("  profile: encoding ${it.format} rates ${it.sampleRates.joinToString("/")} channel masks ${it.channelMasks.joinToString("/")} index masks ${it.channelIndexMasks.joinToString("/")}")
                }
                val rates = all.map { it.format.sampleRate }.distinct().sorted()
                if (rates.isEmpty()) "Android offers no choice of sample rate for this DAC"
                else "Android offers: " + rates.joinToString(", ") { ProbePlan.khz(it) }
            } catch (e: RuntimeException) {
                log("Android's list for the DAC: cannot be asked: $e")
                null
            }
        }

        fun describe() {
            val device = attachedDac() ?: return
            if (!permission(device, unattended = false)) return
            session(device) { dac -> description(dac) }
        }

        fun tone(command: ProbeCommand.Tone) {
            val device = attachedDac() ?: return
            if (!permission(device, unattended = false)) return
            session(device) { dac -> play(dac, command.rate, command.bits, command.seconds) }
        }

        /**
         * The unattended run: wait for a DAC, describe it, play a tone at each rate it offers, hand it back, and
         * check that it can be taken again. Then wait for the DAC to be unplugged and plugged in again, and repeat,
         * until stopped.
         */
        fun auto(command: ProbeCommand.Auto) {
            var round = 0
            var previous: String? = null
            while (cancel == null) {
                round += 1
                val device = awaitDac(previous) ?: break
                previous = device.deviceName
                log("auto: round $round on ${device.deviceName}; leaving the DAC to Android for ${SETTLE_MS} ms first")
                if (!pause(SETTLE_MS)) break
                if (!attached(device)) {
                    log("auto: the DAC left again before anything was done")
                    continue
                }
                if (!permission(device, unattended = true)) {
                    log("auto: round $round ended without the USB permission; unplug the DAC and plug it in again to try again")
                    continue
                }
                var took = false
                session(device) { dac ->
                    took = true
                    val report = description(dac)
                    for (step in ProbePlan.auto(report, command.rates, command.bits)) {
                        if (cancel != null) break
                        if (step.bits == null) {
                            log("auto: SKIPPING ${step.rate} Hz: ${step.why}")
                            continue
                        }
                        log("auto: ${step.why}")
                        if (play(dac, step.rate, step.bits, command.seconds) == ToneEnd.GONE) {
                            log("auto: the DAC is gone; no more tones in this round")
                            break
                        }
                        if (!pause(700)) break
                    }
                }
                if (took && cancel == null) reopenCheck(device)
                log("auto: round $round done" + (file?.let { " (${it.name})" } ?: ""))
            }
            cancel?.let { log("auto: ended: $it") }
        }

        // ---- finding the DAC and the right to use it -----------------------------------------------------------

        private fun devices(): List<UsbDevice> = try {
            usb.deviceList.values.sortedBy { it.deviceName }
        } catch (e: RuntimeException) {
            log("the USB device list cannot be read: $e")
            emptyList()
        }

        private fun isDac(device: UsbDevice): Boolean =
            ProbePlan.hasAudioStreaming((0 until device.interfaceCount).map { device.getInterface(it).let { i -> i.interfaceClass to i.interfaceSubclass } })

        private fun attached(device: UsbDevice): Boolean = devices().any { it.deviceName == device.deviceName }

        private fun logDevice(device: UsbDevice) {
            log(
                String.format(
                    Locale.ROOT,
                    "usb device %s: %04x:%04x class %02x/%02x/%02x \"%s\" \"%s\" version %s, %d configuration(s)",
                    device.deviceName, device.vendorId, device.productId, device.deviceClass, device.deviceSubclass,
                    device.deviceProtocol, device.manufacturerName, device.productName, device.version, device.configurationCount,
                ),
            )
            val interfaces = (0 until device.interfaceCount).map { device.getInterface(it) }
            log(
                "  interfaces (number.alt class/subclass/protocol endpoints): " + interfaces.joinToString(" ") {
                    String.format(Locale.ROOT, "%d.%d %02x/%02x/%02x %d", it.id, it.alternateSetting, it.interfaceClass, it.interfaceSubclass, it.interfaceProtocol, it.endpointCount)
                },
            )
        }

        /** The attached DAC, for a command that expects one to be there. */
        private fun attachedDac(): UsbDevice? {
            val all = devices()
            all.forEach { logDevice(it) }
            val dacs = all.filter { isDac(it) }
            if (dacs.isEmpty()) {
                log("no USB device with an audio streaming interface is attached (${all.size} USB device(s) in all): nothing to do")
                return null
            }
            if (dacs.size > 1) log("${dacs.size} USB audio devices are attached: using the first, ${dacs[0].deviceName}")
            return dacs[0]
        }

        /**
         * Waits for a DAC to be attached. After a round, [previous] names the DAC that round ran on: it must leave
         * first (Android gives a device that is plugged in again a new name). Null when stopped.
         */
        private fun awaitDac(previous: String?): UsbDevice? {
            var mustLeave = previous != null
            log(
                if (mustLeave) "auto: waiting for the DAC to be unplugged and plugged in again (cmd stop ends the probe)"
                else "auto: waiting for a USB audio device (plug the DAC in; one that is attached already is used)",
            )
            var waited = 0L
            while (cancel == null) {
                val dac = devices().firstOrNull { isDac(it) }
                if (dac == null) {
                    if (mustLeave) log("auto: the DAC was unplugged")
                    mustLeave = false
                } else if (!mustLeave || dac.deviceName != previous) {
                    logDevice(dac)
                    return dac
                }
                if (!pause(500)) break
                waited += 500
                if (waited % 60_000L == 0L) log("auto: still waiting (${waited / 60_000} min)")
            }
            return null
        }

        /**
         * True when this app may open [device]. A grant that is already there (or arrives without a dialog, see
         * core/usbaudio/README.md) is used; otherwise the system's dialog is asked for and its answer waited for.
         */
        private fun permission(device: UsbDevice, unattended: Boolean): Boolean {
            if (usb.hasPermission(device)) {
                log("permission: already granted for ${device.deviceName}")
                return true
            }
            if (unattended) {
                // The attach handler and the shell helper grant just after the device appears: give them a moment
                // before a dialog is put up that nobody may be there to answer.
                val deadline = SystemClock.elapsedRealtime() + PRE_GRANT_WAIT_MS
                while (SystemClock.elapsedRealtime() < deadline) {
                    if (!pause(250)) return false
                    if (usb.hasPermission(device)) {
                        log("permission: granted without a dialog (pre-granted)")
                        return true
                    }
                }
            }
            permissionAnswer.set(null)
            try {
                val flags = PendingIntent.FLAG_UPDATE_CURRENT or (if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0)
                // Mutable, because the system adds the device and the answer; with the package named, so that it is
                // not an implicit intent.
                val answer = PendingIntent.getBroadcast(app, 0, Intent(ACTION_PERMISSION).setPackage(app.packageName), flags)
                usb.requestPermission(device, answer)
            } catch (e: RuntimeException) {
                log("permission: the request FAILED: $e")
                return false
            }
            log("permission: not granted yet; the system's dialog was asked for. Waiting up to ${PERMISSION_WAIT_MS / 1000} s for an answer or for a grant from outside")
            val deadline = SystemClock.elapsedRealtime() + PERMISSION_WAIT_MS
            while (SystemClock.elapsedRealtime() < deadline) {
                val answered = permissionAnswer.getAndSet(null)
                if (answered != null && (answered.first == null || answered.first == device.deviceName)) {
                    if (!answered.second) {
                        log("permission: DENIED in the system's dialog. Nothing was opened")
                        return false
                    }
                    if (usb.hasPermission(device)) {
                        log("permission: granted in the system's dialog")
                        return true
                    }
                    log("permission: the dialog said granted, but the system still refuses (a DAC with a microphone is refused while the phone's microphone privacy switch is on)")
                    return false
                }
                if (usb.hasPermission(device)) {
                    log("permission: granted from outside the dialog")
                    return true
                }
                if (!attached(device)) {
                    log("permission: the DAC was unplugged while the permission was waited for")
                    return false
                }
                if (!pause(250)) {
                    log("permission: stopped while waiting")
                    return false
                }
            }
            log("permission: NO ANSWER in ${PERMISSION_WAIT_MS / 1000} s. Nothing was opened")
            return false
        }

        // ---- the DAC, taken and handed back ----------------------------------------------------------------------

        /**
         * Opens [device], hands it to the driver and runs [body]; then, whatever happened, closes the driver (which
         * releases the DAC and asks the kernel's driver back) and the connection, and logs how that went.
         */
        private fun session(device: UsbDevice, body: (UsbAudioDevice) -> Unit) {
            androidAudio("before the DAC is taken")
            val connection: UsbDeviceConnection? = try {
                usb.openDevice(device)
            } catch (e: RuntimeException) {
                log("open: UsbManager.openDevice FAILED: $e")
                null
            }
            if (connection == null) {
                log("open: Android gave no connection to ${device.deviceName} (no permission, or the device left)")
                return
            }
            try {
                val raw = connection.rawDescriptors
                if (raw == null) {
                    log("open: the connection has no raw descriptors")
                    return
                }
                log("open: file descriptor ${connection.fileDescriptor}, ${raw.size} bytes of descriptors:")
                ProbePlan.hexLines(raw).forEach { log("  raw $it") }
                val dac = try {
                    UsbAudioDevice.open(connection.fileDescriptor, raw)
                } catch (e: UsbAudioException) {
                    log("open: the driver could NOT take the DAC (${e.kind}): ${e.message}")
                    return
                }
                try {
                    log("open: the driver has the DAC. What it did (claims with the kernel's answer):")
                    traced(dac)
                    body(dac)
                } catch (e: UsbAudioException) {
                    log("FAILED (${e.kind}): ${e.message}")
                } finally {
                    val closing = try {
                        dac.close()
                    } catch (e: UsbAudioException) {
                        "close FAILED (${e.kind}): ${e.message}"
                    }
                    log("close: the driver's log of releasing the DAC:")
                    closing.lines().filter { it.isNotBlank() }.forEach { log("  $it") }
                    log(ProbePlan.handBack(closing))
                }
            } finally {
                connection.close()
                log("close: the connection is closed" + if (attached(device)) "" else " (the DAC is no longer attached)")
                pause(1_500, evenWhenStopped = true)
                androidAudio("after the connection was closed")
            }
        }

        private fun traced(dac: UsbAudioDevice) {
            try {
                dac.trace().lines().filter { it.isNotBlank() }.forEach { log("  $it") }
            } catch (e: UsbAudioException) {
                log("  no trace (${e.kind}): ${e.message}")
            }
        }

        private fun description(dac: UsbAudioDevice): String {
            log("describe: the DAC as the driver reads it")
            val report = dac.describe()
            log(report.trimEnd())
            log("describe: what was asked of the DAC for it:")
            traced(dac)
            return report
        }

        /** After a hand-back: can the DAC be taken a second time? Opens and closes, plays nothing. */
        private fun reopenCheck(device: UsbDevice) {
            log("reopen check: taking the DAC once more after the hand-back (nothing is played)")
            if (!pause(2_000)) return
            if (!attached(device)) {
                log("reopen check: the DAC is no longer attached")
                return
            }
            if (!usb.hasPermission(device)) {
                log("reopen check: the USB permission is gone after the hand-back")
                return
            }
            session(device) { log("reopen check: the driver took the DAC again") }
        }

        // ---- the tone --------------------------------------------------------------------------------------------

        private fun play(dac: UsbAudioDevice, rate: Int, bits: Int, seconds: Int, levelDbfs: Double = ProbeTone.LEVEL_DBFS): ToneEnd {
            log("tone: $rate Hz, $bits-bit, 2 channels, $seconds s of 1 kHz at $levelDbfs dBFS")
            try {
                log(dac.configure(rate, bits, 2))
            } catch (e: UsbAudioException) {
                log("tone: the DAC was NOT configured (${e.kind}): ${e.message}")
                traced(dac)
                return if (e.kind == UsbAudioException.DISCONNECTED) ToneEnd.GONE else ToneEnd.REFUSED
            }
            traced(dac)
            try {
                val started = dac.startFirst()
                log("tone: $started")
                if (started.contains("the DAC's own volume")) {
                    log("tone: the DAC's volume control stays where the start put it until the DAC is handed back; then the driver puts it back where it was found")
                }
            } catch (e: UsbAudioException) {
                log("tone: the start was REFUSED (${e.kind}): ${e.message}")
                log("tone: nothing was played")
                traced(dac)
                stopStream(dac)
                return if (e.kind == UsbAudioException.DISCONNECTED) ToneEnd.GONE else ToneEnd.REFUSED
            }

            val tone = ProbeTone(rate, bits, 2, rate.toLong() * seconds, levelDbfs)
            val buffer = ByteArray(tone.frameBytes * 2048)
            var offset = 0
            var pending = 0
            var ended = false
            // On the pump's thread, before every pump: write what the driver's queue takes.
            val feeder = {
                while (!ended) {
                    if (pending == 0) {
                        val frames = tone.next(buffer)
                        if (frames == 0) {
                            dac.endOfStream()
                            ended = true
                            break
                        }
                        offset = 0
                        pending = frames * tone.frameBytes
                    }
                    val took = dac.write(buffer, offset, pending)
                    offset += took
                    pending -= took
                    if (pending > 0) break
                }
            }
            val pump = UsbAudioPump(dac, feeder = feeder)
            val started = SystemClock.elapsedRealtime()
            val deadline = started + (seconds + 5) * 1000L
            var second = 0
            var stopped: String? = null
            pump.start()
            while (pump.end == null) {
                val now = SystemClock.elapsedRealtime()
                val why = cancel ?: if (now >= deadline) "the tone did not end ${seconds + 5} s after its start" else null
                if (why != null) {
                    stopped = why
                    pump.stop()
                    break
                }
                if (now - started >= (second + 1) * 1000L) {
                    second += 1
                    stats(dac, second)
                }
                SystemClock.sleep(20)
            }
            if (!pump.join(5_000)) log("tone: the pump did not end within 5 s of being stopped")
            val end = pump.end
            val result = when {
                end is UsbAudioPump.End.Drained -> {
                    log("tone: played to its end")
                    ToneEnd.PLAYED
                }
                end is UsbAudioPump.End.Failed && end.error.kind == UsbAudioException.DISCONNECTED -> {
                    log("tone: ENDED EARLY, the DAC is gone (${end.error.kind}): ${end.error.message}")
                    ToneEnd.GONE
                }
                end is UsbAudioPump.End.Failed -> {
                    log("tone: ENDED EARLY, the driver failed (${end.error.kind}): ${end.error.message}")
                    ToneEnd.FAILED
                }
                else -> {
                    log("tone: STOPPED: ${stopped ?: "the pump was stopped"}")
                    ToneEnd.STOPPED
                }
            }
            stats(dac, ((SystemClock.elapsedRealtime() - started + 500) / 1000).toInt())
            traced(dac)
            stopStream(dac)
            return result
        }

        private fun stats(dac: UsbAudioDevice, second: Int) {
            try {
                log(ProbePlan.statsLine(second, dac.stats()))
            } catch (e: UsbAudioException) {
                log("stats: none (${e.kind}): ${e.message}")
            }
        }

        private fun stopStream(dac: UsbAudioDevice) {
            try {
                dac.stop()
                log("tone: the stream is stopped (the DAC's streaming interface is back at its idle setting)")
            } catch (e: UsbAudioException) {
                log("tone: stopping the stream failed (${e.kind}): ${e.message}")
            }
        }

        // ---- what Android thinks ---------------------------------------------------------------------------------

        /** The USB outputs Android's audio system lists, and the kernel's sound cards when the app may read them. */
        private fun androidAudio(moment: String) {
            try {
                val outputs = audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS).filter { it.type in USB_TYPES }
                if (outputs.isEmpty()) log("Android's audio, $moment: no USB output listed")
                for (output in outputs) {
                    val address = if (Build.VERSION.SDK_INT >= 28) output.address else "?"
                    log(
                        "Android's audio, $moment: USB output type ${output.type} \"${output.productName}\" id ${output.id} address \"$address\" " +
                            "rates ${output.sampleRates.joinToString("/").ifEmpty { "any" }} encodings ${output.encodings.joinToString("/")} " +
                            "channels ${output.channelCounts.joinToString("/")}",
                    )
                }
            } catch (e: RuntimeException) {
                log("Android's audio, $moment: cannot be asked: $e")
            }
            val cards = try {
                File("/proc/asound/cards").readText().trim().lines().joinToString(" | ") { it.trim() }.ifEmpty { "none" }
            } catch (e: Exception) {
                "not readable by an app (${e.javaClass.simpleName})"
            }
            log("kernel sound cards, $moment: $cards")
        }

        /** Sleeps [millis], in steps. False when the run was told to stop meanwhile (unless [evenWhenStopped]). */
        private fun pause(millis: Long, evenWhenStopped: Boolean = false): Boolean {
            val deadline = SystemClock.elapsedRealtime() + millis
            while (SystemClock.elapsedRealtime() < deadline) {
                if (!evenWhenStopped && cancel != null) return false
                SystemClock.sleep(50)
            }
            return evenWhenStopped || cancel == null
        }
    }
}
