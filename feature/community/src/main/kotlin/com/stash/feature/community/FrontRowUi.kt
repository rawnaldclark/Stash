package com.stash.feature.community

import com.stash.core.model.community.CommunityPost
import com.stash.core.model.community.LiveSession
import com.stash.core.model.community.Station

/*
 * Front row's rules (Community redrawn 2026-12-26): what stands in front and in which order, its sentence as pieces, how
 * its words light up and how its cover fades into the page. No Android in it, so all of it is unit-tested
 * (FrontRowUiTest); FrontRow.kt only draws these.
 */

/** One thing that can stand in Front row: a post, or a station on the air. */
internal sealed interface FrontItem {
    /** Unique in the row (a post and a station never share one). */
    val id: String

    data class Post(val post: CommunityPost) : FrontItem {
        override val id: String get() = "p" + post.id
    }

    data class Live(val session: LiveSession) : FrontItem {
        override val id: String get() = "l" + session.station.id
    }
}

/** Home's Front row: at most this many posts, and this many stations on the air. */
internal const val FRONT_POSTS = 5
internal const val FRONT_LIVE = 2

/** The Community page's: what shows at once, the one in front and the three under it. The list below has the rest. */
internal const val PAGE_FRONT_POSTS = 3
internal const val PAGE_FRONT_LIVE = 1

/** How many wait under the one in front. */
internal const val FRONT_NEXT = 3

/** The second station on the air comes after this many posts. */
private const val POSTS_BETWEEN = 3

/**
 * Front row from the chart's [posts] (best first) and the [live] sessions (best first): a station on the air leads, one
 * you follow before the others, then three posts, the second station, and the rest of the posts. A full session can't be
 * joined and your own is not news to you: neither stands here (the Live list has them).
 */
internal fun frontRow(
    posts: List<CommunityPost>,
    live: List<LiveSession>,
    maxPosts: Int = FRONT_POSTS,
    maxLive: Int = FRONT_LIVE,
): List<FrontItem> {
    val rooms = live.filter { !it.full && !it.station.mine }.sortedByDescending { it.station.following }.take(maxLive)
    val top = posts.take(maxPosts)
    return buildList {
        rooms.firstOrNull()?.let { add(FrontItem.Live(it)) }
        top.take(POSTS_BETWEEN).forEach { add(FrontItem.Post(it)) }
        rooms.drop(1).forEach { add(FrontItem.Live(it)) }
        top.drop(POSTS_BETWEEN).forEach { add(FrontItem.Post(it)) }
    }
}

/** Where the one with [id] is, or the first when it has left the row (taken down, off the air, never picked). */
internal fun List<FrontItem>.frontIndex(id: String?): Int = indexOfFirst { it.id == id }.coerceAtLeast(0)

/** The next [count] after [index], going round; never the one in front, and none twice. */
internal fun List<FrontItem>.nextAfter(index: Int, count: Int = FRONT_NEXT): List<FrontItem> =
    (1 until size).take(count).map { this[(index + it) % size] }

/** Who is on the air, as a sentence names them: the host, else the station. */
internal fun Station.host(): String = hostName?.takeIf { it.isNotBlank() } ?: name

/** The cover Front row shows: a post's first, or the song playing on a station. Null without one. */
internal fun FrontItem.frontCover(): String? = when (this) {
    is FrontItem.Post -> post.coverUrls().firstOrNull()
    is FrontItem.Live -> session.track?.artUrl
}

// ── The sentence ─────────────────────────────────────────────────────────────

/** A run of a sentence: a name or a title ([strong], bright), or the words between them (a step back). */
internal data class Piece(val text: String, val strong: Boolean)

private val PLACEHOLDER = Regex("%(\\d+)\\\$s|%s")

/**
 * [template] ("%1$s made %2$s", a whole translatable sentence) with [names] put in: each name a strong piece, the words
 * around them quiet ones. A translation may put the names in any order, or leave one out.
 */
internal fun sentence(template: String, vararg names: String): List<Piece> = buildList {
    var from = 0
    var next = 0
    for (match in PLACEHOLDER.findAll(template)) {
        if (match.range.first > from) add(Piece(template.substring(from, match.range.first), strong = false))
        val index = match.groupValues[1].toIntOrNull()?.minus(1) ?: next++
        names.getOrNull(index)?.takeIf { it.isNotEmpty() }?.let { add(Piece(it, strong = true)) }
        from = match.range.last + 1
    }
    if (from < template.length) add(Piece(template.substring(from), strong = false))
}

