package com.stash.feature.nowplaying.session

import androidx.annotation.StringRes
import com.stash.core.media.listen.SessionEvent
import com.stash.core.model.listen.RoomProtocol
import com.stash.feature.nowplaying.R

/**
 * The room's life (Sessions step 4), as plain rules: what a reaction is drawn as, what a phrase id reads as, and the
 * room's feed.
 */

/**
 * A reaction's text face ([com.stash.core.model.listen.RoomProtocol.FACES]) as its frames: one for most, two for a
 * big one, which steps between them as it climbs, drawn larger. The last frame is the face at rest, as the room's
 * strip of faces and its feed show it. One of the six emoji, which a friend's older app sends in a private session, is
 * its own one frame. Null for an id this app doesn't know (a newer app's): nothing is shown.
 */
internal fun faceFrames(id: String): List<String>? = FACE_FRAMES[id] ?: if (id in RoomProtocol.EMOJI) listOf(id) else null

/** The face at rest, or null for an id this app doesn't know. */
internal fun faceText(id: String): String? = faceFrames(id)?.last()

/** A big one: it plays over everyone's screen, larger, stepping between its frames. */
internal fun isBigFace(id: String): Boolean = (FACE_FRAMES[id]?.size ?: 0) > 1

/** Its name, as the open room shows it under the face: "/shrug". Null for an emoji, which needs none. */
internal fun faceName(id: String): String? = if (id.startsWith(FACE_PREFIX)) "/" + id.removePrefix(FACE_PREFIX) else null

/** What a screen reader says for it: the name without the slash, or the emoji, which it reads by itself. */
internal fun faceSpoken(id: String): String = id.removePrefix(FACE_PREFIX)

private const val FACE_PREFIX = "k:"

/** Raw strings where a face has a backslash, so it is written as it shows. */
private val FACE_FRAMES: Map<String, List<String>> = mapOf(
    "k:shrug" to listOf("""¯\_(ツ)_/¯"""),
    "k:lenny" to listOf("( ͡° ͜ʖ ͡°)"),
    "k:yay" to listOf("""\(^o^)/"""),
    "k:love" to listOf("(♥\uFE0E‿♥\uFE0E)"), // U+FE0E: the text heart, not a red emoji
    "k:cool" to listOf("(⌐■_■)"),
    "k:look" to listOf("ಠ_ಠ"),
    "k:wow" to listOf("(⊙_⊙)"),
    "k:cry" to listOf("(╥﹏╥)"),
    "k:wave" to listOf("( ﾟ◡ﾟ)/"),
    "k:notes" to listOf("♪♫♪"),
    "k:heart" to listOf("<3"),
    "k:bear" to listOf("ʕ•ᴥ•ʔ"),
    "k:tableflip" to listOf("(°□°) ┬─┬", "(╯°□°)╯︵ ┻━┻"),
    "k:unflip" to listOf("┻━┻ ( º _ º)", "┬─┬ノ( º _ ºノ)"),
    "k:dance" to listOf("┏(･o･)┛♪", "♪┗(･o･)┓"),
    "k:rockon" to listOf("""\m/ (>_<) \m/""", """\m/ (^o^) \m/"""),
    "k:sparkle" to listOf("(ﾉ◕ヮ◕)ﾉ", "(ﾉ◕ヮ◕)ﾉ*:･ﾟ✧"),
)

/** A phrase id's words, or null for one this app doesn't know. */
@StringRes
internal fun phraseRes(id: String): Int? = when (id) {
    "hi" -> R.string.phrase_hi
    "who" -> R.string.phrase_who
    "tune" -> R.string.phrase_tune
    "again" -> R.string.phrase_again
    "louder" -> R.string.phrase_louder
    "more" -> R.string.phrase_more
    "chills" -> R.string.phrase_chills
    "thanks" -> R.string.phrase_thanks
    "morning" -> R.string.phrase_morning
    "night" -> R.string.phrase_night
    else -> null
}

/** One line of the feed. */
internal sealed interface FeedLine {
    /** "Ben tuned in". */
    data class Joined(val name: String?) : FeedLine

    /** "Ben · Tune!", or "Tune! ×4" once others said the same within [Feed.FOLD_MS] ([count] over 1). */
    data class Said(val name: String?, val phrase: String, val count: Int = 1) : FeedLine

