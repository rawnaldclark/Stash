package com.stash.dactest

import android.app.Activity
import android.content.ClipData
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.content.FileProvider
import com.stash.app.debug.usbprobe.GuideAnswer
import com.stash.app.debug.usbprobe.GuideStage
import com.stash.app.debug.usbprobe.ProbeCommand
import com.stash.app.debug.usbprobe.ProbeGuide
import com.stash.app.debug.usbprobe.ProbePlan
import com.stash.app.debug.usbprobe.UsbProbe
import java.io.File

/**
 * The one screen of the DAC test app: what to do, then what the guided test is doing or asking ([ProbeGuide]), then
 * what came out and a button that sends the report. Plain views, no Compose: the APK has to stay small enough to
 * send in a chat.
 *
 * Leaving the screen ends a test in progress and gives the DAC back ([UsbProbe.screenOutOfSight]).
 */
class DacTestActivity : Activity() {
    private lateinit var content: LinearLayout
    private lateinit var buttons: LinearLayout
    private val audio by lazy { getSystemService(AUDIO_SERVICE) as AudioManager }

    /** Asks other players to pause: while the test has the DAC, their music would come out of the phone's speaker. */
    private val focus by lazy {
        AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build(),
            )
            .setOnAudioFocusChangeListener { }
            .build()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        if (Build.VERSION.SDK_INT >= 27 && intent.getBooleanExtra("over_lock", false)) {
            // For the test phone, which is driven by scripts and sits at its lock screen.
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        }

