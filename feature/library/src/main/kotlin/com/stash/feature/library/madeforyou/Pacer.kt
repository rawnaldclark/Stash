package com.stash.feature.library.madeforyou

/** The making screen's pacing rules: what is shown is read at a reader's pace, whatever the model's speed. */
object Pace {
    /** The reader's clock: about 260 words a minute. */
    const val READ_CPS = 24f

    /** Letters appear at most this fast, one by one, never skipping. */
    const val TYPE_CPS = 45f

    /** Typing may get this far ahead of the reader (3 s), then waits. */
    const val LEAD = 72f

    /** A beat after a sentence. */
    const val SENTENCE_S = 0.28f

    /** A beat after a paragraph or a note (a heading gets 60 % of it). */
    const val BLOCK_S = 0.6f

    /** The playlist fills as songs arrive, one per this at most. */
    const val SLOT_GAP_S = 0.4f

    /** Once the answer is whole, the rest of the playlist fills this fast. */
    const val SLOT_GAP_FAST_S = 0.08f

    /** More than this much waiting text: both clocks speed up by 1/[CATCH_SPAN_S] per second over it, */
    const val CATCH_FROM_S = 15f
    const val CATCH_SPAN_S = 90f

    /** to at most this much (30 characters a second). */
    const val CATCH_MAX = 1.25f

    /** "N more thoughts waiting - Show now" appears past this much waiting, and goes under [SHOW_NOW_HIDE_S] (no flicker). */
    const val SHOW_NOW_S = 8f
    const val SHOW_NOW_HIDE_S = 5f

    /** The story follows its newest line only while within this many dp of the bottom. */
    const val FOLLOW_DP = 28

    /** Ready, nothing waiting, at the bottom: the playlist opens by itself this long after the last line. */
    const val OPEN_AFTER_S = 2.2f
}

/** An entry of the feed with [chars] of it on screen ([index] in the feed). */
data class Shown(val index: Int, val entry: Feed, val chars: Int) {
    val text: String
        get() = when (entry) {
            is Feed.Note -> entry.text
            is Feed.Heading -> entry.text
            is Feed.Para -> entry.text
            is Feed.Song -> ""
        }.take(chars)
}

/**
 * How much of the feed is on screen. Two clocks, in characters: [shown] is typed (never skipping, never more than
 * [Pace.LEAD] ahead of the reader) and the reader moves at [Pace.READ_CPS] up to it. Drive [step] once a frame.
 * Plain state: the screen redraws on its own frame tick.
 */
class Pacer(private val reduced: Boolean) {
    /** Characters of the feed that are on screen. */
    var shown = 0f
        private set
    private var reader = 0f
    private var hold = 0f

    /** How much faster than the reader's pace both clocks run, while the text is falling behind. */
    var speed = 1f
        private set

    /** Songs in the playlist: on their own clock, never waiting for the reading. */
    var slots = 0
        private set
    private var t = 0f
    private var lastSlot = -9f
    private var waitShown = false

    /** [fast]: the answer is whole, so what is left of the playlist fills quickly ([Pace.SLOT_GAP_FAST_S] apart). */
    fun step(dt: Float, feed: List<Feed>, fast: Boolean = false) {
        t += dt
        if (slots < feed.count { it is Feed.Song } && t - lastSlot >= if (fast) Pace.SLOT_GAP_FAST_S else Pace.SLOT_GAP_S) {
            slots++
            lastSlot = t
        }
        val arrived = total(feed)
        // Text only ever grows, but be safe if a sentence is taken back.
        if (shown > arrived) shown = arrived
        if (reader > shown) reader = shown
        val waiting = (arrived - reader) / Pace.READ_CPS
        speed = (1f + (waiting - Pace.CATCH_FROM_S) / Pace.CATCH_SPAN_S).coerceIn(1f, Pace.CATCH_MAX)
        if (hold > 0f) hold -= dt
        else if (shown < arrived && shown - reader < Pace.LEAD) advance(Pace.TYPE_CPS * speed * dt, feed, arrived)
        reader = minOf(shown, reader + Pace.READ_CPS * speed * dt)
    }

    private fun advance(units: Float, feed: List<Feed>, arrived: Float) {
        var start = 0f
        var item: Feed? = null
        for (f in feed) {
            if (f.units > 0 && start + f.units > shown) { item = f; break }
            start += f.units
        }
        val it = item ?: return
        val end = start + it.units
        val text: String
        val open: Boolean
        when (it) {
            is Feed.Song -> return
            is Feed.Note -> { shown = end; hold = Pace.BLOCK_S; return }
            is Feed.Heading -> { text = it.text; open = false }
            is Feed.Para -> { text = it.text; open = it.open }
        }
        fun stop(p: Int) = p > 0 && text[p - 1] in ".!?" && (if (p >= text.length) !open else text[p] == ' ')
        if (reduced) {
            // No typing: a sentence at a time, when the reader reaches it.
            if (shown - reader > 1f) return
            var p = (shown - start).toInt() + 1
            val lim = minOf(text.length, (arrived - start).toInt())
            while (p < lim && !stop(p)) p++
            shown = start + p
            hold = if (shown >= end && !open) Pace.BLOCK_S else 0f
            return
        }
        var next = minOf(shown + units, arrived, end, reader + Pace.LEAD)
        for (p in ((shown - start).toInt() + 1)..(next - start).toInt()) {
            if (stop(p)) { next = start + p; hold = Pace.SENTENCE_S; break }
        }
        if (next >= end && !open) hold = if (it is Feed.Heading) Pace.BLOCK_S * 0.6f else Pace.BLOCK_S
        shown = next
    }

    /** Show now: everything that has arrived goes on screen; what comes after is paced again. */
    fun showNow(feed: List<Feed>) {
        shown = total(feed)
        reader = shown
        hold = 0f
        slots = feed.count { it is Feed.Song }
    }

    /** Seconds of reading still to come on screen. */
    fun waiting(feed: List<Feed>): Float = (total(feed) - shown) / Pace.READ_CPS

    /** Whether "N more thoughts waiting - Show now" shows (never with reduced motion, where nothing races ahead). */
    fun showNowVisible(feed: List<Feed>): Boolean {
        waitShown = !reduced && waiting(feed) > if (waitShown) Pace.SHOW_NOW_HIDE_S else Pace.SHOW_NOW_S
        return waitShown
    }

    /** Everything that has arrived is on screen. */
    fun caughtUp(feed: List<Feed>): Boolean = shown >= total(feed) - 0.01f

    /** The entries with something on screen, each with how much. */
    fun visible(feed: List<Feed>): List<Shown> {
        val out = ArrayList<Shown>()
        var start = 0f
        feed.forEachIndexed { i, f ->
            if (f.units > 0) {
                val chars = (shown - start).toInt().coerceIn(0, f.units)
                if (chars > 0) out += Shown(i, f, chars)
                start += f.units
            }
        }
        return out
    }

    /** Paragraphs (and asides) that have not yet all appeared, not counting the one being written now. */
    fun waitingThoughts(feed: List<Feed>): Int {
        var start = 0f
        var count = 0
        var current = true
        for (f in feed) {
            if (f.units == 0) continue
            val end = start + f.units
            if (f is Feed.Para && shown < end) {
                // The first one not fully shown is the one being written.
                if (current && shown >= start) current = false else count++
            }
            start = end
        }
        return count
    }

    private fun total(feed: List<Feed>): Float = feed.sumOf { it.units }.toFloat()
}
