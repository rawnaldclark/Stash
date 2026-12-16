package com.stash.feature.home

import com.stash.core.data.tipjar.TickerAnnouncement

/**
 * Content model for the Home supporter ticker: supporter shout-outs woven
 * with station announcements (mission line, a nudge to buy music from artists). Pure
 * and separately testable; the composable only styles what this builds.
 */
internal sealed interface TickerSegment {
    data class Shoutout(val name: String, val amount: String, val message: String) : TickerSegment
    data class Announcement(val text: String) : TickerSegment
}

/**
 * The station voice. Order matters — it is the rotation order on the tape.
 * Edit freely; [buildTickerSegments] guarantees each appears at least once
 * per cycle regardless of supporter count.
 */
internal val TICKER_ANNOUNCEMENTS = listOf(
    "Stash is a community powered open-source project dedicated to the " +
        "love and growth of music. Thank you to our supporters.",
    "Supporting your favorite artists can cost as little as 50¢. On Bandcamp, " +
        "buying a track is simple and the money goes straight to the artist.",
)

/** A shout-out cadence of N supporters between announcements. */
internal const val ANNOUNCEMENT_EVERY = 3

/** This app's name in an announcement's `apps` filter. */
internal const val TICKER_APP = "android"

/**
 * How long the Home tape's loop sleeps after each step: the next step lands on the first frame after it, about 33 ms
 * after the last one on a 60, 90 or 120 Hz screen, so the tape takes about 30 steps a second (about 1.3 dp each at
 * its speed) instead of one every frame. Every step redraws the whole Home screen, and the glass under the mini
 * player and the tab bar blurs it again. Measured on a Pixel 5 (90 Hz), on top of the phone sitting on its launcher:
 * a step every frame cost about 730 mA, about 45 steps a second about 190 mA, about 30 steps about 90 mA (2026-12-15).
 * A loop that wakes every frame without drawing still cost about 260 mA: the sleep is what saves it.
 */
internal const val TAPE_STEP_WAIT_MS = 25L

/** The lines the tape carries and the supporter cadence between them. */
internal data class TickerLines(val texts: List<String>, val every: Int)

/**
 * Which announcements the tape carries. [remote] is the Worker's list (null = it sent none: old Worker, nothing
 * fetched yet), which replaces the [builtIn] lines; an empty list means no announcements. Entries are kept when
 * [today] (`YYYY-MM-DD`, the device's date) is within their from/until (inclusive) and this app is in their `apps`
 * (no `apps` = every app). [remoteEvery] is used when sent, else [ANNOUNCEMENT_EVERY].
 */
internal fun resolveTickerLines(
    remote: List<TickerAnnouncement>?,
    remoteEvery: Int?,
    builtIn: List<String>,
    today: String,
    app: String = TICKER_APP,
): TickerLines {
    val every = remoteEvery?.takeIf { it > 0 } ?: ANNOUNCEMENT_EVERY
    if (remote == null) return TickerLines(builtIn, every)
    val texts = remote
        .filter { a ->
            val from = a.from
            val until = a.until
            val apps = a.apps
            (from.isNullOrEmpty() || from <= today) &&
                (until.isNullOrEmpty() || today <= until) &&
                (apps == null || app in apps)
        }
        .map { it.text }
    return TickerLines(texts, every)
}

/**
 * Weaves [announcements] between [shoutouts]: one announcement after every
 * [every] supporters (cycling through the list), and any announcements not
 * yet used are appended at the end so every cycle of the tape carries the
 * complete station voice even with only a handful of supporters.
 */
internal fun buildTickerSegments(
    shoutouts: List<TickerSegment.Shoutout>,
    announcements: List<String> = TICKER_ANNOUNCEMENTS,
    every: Int = ANNOUNCEMENT_EVERY,
): List<TickerSegment> {
    val out = mutableListOf<TickerSegment>()
    var next = 0
    shoutouts.forEachIndexed { index, shoutout ->
        out += shoutout
        if ((index + 1) % every == 0 && announcements.isNotEmpty()) {
            out += TickerSegment.Announcement(announcements[next % announcements.size])
            next++
        }
    }
    while (next < announcements.size) {
        out += TickerSegment.Announcement(announcements[next])
        next++
    }
    return out
}

/**
 * Marquee position as a pure function of wall-clock time. Because the
 * offset depends only on elapsed-since-epoch, the tape RESUMES exactly
 * where it would have been after the ticker leaves and re-enters
 * composition — no restart-from-zero on every return to the top of Home.
 * Double math so hours of uptime don't accumulate float drift.
 */
internal fun marqueeOffsetPx(elapsedMs: Long, velocityPxPerSec: Float, tapeWidthPx: Int): Float =
    if (tapeWidthPx <= 0) 0f
    else (((elapsedMs / 1000.0) * velocityPxPerSec) % tapeWidthPx).toFloat()
