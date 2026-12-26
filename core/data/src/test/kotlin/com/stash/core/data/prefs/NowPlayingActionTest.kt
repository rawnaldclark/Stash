package com.stash.core.data.prefs

import org.junit.Assert.assertEquals
import org.junit.Test

class NowPlayingActionTest {

    @Test fun `never saved reads as the default row`() {
        assertEquals(setOf(NowPlayingAction.RADIO, NowPlayingAction.QUEUE), NowPlayingAction.parsePins(null))
    }

    @Test fun `an empty saved set stays empty - the user unpinned everything`() {
        assertEquals(emptySet<NowPlayingAction>(), NowPlayingAction.parsePins(emptySet()))
    }

    @Test fun `unknown names are ignored`() {
        val pins = NowPlayingAction.parsePins(setOf("SHARE", "TELEPORT", "", "share"))
        assertEquals(setOf(NowPlayingAction.SHARE), pins)
    }

    @Test fun `a corrupt oversized set keeps the first MAX_PINS in canonical order`() {
        val all = NowPlayingAction.entries.map { it.name }.toSet()
        val pins = NowPlayingAction.parsePins(all)
        assertEquals(NowPlayingAction.MAX_PINS, pins.size)
        assertEquals(NowPlayingAction.entries.take(NowPlayingAction.MAX_PINS).toSet(), pins)
    }

    // ── the toggle rule ──────────────────────────────────────────────────────────────────────

    @Test fun `toggling pins and unpins`() {
        assertEquals(setOf(NowPlayingAction.RADIO, NowPlayingAction.QUEUE, NowPlayingAction.SHARE),
            NowPlayingAction.togglePin(NowPlayingAction.DefaultPins, NowPlayingAction.SHARE))
        assertEquals(setOf(NowPlayingAction.QUEUE), NowPlayingAction.togglePin(NowPlayingAction.DefaultPins, NowPlayingAction.RADIO))
    }

    @Test fun `a full row refuses another pin but still unpins`() {
        val full = NowPlayingAction.entries.take(NowPlayingAction.MAX_PINS).toSet()
        assertEquals(null, NowPlayingAction.togglePin(full, NowPlayingAction.FLAG_WRONG_MATCH))
        assertEquals(full - NowPlayingAction.RADIO, NowPlayingAction.togglePin(full, NowPlayingAction.RADIO))
    }

    // ── Cast ─────────────────────────────────────────────────────────────────────────────────

    @Test fun `Cast is not pinned by default - the default row is Radio, menu, Queue`() {
        assertEquals(false, NowPlayingAction.CAST in NowPlayingAction.parsePins(null))
    }

    @Test fun `pins saved before Cast was an action read unchanged`() {
        assertEquals(setOf(NowPlayingAction.RADIO, NowPlayingAction.SHARE), NowPlayingAction.parsePins(setOf("RADIO", "SHARE")))
    }

    // ── View Artist ──────────────────────────────────────────────────────────────────────────

    @Test fun `View Artist is saved by its name and sits next to View Album`() {
        assertEquals(setOf(NowPlayingAction.VIEW_ARTIST, NowPlayingAction.SHARE), NowPlayingAction.parsePins(setOf("VIEW_ARTIST", "SHARE")))
        val entries = NowPlayingAction.entries
        assertEquals(entries.indexOf(NowPlayingAction.VIEW_ALBUM) + 1, entries.indexOf(NowPlayingAction.VIEW_ARTIST))
        assertEquals(false, NowPlayingAction.VIEW_ARTIST in NowPlayingAction.DefaultPins)
    }

    @Test fun `every action saved before View Artist existed still reads back`() {
        val before = listOf(
            "CAST", "RADIO", "LYRICS", "QUEUE", "LISTEN_TOGETHER", "SAVE_TO_PLAYLIST", "SHARE",
            "POST_TO_COMMUNITY", "VIEW_ALBUM", "PLAYBACK_SPEED", "STREAM_QUALITY", "DOWNLOAD", "FLAG_WRONG_MATCH",
        )
        before.forEach { name -> assertEquals(name, NowPlayingAction.parsePins(setOf(name)).single().name) }
    }

    // ── Start a session (Listen together and Go live, until 2026-12-26) ──────────────────────

    @Test fun `a saved Go live pin is the session pin now, once even with Listen together beside it`() {
        assertEquals(setOf(NowPlayingAction.LISTEN_TOGETHER, NowPlayingAction.SHARE), NowPlayingAction.parsePins(setOf("GO_LIVE", "SHARE")))
        assertEquals(setOf(NowPlayingAction.LISTEN_TOGETHER), NowPlayingAction.parsePins(setOf("GO_LIVE", "LISTEN_TOGETHER")))
    }

    @Test fun `Cast pins like any action and counts toward the cap`() {
        val four = setOf(NowPlayingAction.RADIO, NowPlayingAction.QUEUE, NowPlayingAction.LYRICS, NowPlayingAction.SHARE)
        val five = NowPlayingAction.togglePin(four, NowPlayingAction.CAST)
        assertEquals(four + NowPlayingAction.CAST, five)
        assertEquals(null, NowPlayingAction.togglePin(five!!, NowPlayingAction.DOWNLOAD))
    }
}