/** The sentence as plain text, for TalkBack and for its words. */
internal fun List<Piece>.plain(): String = joinToString("") { it.text }

// ── Words lighting up, like lyrics ───────────────────────────────────────────

/** The first word waits this long (the old sentence is going), then one comes every [WORD_EVERY_MS], each in [WORD_LIGHT_MS]. */
internal const val WORD_FIRST_MS = 250
internal const val WORD_EVERY_MS = 95
internal const val WORD_LIGHT_MS = 700

/** Each word's characters in [text], the space after it included, so the words together cover all of it. */
internal fun wordRanges(text: String): List<IntRange> {
    val starts = text.indices.filter { !text[it].isWhitespace() && (it == 0 || text[it - 1].isWhitespace()) }
    return starts.mapIndexed { i, start -> start until (starts.getOrNull(i + 1) ?: text.length) }
}

/** How long a sentence of [words] words takes to light up. */
internal fun lightMs(words: Int): Int = if (words <= 0) 0 else WORD_FIRST_MS + (words - 1) * WORD_EVERY_MS + WORD_LIGHT_MS

/** How lit word [index] is (0 to 1) after [elapsedMs]: quick at first, then settling. */
internal fun wordLight(index: Int, elapsedMs: Float): Float {
    val t = ((elapsedMs - WORD_FIRST_MS - index * WORD_EVERY_MS) / WORD_LIGHT_MS).coerceIn(0f, 1f)
    val rest = 1f - t
    return 1f - rest * rest * rest
}

// ── The cover fading into the page ───────────────────────────────────────────

/** How much of the cover shows behind the first line of text: under it the cover only fades, so text stays readable over any cover. */
internal const val ART_AT_TEXT = 0.36f

/** The cover starts to fade this far above the text (dp). */
private const val ART_FADE_DP = 76f

/** What stands at the top of a cover: it shows [from] there, for [holdDp], then comes up whole over [riseDp]. */
internal enum class StageTop(val from: Float, val holdDp: Float, val riseDp: Float) {
    /** Home's section header: the cover comes up out of the page under it. */
    HEADER(0f, 0f, 92f),

    /** The Community page's own title and pills, under the status bar. */
    TITLE(0.2f, 56f, 96f),

    /** Only Back, on a disc of its own: a post's page, a station's. */
    BACK(0.42f, 0f, 110f),
}

/** Enough stops that the fade reads as one soft curve. */
private const val ART_STOPS = 24

private fun smooth(t: Float): Float = t.coerceIn(0f, 1f).let { it * it * (3f - 2f * it) }

/**
 * How much of the cover shows (0 to 1) down its [height], as gradient stops (fraction of the height to alpha), when the
 * text over it starts at [textTop]: what [top] leaves room for, whole above the text, [ART_AT_TEXT] at the text's first
 * line, gone at the bottom. Everything in px; [dp] is one dp of them.
 */
internal fun artFade(height: Float, textTop: Float, dp: Float, top: StageTop): List<Pair<Float, Float>> {
    if (height <= 0f) return listOf(0f to 0f, 1f to 0f)
    val text = textTop.coerceIn(0f, height)
    return (0..ART_STOPS).map { i ->
        val y = height * i / ART_STOPS
        val rise = top.from + (1f - top.from) * smooth((y - top.holdDp * dp) / (top.riseDp * dp))
        val fall = if (y <= text) {
            1f - (1f - ART_AT_TEXT) * smooth((y - text + ART_FADE_DP * dp) / (ART_FADE_DP * dp))
        } else {
            ART_AT_TEXT * (1f - (y - text) / (height - text)).let { it * it * (3f - it) / 2f }
        }
        i.toFloat() / ART_STOPS to rise * fall
    }
}

/** The next one comes to the front by itself after this long, until someone touches the row. */
internal const val FRONT_EVERY_MS = 7_000L

/** Whether the row moves on by itself: there's something to move to, its page is in front, nothing asked for stillness, no one has touched it. */
internal fun movesOn(size: Int, active: Boolean, still: Boolean, touched: Boolean, talkBack: Boolean): Boolean =
    size > 1 && active && !still && !touched && !talkBack