        content = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        buttons = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(BACKGROUND)
            addView(
                ScrollView(context).apply {
                    isFillViewport = true
                    addView(content, ViewGroup.LayoutParams(MATCH, WRAP))
                },
                LinearLayout.LayoutParams(MATCH, 0, 1f),
            )
            addView(buttons, LinearLayout.LayoutParams(MATCH, WRAP))
            val side = dp(24)
            setPadding(side, dp(32), side, dp(20))
            setOnApplyWindowInsetsListener { view, insets ->
                // Android 15 and later draw the app under the bars: keep clear of them and of the camera. Earlier
                // versions keep the window clear themselves and may not ask at all.
                if (Build.VERSION.SDK_INT >= 30) {
                    val bars = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
                    view.setPadding(side + bars.left, dp(32) + bars.top, side + bars.right, dp(20) + bars.bottom)
                } else {
                    @Suppress("DEPRECATION")
                    view.setPadding(side, dp(32) + insets.systemWindowInsetTop, side, dp(20) + insets.systemWindowInsetBottom)
                }
                insets
            }
        }
        setContentView(root)
        ProbeGuide.screen = ::show
        ProbeGuide.stage?.let { show(it) } ?: showStart()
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
        ProbeGuide.screen = null
        audio.abandonAudioFocusRequest(focus)
        super.onDestroy()
    }

    private fun showStart() = page(
        title = "DAC test",
        text = "This checks whether Stash can play through your DAC at a song's own sample rate, without Android changing it.",
        more = listOf(
            "1.  Pause your music and plug in your DAC.",
            "2.  Keep your headphones off your ears for the first tone. Put them on once you know it's quiet.",
            "3.  Tap Start. You'll hear a few quiet tones and say what each one sounded like. It takes about two minutes.",
        ),
    ) {
        filled("Start") { start() }
    }

    private fun start() {
        audio.requestAudioFocus(focus)
        UsbProbe.submit(this, ProbeCommand.Guided)
    }

    private fun show(stage: GuideStage) {
        when (stage) {
            is GuideStage.Working -> page(title = stage.what, busy = true) { stopButton() }
            is GuideStage.Playing -> page(
                title = "Playing ${ProbePlan.khz(stage.tone.rate)}",
                text = if (stage.tone.long) {
                    "One steady tone for ${stage.tone.seconds} seconds. Listen for clicks or gaps."
                } else {
                    "One steady tone for ${stage.tone.seconds} seconds. It's meant to be quiet."
                },
                busy = true,
            ) { stopButton() }
            is GuideStage.Asking -> page(
                title = "What did you hear?",
                text = ProbePlan.khz(stage.tone.rate) + if (stage.tone.long) ", the long tone" else "",
                more = listOf("If you tap Nothing, it may play again a little louder."),
            ) {
                outlined("A clean, steady tone") { answer(GuideAnswer.CLEAN) }
                outlined("Clicks, crackle or gaps") { answer(GuideAnswer.ROUGH) }
                outlined("Nothing") { answer(GuideAnswer.NOTHING) }
            }
            is GuideStage.Done -> {
                audio.abandonAudioFocusRequest(focus)
                page(
                    title = when {
                        stage.notStarted -> "Not started"
                        stage.trouble != null -> "That didn't work"
                        stage.stopped -> "Stopped"
                        else -> "Done, thank you"
                    },
                    text = stage.trouble,
                    more = stage.findings + if (stage.report == null || stage.notStarted) {
                        emptyList()
                    } else {
                        listOf("", "Please send the report. It has your phone's model, your DAC's details and your answers, and nothing about your music or accounts.")
                    },
                ) {
                    if (stage.notStarted) {
                        filled("Try again") { start() }
                        stage.report?.let { file -> outlined("Send a report anyway") { send(file) } }
                    } else {
                        stage.report?.let { file -> filled("Send the report") { send(file) } }
                        outlined("Test again") { start() }
                    }
                }
            }
        }
    }

    private fun answer(what: GuideAnswer) {
        // One answer to one question: the buttons go at once.
        buttons.removeAllViews()
        ProbeGuide.answer(what)
    }

    private fun send(file: File) {
        val uri = FileProvider.getUriForFile(this, "$packageName.reports", file)
        val share = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_SUBJECT, "Stash DAC test: ${Build.MANUFACTURER} ${Build.MODEL}")
            clipData = ClipData.newRawUri(file.name, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        startActivity(Intent.createChooser(share, "Send the report"))
    }

    // ---- the page ------------------------------------------------------------------------------------------------

    private fun page(
        title: String,
        text: String? = null,
        more: List<String> = emptyList(),
        busy: Boolean = false,
        actions: LinearLayout.() -> Unit,
    ) {
        content.removeAllViews()
        content.addView(line("STASH", 13f, PURPLE).apply {
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            letterSpacing = 0.15f
        })
        content.addView(line(title, 30f, TEXT, top = 8).apply {
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            if (Build.VERSION.SDK_INT >= 28) isAccessibilityHeading = true
            // Read out each new page to somebody who cannot see it change.
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        })
        text?.let { content.addView(line(it, 18f, TEXT, top = 16)) }
        if (busy) {
            content.addView(
                ProgressBar(this).apply { indeterminateTintList = ColorStateList.valueOf(PURPLE) },
                LinearLayout.LayoutParams(dp(40), dp(40)).apply { topMargin = dp(28) },
            )
        }
        more.forEach { content.addView(line(it, 16f, MUTED, top = 14)) }
        buttons.removeAllViews()
        buttons.actions()
    }

    private fun line(text: String, size: Float, color: Int, top: Int = 0) = TextView(this).apply {
        this.text = text
        textSize = size
        setTextColor(color)
        setLineSpacing(0f, 1.15f)
        layoutParams = LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = dp(top) }
    }

    private fun LinearLayout.stopButton() = outlined("Stop") {
        buttons.removeAllViews()
        UsbProbe.stop("the listener tapped Stop")
    }

    private fun LinearLayout.filled(label: String, tap: () -> Unit) = button(label, PURPLE, null, tap)

    private fun LinearLayout.outlined(label: String, tap: () -> Unit) = button(label, SURFACE, OUTLINE, tap)

    private fun LinearLayout.button(label: String, fill: Int, outline: Int?, tap: () -> Unit) {
        val shape = GradientDrawable().apply {
            cornerRadius = dp(16).toFloat()
            setColor(fill)
            outline?.let { setStroke(dp(1), it) }
        }
        val view = Button(context).apply {
            text = label
            isAllCaps = false
            textSize = 17f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            stateListAnimator = null
            minHeight = dp(56)
            background = RippleDrawable(ColorStateList.valueOf(0x33FFFFFF), shape, null)
            setOnClickListener { tap() }
        }
        addView(view, LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = dp(12) })
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density + 0.5f).toInt()

    private companion object {
        const val MATCH = ViewGroup.LayoutParams.MATCH_PARENT
        const val WRAP = ViewGroup.LayoutParams.WRAP_CONTENT

        // Stash's own colours (core/ui, theme/Color.kt).
        const val BACKGROUND = 0xFF06060C.toInt()
        const val SURFACE = 0xFF1A1A2E.toInt()
        const val OUTLINE = 0xFF34344E.toInt()
        const val PURPLE = 0xFF8B5CF6.toInt()
        const val TEXT = 0xFFE8E8F0.toInt()
        const val MUTED = 0xFFA0A0B8.toInt()
    }
}
