package com.stash.app.debug.usbprobe

import android.os.Handler
import android.os.Looper
import java.io.File
import java.util.concurrent.atomic.AtomicReference

/** What a listener can say about a tone. [words] go in the report and on the last screen. */
internal enum class GuideAnswer(val words: String) {
    CLEAN("clean"),
    ROUGH("clicks, crackle or gaps"),
    NOTHING("nothing was heard"),
}

/** What the guided test is doing, for its screen. */
internal sealed interface GuideStage {
    data class Working(val what: String) : GuideStage

    data class Playing(val tone: GuidedTone, val bits: Int) : GuideStage

    data class Asking(val tone: GuidedTone) : GuideStage

    /**
     * Over: a line for each thing found out, what went wrong if something did, and the file with everything.
     * [notStarted]: the listener has to do something first (plug the DAC in, tap OK), and there is little to report.
     */
    data class Done(
        val findings: List<String>,
        val trouble: String?,
        val stopped: Boolean,
        val notStarted: Boolean,
        val report: File?,
    ) : GuideStage
}

/**
 * NOT in any Stash release: used by the DAC test app (tools/dactest) alone. What stands between the guided test, which
 * runs on the probe's thread ([UsbProbe]), and the screen somebody taps: the test shows stages and waits for answers.
 */
internal object ProbeGuide {
    private val main = Handler(Looper.getMainLooper())
    private val answer = AtomicReference<GuideAnswer?>(null)

    /** Called on the main thread with every stage; the one screen there is. */
    var screen: ((GuideStage) -> Unit)? = null

    /** The latest stage, for a screen that comes back. Null before the first test. */
    @Volatile var stage: GuideStage? = null
        private set

    fun show(next: GuideStage) {
        stage = next
        main.post { if (stage === next) screen?.invoke(next) }
    }

    /** Asks about [tone]. An answer given before the question does not count. */
    fun ask(tone: GuidedTone) {
        answer.set(null)
        show(GuideStage.Asking(tone))
    }

    fun answer(what: GuideAnswer) = answer.set(what)

    fun takeAnswer(): GuideAnswer? = answer.getAndSet(null)
}
