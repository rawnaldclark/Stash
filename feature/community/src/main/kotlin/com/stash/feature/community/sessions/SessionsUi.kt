package com.stash.feature.community.sessions

import com.stash.core.model.community.LiveSession
import com.stash.core.model.community.OnAirWindow
import com.stash.core.model.community.Station
import com.stash.core.model.share.ShareLinks
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.util.Locale

/*
 * What the Sessions lists show, worked out from the view model's state with no Android in it, so the rules are
 * unit-tested (SessionsUiTest). The composables only draw these.
 */

/** What the Community page's Live list shows. */
internal sealed interface SessionsListUi {
    /** Nothing known yet: skeletons. */
    data object Loading : SessionsListUi

    /** Community is off, or the Worker says Sessions is: "Sessions isn't available right now". */
    data object Off : SessionsListUi

    /** Nothing loaded and the last try failed: a card with Retry. */
    data object Failed : SessionsListUi

    /** Nobody's on the air: a card that offers to go live. */
    data object Empty : SessionsListUi

    /** The live stations you follow, then [everyone] else as the Worker ranks them. */
    data class Ready(val following: List<LiveSession>, val everyone: List<LiveSession>) : SessionsListUi
}

/** The Live list from [state]. Both halves keep the Worker's order (best first). */
internal fun sessionsList(state: SessionsViewModel.UiState): SessionsListUi {
    val live = state.live
    return when {
        state.off -> SessionsListUi.Off
        live == null -> if (state.failed) SessionsListUi.Failed else SessionsListUi.Loading
        live.isEmpty() -> SessionsListUi.Empty
        else -> {
            val (following, rest) = live.partition { it.station.following }
            SessionsListUi.Ready(following, rest)
        }
    }
}

/** A station's own face while it's off the air: its name's first letter or digit, as a room's faces show initials. */
internal fun Station.initial(): String = name.trim().firstOrNull { it.isLetterOrDigit() }?.uppercase() ?: "?"

/**
 * When a station is next on the air, as a round card says it: the time alone when [next] starts today ("8:30 AM"),
 * else with its day ("Fri 9:00 PM"), in the phone's [zone] and [locale]. Null without a window, or for one that has
 * started (a station on the air says LIVE instead).
 */
internal fun onAirLabel(next: OnAirWindow?, now: Long, zone: ZoneId, locale: Locale): String? {
    if (next == null || next.start <= now) return null
    val start = Instant.ofEpochMilli(next.start).atZone(zone)
    // Newer locale data puts a narrow no-break space before AM and PM: a plain one reads the same and wraps as text does.
    val time = DateTimeFormatter.ofLocalizedTime(FormatStyle.SHORT).withLocale(locale).format(start)
        .replace(' ', ' ').replace(' ', ' ')
    val today = Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
    return if (start.toLocalDate() == today) time else "${DateTimeFormatter.ofPattern("EEE", locale).format(start)} $time"
}

// ── Your station ──────────────────────────────────────────────────────────────

/**
 * The day in "Go live by Sat 28 Nov or this station and its votes are deleted": when the daily cleanup deletes a
 * station that hasn't been on the air for 7 days ([deleteAt], ms), in the phone's [zone] and [locale]. Null when the
 * Worker didn't say.
 */
internal fun deleteDay(deleteAt: Long?, zone: ZoneId, locale: Locale): String? =
    deleteAt?.let { DateTimeFormatter.ofPattern("EEE d MMM", locale).format(Instant.ofEpochMilli(it).atZone(zone)) }

/** How a station stands with Community, as its owner sees it. */
internal enum class StationStanding {
    FINE,

    /** Hidden from everyone else by votes: "Hidden by votes: only you see it". */
    HIDDEN,

    /** Taken down by a moderator; deleted a day later. */
    REMOVED,
}

internal fun stationStanding(station: Station): StationStanding = when {
    station.removed -> StationStanding.REMOVED
    station.hidden -> StationStanding.HIDDEN
    else -> StationStanding.FINE
}

/** A station's link as its page shows it: "stashfm.app/s/Ab3dEf9h" (the scheme is in what Share sends). */
internal fun stationLinkText(stationId: String): String = ShareLinks.stationUrl(stationId).substringAfter("://")
