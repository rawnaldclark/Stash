package com.stash.app.debug.usbprobe

import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.ScrollView
import android.widget.TextView

/**
 * DEBUG BUILDS ONLY (app/src/debug). The screen of the USB audio hardware probe ([UsbProbe]): a developer's tool, a
 * scrolling log and nothing else, driven by the extras of the intent that starts it:
 *
 *   adb shell am start -n com.stash.app.debug/com.stash.app.debug.usbprobe.UsbProbeActivity --es cmd describe
 *   adb shell am start -n com.stash.app.debug/com.stash.app.debug.usbprobe.UsbProbeActivity --es cmd tone --ei rate 44100 --ei bits 16 --ei seconds 5
 *   adb shell am start -n com.stash.app.debug/com.stash.app.debug.usbprobe.UsbProbeActivity --ez auto true
 *   adb shell am start -n com.stash.app.debug/com.stash.app.debug.usbprobe.UsbProbeActivity --es cmd stop
 *
 * `core/usbaudio/README.md` says what each does, where the log goes and how the USB permission is granted on a phone
 * nobody can tap. Exported so adb can start it, behind DUMP like the debug receivers: the adb shell and the system
 * hold that permission, ordinary apps cannot.
 *
 * The screen stays on while this is showing (the unattended run waits here for a DAC to be plugged in). Closing the
 * screen, or leaving it for another app, stops a run in progress, which releases the DAC. A system dialog over it
 * (the USB permission) does not.
 */
class UsbProbeActivity : Activity() {
    private val main = Handler(Looper.getMainLooper())
    private lateinit var text: TextView
    private lateinit var scroll: ScrollView
    private var shown = 0

    private val screen: (String) -> Unit = { line -> main.post { show(line) } }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        if (Build.VERSION.SDK_INT >= 27) {
            // The phone this was made for is driven by adb alone: come up over a lock screen and wake the display.
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        }
        text = TextView(this).apply {
            typeface = Typeface.MONOSPACE
            textSize = 10f
            setTextColor(Color.WHITE)
            setTextIsSelectable(true)
            val pad = (8 * resources.displayMetrics.density).toInt()
            setPadding(pad, pad, pad, pad)
        }
        scroll = ScrollView(this).apply {
            setBackgroundColor(Color.BLACK)
            fitsSystemWindows = true
            addView(text, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        setContentView(scroll)
        UsbProbe.addScreen(screen).forEach { show(it) }
        // Only a fresh start runs the intent's command: a screen Android rebuilds must not run it a second time.
        if (savedInstanceState == null) handle(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handle(intent)
    }

    override fun onStart() {
        super.onStart()
        UsbProbe.screenInSight()
    }

    override fun onStop() {
        UsbProbe.screenOutOfSight()
        super.onStop()
    }

    override fun onDestroy() {
        UsbProbe.removeScreen(screen)
        main.removeCallbacksAndMessages(null)
        if (isFinishing) UsbProbe.stop("the probe's screen was closed")
        super.onDestroy()
    }

    private fun handle(intent: Intent?) {
        val extras = HashMap<String, String>()
        intent?.extras?.let { bundle ->
            for (key in bundle.keySet()) {
                // `--es`, `--ei` and `--ez` all read as text here; an extra that is no plain value (the attached
                // device the system adds) is not a command and is left out.
                @Suppress("DEPRECATION")
                when (val value = bundle.get(key)) {
                    is String, is Int, is Long, is Boolean -> extras[key] = value.toString()
                    else -> Unit
                }
            }
        }
        when (val command = ProbePlan.parse(intent?.action, extras)) {
            is ProbeCommand.Help -> USAGE.forEach { UsbProbe.say(it) }
            else -> UsbProbe.submit(this, command)
        }
    }

    private fun show(line: String) {
        if (shown >= MAX_LINES) {
            // Start the screen over rather than grow without end; logcat and the file have everything.
            text.text = ""
            shown = 0
        }
        text.append(line)
        text.append("\n")
        shown += 1
        scroll.post { scroll.fullScroll(View.FOCUS_DOWN) }
    }

    private companion object {
        const val MAX_LINES = 4_000
        val USAGE = listOf(
            "USB probe (debug builds only). Start it with one of:",
            "  --es cmd describe",
            "  --es cmd tone --ei rate 44100 --ei bits 16 --ei seconds 5   (seconds: at most ${ProbePlan.MAX_SECONDS})",
            "  --ez auto true   (waits for a DAC, describes it, tones at 44100/48000/96000 Hz)",
            "  --es cmd stop",
            "Log: logcat tag ${UsbProbe.TAG}, and a file under Android/data/<package>/files/usb-probe/",
        )
    }
}