    /** "Redbone is a crowd favourite". */
    data class Favourite(val title: String) : FeedLine

    /** "Ben is back": a regular arriving. */
    data class Back(val name: String?) : FeedLine

    /** "Lee is off the decks": two turns missed in a row. */
    data class OffDecks(val name: String?) : FeedLine

    /** "Last song": the host is ending after this one. */
    data object LastSong : FeedLine

    /**
     * "Sam  ʕ•ᴥ•ʔ", or "Sam  ʕ•ᴥ•ʔ ×3" once Sam sent the same face again within [Feed.FOLD_MS] ([count] over 1).
     * [face] is the face's id (k:bear), drawn by [faceText].
     */
    data class Reacted(val name: String?, val face: String, val count: Int = 1) : FeedLine

    /**
     * What friends in a private session did: "Maya joined", "Sam added Xtal", "Rawn skipped", "Maya is hosting now".
     * [mine]: it's about this phone ("You're hosting now"). A public session's feed has only who tuned in.
     */
    data class Did(val event: SessionEvent, val mine: Boolean) : FeedLine
}

/** The name of the person a line is about, as the room knows it; null for the room's own lines, and for someone it can't name. */
internal fun FeedLine.personName(): String? = when (this) {
    is FeedLine.Joined -> name
    is FeedLine.Said -> name
    is FeedLine.Back -> name
    is FeedLine.OffDecks -> name
    is FeedLine.Reacted -> name
    is FeedLine.Did -> event.name
    is FeedLine.Favourite, FeedLine.LastSong -> null
}

/**
 * The room's feed: the last [SHOWN] lines, newest last, kept only while the session is on screen's side of memory
 * (nothing is stored). The same phrase said again within [FOLD_MS] folds into its line instead of adding one, and so
 * does the same face from the same person. Immutable: each change returns the next feed.
 */
internal data class Feed(val lines: List<Entry> = emptyList()) {
    /** [who]: the member the line is about (their face and colour beside it); null for the room's own lines. */
    data class Entry(val id: Long, val line: FeedLine, val at: Long, val who: String? = null)

    /**
     * Where [line] would fold into at [now], or -1 for a line of its own. A phrase folds into the same phrase whoever
     * said it ("Tune! ×4"). A face folds only into the same person's same face ("Sam  ʕ•ᴥ•ʔ ×3"): who reacted is the
     * point of the line, so two people's faces stay two lines.
     */
    fun foldsAt(line: FeedLine, now: Long, who: String? = null): Int = when (line) {
        is FeedLine.Said -> lines.indexOfLast { (it.line as? FeedLine.Said)?.phrase == line.phrase && now - it.at < FOLD_MS }
        is FeedLine.Reacted ->
            if (who == null) -1
            else lines.indexOfLast { it.who == who && (it.line as? FeedLine.Reacted)?.face == line.face && now - it.at < FOLD_MS }
        else -> -1
    }

    fun add(line: FeedLine, now: Long, who: String? = null): Feed {
        val i = foldsAt(line, now, who)
        if (i >= 0) {
            val old = lines[i]
            val folded = when (val was = old.line) {
                is FeedLine.Said -> was.copy(count = was.count + 1)
                is FeedLine.Reacted -> was.copy(count = was.count + 1)
                else -> was
            }
            // It moves to the end, as the newest thing in the room, and keeps its id so the screen doesn't flash it.
            return Feed(lines.filterIndexed { j, _ -> j != i } + old.copy(line = folded, at = now))
        }
        val id = (lines.maxOfOrNull { it.id } ?: 0L) + 1
        return Feed((lines + Entry(id, line, now, who)).takeLast(SHOWN))
    }

    companion object {
        /** The open room's feed, as the mockup draws it. */
        const val SHOWN = 5
        const val FOLD_MS = 10_000L
    }
}

/**
 * The closed room's one line: the newest thing in the feed (a folded line is new again each time it grows), while
 * it is fresh. Null when the feed is empty or its newest line is older than [freshMs]: the peek then says who is
 * here instead of repeating old news.
 */
internal fun peekLine(feed: Feed, now: Long, freshMs: Long = PEEK_FRESH_MS): Feed.Entry? =
    feed.lines.lastOrNull()?.takeIf { now - it.at < freshMs }

/** How long the newest feed line stays on the closed room's peek. */
internal const val PEEK_FRESH_MS = 60_000L
