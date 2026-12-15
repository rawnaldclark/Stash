package com.stash.core.data.tipjar

import kotlinx.serialization.Serializable

/**
 * v0.9.13: Tip-jar feature models — simplified.
 *
 * The tip jar surfaces a rotating list of supporters on Home and routes
 * a tap straight to ko-fi. There's no in-app goal, no progress bar, no
 * cycle math — those concerns live on ko-fi.com/rawnald where the
 * actual donation tracking happens.
 *
 * Wire format (`supporters.json` at a public URL):
 *
 * ```json
 * {
 *   "supporters": [
 *     {"name": "Cedric", "amountUsd": 10, "message": "Just downloaded..."},
 *     {"name": "Slowcab", "amountUsd": 5, "message": "Amazing work!..."}
 *   ]
 * }
 * ```
 *
 * `amountUsd` is rendered alongside the name (right-aligned mono) and
 * is the only number the user sees in-app — no totals, no goals.
 */
@Serializable
data class Supporter(
    val name: String,
    val amountUsd: Int,
    val message: String = "",
)

/**
 * One remote ticker announcement (the Worker's `announcements` list; plain text). Every field has a default so one
 * odd entry can't fail the parse of the whole payload (and with it the supporters); [text] blank = dropped by
 * [cleanAnnouncements]. `from`/`until` are inclusive `YYYY-MM-DD` days, `apps` is a subset of android/desktop/web.
 */
@Serializable
data class TickerAnnouncement(
    val id: String = "",
    val text: String = "",
    val from: String? = null,
    val until: String? = null,
    val apps: List<String>? = null,
)

/**
 * [announcements] is null when the Worker doesn't send the field (old Worker, nothing configured): the app then
 * keeps its built-in lines. An empty list means "no announcements". [every] is the supporter cadence, when set.
 */
@Serializable
data class TipJarPayload(
    val supporters: List<Supporter> = emptyList(),
    val announcements: List<TickerAnnouncement>? = null,
    val every: Int? = null,
)

/**
 * Domain object the UI consumes. Just the supporter list — the pill
 * crossfades through them on Home.
 */
data class TipJarState(
    val supporters: List<Supporter>,
    /** Remote ticker announcements, cleaned; null = the Worker sent none, show the built-in lines. */
    val announcements: List<TickerAnnouncement>? = null,
    /** Remote cadence (one announcement after every N supporters), when sent and sane. */
    val every: Int? = null,
) {
    companion object {
        val EMPTY = TipJarState(supporters = emptyList())
    }
}

/** The widest announcement the Worker accepts; longer ones are cut, never dropped. */
const val MAX_ANNOUNCEMENT_CHARS = 280

/** Cadence bounds, same as the Worker's. */
const val MAX_EVERY = 50

/**
 * Trims the text, drops blank ones and repeated ids, and cuts anything over [MAX_ANNOUNCEMENT_CHARS] (a defence
 * against a bad write; the Worker and its script already refuse them). Null stays null.
 */
fun cleanAnnouncements(raw: List<TickerAnnouncement>?): List<TickerAnnouncement>? {
    if (raw == null) return null
    val seen = HashSet<String>()
    return raw.mapNotNull { a ->
        val text = oneLine(a.text).take(MAX_ANNOUNCEMENT_CHARS).trim()
        if (text.isEmpty()) return@mapNotNull null
        if (a.id.isNotEmpty() && !seen.add(a.id)) return@mapNotNull null
        a.copy(text = text)
    }
}

/** A run of spaces, line breaks, tabs and other control characters. */
private val LINE_BREAKS = Regex("""[\s\u0085\u2028\u2029\p{Cc}]+""")

/**
 * [text] on one line: every run of spaces, line breaks, tabs and other control characters becomes one space, and the ends
 * are trimmed. The Home ticker is a single line of text, and a line break in one supporter's message (Ko-fi lets a
 * donor type them) put every supporter after it on a second line that is never drawn: the tape ran blank for most
 * of its loop and most supporters were never shown.
 */
fun oneLine(text: String): String = text.replace(LINE_BREAKS, " ").trim()

fun TipJarPayload.toState(): TipJarState = TipJarState(
    supporters = supporters.map { it.copy(name = oneLine(it.name), message = oneLine(it.message)) },
    announcements = cleanAnnouncements(announcements),
    every = every?.takeIf { it in 1..MAX_EVERY },
)
