package com.stash.feature.community.sessions

import com.google.common.truth.Truth.assertThat
import com.stash.core.model.community.LiveSession
import com.stash.core.model.community.OnAirWindow
import com.stash.core.model.community.Station
import java.time.ZoneId
import java.time.ZonedDateTime
import java.util.Locale
import org.junit.Test

class SessionsUiTest {
    private fun station(id: String, name: String = "Station $id") = Station(id = id, name = name)
    private fun session(id: String) = LiveSession(station = station(id), room = "ROOM0001")
    private fun state(on: Boolean = true, live: List<LiveSession>? = emptyList(), following: List<Station> = emptyList()) =
        SessionsViewModel.UiState(on = on, live = live, following = following)

    // ── The Live list ──────────────────────────────────────────────────────────

    private fun followed(id: String) = session(id).let { it.copy(station = it.station.copy(following = true)) }

    @Test fun `the screen is loading until something is known`() {
        assertThat(sessionsList(SessionsViewModel.UiState())).isEqualTo(SessionsListUi.Loading)
        assertThat(sessionsList(state(live = null))).isEqualTo(SessionsListUi.Loading)
    }

    @Test fun `off, failed and empty each say so`() {
        assertThat(sessionsList(SessionsViewModel.UiState(off = true))).isEqualTo(SessionsListUi.Off)
        assertThat(sessionsList(SessionsViewModel.UiState(failed = true))).isEqualTo(SessionsListUi.Failed)
        assertThat(sessionsList(state(live = null).copy(failed = true))).isEqualTo(SessionsListUi.Failed)
        assertThat(sessionsList(state(live = emptyList()))).isEqualTo(SessionsListUi.Empty)
    }

    @Test fun `the stations you follow come first, then everyone else as ranked`() {
        val live = listOf(session("TOP00001"), followed("MINEFOL1"), session("TOP00002"), followed("MINEFOL2"), session("TOP00003"))
        val ui = sessionsList(state(live = live)) as SessionsListUi.Ready
        // Both keep the server's order.
        assertThat(ui.following.map { it.station.id }).containsExactly("MINEFOL1", "MINEFOL2").inOrder()
        assertThat(ui.everyone.map { it.station.id }).containsExactly("TOP00001", "TOP00002", "TOP00003").inOrder()
    }

    @Test fun `with only followed stations live, there is no empty list under them`() {
        val ui = sessionsList(state(live = listOf(followed("MINEFOL1")))) as SessionsListUi.Ready
        assertThat(ui.following).hasSize(1)
        assertThat(ui.everyone).isEmpty()
    }

    @Test fun `a station's face is its name's first letter or digit`() {
        assertThat(station("AAAAAAAA", "maya's desk radio").initial()).isEqualTo("M")
        assertThat(station("AAAAAAAA", "  “late” night").initial()).isEqualTo("L")
        assertThat(station("AAAAAAAA", "808s only").initial()).isEqualTo("8")
        assertThat(station("AAAAAAAA", "♫♫").initial()).isEqualTo("?")
    }

    private val newYork = ZoneId.of("America/New_York")
    private fun at(day: Int, hour: Int, minute: Int = 0) = ZonedDateTime.of(2026, 11, day, hour, minute, 0, 0, newYork).toInstant().toEpochMilli()

    @Test fun `next on the air is the time alone today, and with its day after that`() {
        val now = at(20, 7) // a Friday morning
        val hour = 3_600_000L
        assertThat(onAirLabel(OnAirWindow(at(20, 8, 30), at(20, 17)), now, newYork, Locale.US)).isEqualTo("8:30 AM")
        assertThat(onAirLabel(OnAirWindow(at(21, 21), at(21, 23)), now, newYork, Locale.US)).isEqualTo("Sat 9:00 PM")
        // The phone's own zone and language, not the host's.
        assertThat(onAirLabel(OnAirWindow(at(20, 8, 30), at(20, 17)), now, ZoneId.of("Europe/Berlin"), Locale.GERMANY)).isEqualTo("14:30")
        // A window in progress, or none: nothing (a station on the air says LIVE).
        assertThat(onAirLabel(OnAirWindow(now - hour, now + hour), now, newYork, Locale.US)).isNull()
        assertThat(onAirLabel(null, now, newYork, Locale.US)).isNull()
    }
}
