package com.stash.feature.nowplaying

import android.content.res.Resources
import com.stash.core.data.prefs.NowPlayingAction
import com.stash.core.data.prefs.NowPlayingAction.CAST
import com.stash.core.data.prefs.NowPlayingAction.DOWNLOAD
import com.stash.core.data.prefs.NowPlayingAction.FLAG_WRONG_MATCH
import com.stash.core.data.prefs.NowPlayingAction.LISTEN_TOGETHER
import com.stash.core.data.prefs.NowPlayingAction.LYRICS
import com.stash.core.data.prefs.NowPlayingAction.PLAYBACK_SPEED
import com.stash.core.data.prefs.NowPlayingAction.POST_TO_COMMUNITY
import com.stash.core.data.prefs.NowPlayingAction.QUEUE
import com.stash.core.data.prefs.NowPlayingAction.RADIO
import com.stash.core.data.prefs.NowPlayingAction.SAVE_TO_PLAYLIST
import com.stash.core.data.prefs.NowPlayingAction.SHARE
import com.stash.core.data.prefs.NowPlayingAction.SOUND
import com.stash.core.data.prefs.NowPlayingAction.STREAM_QUALITY
import com.stash.core.data.prefs.NowPlayingAction.VIEW_ALBUM
import com.stash.core.data.prefs.NowPlayingAction.VIEW_ARTIST
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class NowPlayingActionsTest {

    private val resources: Resources by lazy { RuntimeEnvironment.getApplication().resources }

    @Test fun `preview downloads and wrong-match actions for exact SoundCloud uploads stay hidden`() {
        assertFalse(isActionAvailable(DOWNLOAD, ActionContext(isPreview = true)))
        assertFalse(isActionAvailable(FLAG_WRONG_MATCH, ActionContext(isSoundCloudSong = true)))
        assertTrue(isActionAvailable(DOWNLOAD, ActionContext(isSoundCloudSong = true)))
    }

    private val solo = ActionContext()

    /** A phone with Play Services: Cast can show. */
    private val canCast = ActionContext(castSupported = true)

    // ── the default ──────────────────────────────────────────────────────────────────────────

    @Test fun `default row is Radio, then the menu, then Queue`() {
        val row = topRowActions(NowPlayingAction.DefaultPins, solo)
        assertEquals(listOf(RADIO), row.leading)
        assertEquals(listOf(QUEUE), row.trailing)
    }

    @Test fun `default menu keeps the old items in their old order, with Lyrics first`() {
        assertEquals(
            listOf(LYRICS, LISTEN_TOGETHER, SAVE_TO_PLAYLIST, SHARE, VIEW_ALBUM, VIEW_ARTIST, PLAYBACK_SPEED, SOUND, DOWNLOAD, FLAG_WRONG_MATCH),
            menuActions(NowPlayingAction.DefaultPins, solo),
        )
    }

    // ── Go live (Sessions) ───────────────────────────────────────────────────────────────────

    @Test fun `Go live shows only while Sessions is on, right after Listen together`() {
        assertTrue(NowPlayingAction.GO_LIVE !in menuActions(NowPlayingAction.DefaultPins, solo))
        val menu = menuActions(NowPlayingAction.DefaultPins, solo.copy(sessionsOn = true))
        assertEquals(menu.indexOf(LISTEN_TOGETHER) + 1, menu.indexOf(NowPlayingAction.GO_LIVE))
    }

    @Test fun `Go live is for outside a room, and stays while this phone is on the air`() {
        val on = solo.copy(sessionsOn = true)
        // A private room, and someone else's session: it would have to end or leave first.
        assertTrue(!isActionAvailable(NowPlayingAction.GO_LIVE, on.copy(inRoom = true)))
        assertTrue(!isActionAvailable(NowPlayingAction.GO_LIVE, on.copy(inRoom = true, inSession = true)))
        // On the air it reads "On the air".
        assertTrue(isActionAvailable(NowPlayingAction.GO_LIVE, on.copy(inRoom = true, inSession = true, hostingSession = true)))
    }

    @Test fun `a session has its own room, so Listen together isn't offered in one`() {
        assertTrue(isActionAvailable(LISTEN_TOGETHER, solo.copy(inRoom = true)))
        assertTrue(!isActionAvailable(LISTEN_TOGETHER, solo.copy(inRoom = true, inSession = true)))
    }

    @Test fun `the pin editor lists Go live only while Sessions is on, or while it's still pinned`() {
        assertTrue(NowPlayingAction.GO_LIVE !in editableActions(NowPlayingAction.DefaultPins, solo))
        assertTrue(NowPlayingAction.GO_LIVE in editableActions(NowPlayingAction.DefaultPins, solo.copy(sessionsOn = true)))
        assertTrue(NowPlayingAction.GO_LIVE in editableActions(NowPlayingAction.DefaultPins + NowPlayingAction.GO_LIVE, solo))
    }

    // ── order ────────────────────────────────────────────────────────────────────────────────

    @Test fun `pinned icons keep the canonical order whatever order they were pinned in`() {
        val pins = linkedSetOf(DOWNLOAD, QUEUE, SHARE, RADIO, LYRICS)
        val row = topRowActions(pins, solo)
        assertEquals(listOf(RADIO, LYRICS, SHARE, DOWNLOAD), row.leading)
        assertEquals(listOf(QUEUE), row.trailing)
    }

    @Test fun `a pinned item leaves the menu and an unpinned one returns to it`() {
        val pins = setOf(SHARE)
        val menu = menuActions(pins, solo)
        assertFalse(SHARE in menu)
        assertTrue(RADIO in menu)
        assertTrue(QUEUE in menu)
        assertEquals(menu, NowPlayingAction.entries.filter { it in menu }) // canonical order
    }

    @Test fun `with Queue unpinned nothing trails the menu`() {
        assertEquals(emptyList<NowPlayingAction>(), topRowActions(setOf(RADIO), solo).trailing)
    }

    // ── visibility rules ─────────────────────────────────────────────────────────────────────

    @Test fun `in a room Radio, Queue and Speed are hidden pinned or not`() {
        val room = ActionContext(inRoom = true)
        val pins = setOf(RADIO, QUEUE, PLAYBACK_SPEED, SHARE)
        val row = topRowActions(pins, room)
        assertEquals(listOf(SHARE), row.leading)
        assertEquals(emptyList<NowPlayingAction>(), row.trailing)
        val menu = menuActions(emptySet(), room)
        assertFalse(RADIO in menu)
        assertFalse(QUEUE in menu)
        assertFalse(PLAYBACK_SPEED in menu)
        assertTrue(LISTEN_TOGETHER in menu)
    }

    @Test fun `casting hides Speed only`() {
        val cast = ActionContext(casting = true)
        assertFalse(PLAYBACK_SPEED in topRowActions(setOf(PLAYBACK_SPEED, RADIO), cast).leading)
        assertTrue(RADIO in topRowActions(setOf(PLAYBACK_SPEED, RADIO), cast).leading)
        assertFalse(PLAYBACK_SPEED in menuActions(emptySet(), cast))
    }

    @Test fun `Post to Community shows only while Community is on`() {
        assertFalse(POST_TO_COMMUNITY in menuActions(emptySet(), solo))
        assertFalse(POST_TO_COMMUNITY in topRowActions(setOf(POST_TO_COMMUNITY), solo).leading)
        val on = ActionContext(communityAvailable = true)
        assertTrue(POST_TO_COMMUNITY in menuActions(emptySet(), on))
        assertTrue(POST_TO_COMMUNITY in topRowActions(setOf(POST_TO_COMMUNITY), on).leading)
    }

    @Test fun `Streaming quality is a menu row right after Speed while songs stream`() {
        assertEquals(
            listOf(LYRICS, LISTEN_TOGETHER, SAVE_TO_PLAYLIST, SHARE, VIEW_ALBUM, VIEW_ARTIST, PLAYBACK_SPEED, SOUND, STREAM_QUALITY, DOWNLOAD, FLAG_WRONG_MATCH),
            menuActions(NowPlayingAction.DefaultPins, ActionContext(streams = true)),
        )
    }

    @Test fun `Streaming quality stays out of the menu and the row in Download mode`() {
        assertFalse(STREAM_QUALITY in menuActions(emptySet(), solo))
        assertFalse(STREAM_QUALITY in topRowActions(setOf(STREAM_QUALITY), solo).leading)
        // A room or a cast changes nothing: the next song still streams under these switches.
        val streaming = ActionContext(streams = true)
        assertTrue(STREAM_QUALITY in menuActions(emptySet(), streaming.copy(inRoom = true)))
        assertTrue(STREAM_QUALITY in menuActions(emptySet(), streaming.copy(casting = true)))
        assertTrue(STREAM_QUALITY in topRowActions(setOf(STREAM_QUALITY), streaming).leading)
    }

    // ── Play on (Remote v2) ──────────────────────────────────────────────────────────────────

    @Test fun `Play on shows with a linked browser on a phone without Cast, never in a room`() {
        assertFalse(isActionAvailable(CAST, solo))
        val browser = ActionContext(hasBrowser = true)
        assertTrue(isActionAvailable(CAST, browser))
        assertTrue(CAST in editableActions(emptySet(), browser))
        assertFalse(isActionAvailable(CAST, browser.copy(inRoom = true)))
    }

    @Test fun `a browser playing the queue hides Speed and Streaming quality, saying why`() {
        val onBrowser = ActionContext(streams = true, hasBrowser = true, onBrowser = true, casting = true)
        assertFalse(isActionAvailable(PLAYBACK_SPEED, onBrowser))
        assertFalse(isActionAvailable(STREAM_QUALITY, onBrowser))
        assertEquals(R.string.np_hidden_casting, hiddenReason(STREAM_QUALITY, onBrowser))
        assertTrue(isActionAvailable(RADIO, onBrowser))
        assertTrue(isActionAvailable(QUEUE, onBrowser))
    }

    // ── the editor ───────────────────────────────────────────────────────────────────────────

    @Test fun `the editor lists room-hidden actions so they stay editable, with a reason`() {
        val room = ActionContext(inRoom = true)
        val rows = editableActions(NowPlayingAction.DefaultPins, room)
        assertTrue(RADIO in rows)
        assertTrue(PLAYBACK_SPEED in rows)
        assertEquals(R.string.np_hidden_together, hiddenReason(RADIO, room))
        assertEquals(R.string.np_hidden_casting, hiddenReason(PLAYBACK_SPEED, ActionContext(casting = true)))
        assertNull(hiddenReason(SHARE, room))
    }

    @Test fun `the editor lists Streaming quality in Download mode and says why it is hidden`() {
        assertTrue(STREAM_QUALITY in editableActions(emptySet(), solo))
        assertEquals(R.string.np_hidden_download_mode, hiddenReason(STREAM_QUALITY, solo))
        // Download mode is the reason even in a room, not the room.
        assertEquals(R.string.np_hidden_download_mode, hiddenReason(STREAM_QUALITY, ActionContext(inRoom = true)))
        assertNull(hiddenReason(STREAM_QUALITY, ActionContext(streams = true)))
    }

    @Test fun `the editor hides Post to Community while Community is off unless it is still pinned`() {
        assertFalse(POST_TO_COMMUNITY in editableActions(emptySet(), solo))
        assertTrue(POST_TO_COMMUNITY in editableActions(setOf(POST_TO_COMMUNITY), solo))
    }

    // ── the cap (the rule itself lives in core: NowPlayingActionTest / NowPlayingPreferenceTest) ──

    @Test fun `the editor sees the row as full at five pins`() {
        assertFalse(pinsFull(setOf(RADIO, QUEUE, LYRICS, SHARE)))
        assertTrue(pinsFull(setOf(RADIO, QUEUE, LYRICS, SHARE, DOWNLOAD)))
    }

    // ── a pinned Download never deletes ──────────────────────────────────────────────────────

    @Test fun `a pinned Download on a downloaded track is inert`() {
        assertTrue(isInertPinnedTap(DOWNLOAD, ActionContext(isDownloaded = true)))
        assertFalse(isInertPinnedTap(DOWNLOAD, ActionContext(isDownloaded = false)))
        assertFalse(isInertPinnedTap(SHARE, ActionContext(isDownloaded = true)))
    }

    @Test fun `Remove download stays a menu row while Download is pinned`() {
        val pins = setOf(RADIO, QUEUE, DOWNLOAD)
        assertTrue(DOWNLOAD in menuActions(pins, ActionContext(isDownloaded = true)))
        // Not downloaded: the pin downloads, and the menu doesn't repeat it.
        assertFalse(DOWNLOAD in menuActions(pins, ActionContext(isDownloaded = false)))
    }

    // ── fitting the row ──────────────────────────────────────────────────────────────────────

    /** A full row without Cast: Radio, Lyrics, Share, Download and Queue pinned. */
    private val fullRow = topRowActions(setOf(RADIO, LYRICS, SHARE, DOWNLOAD, QUEUE), solo)

    /** A full row with Cast pinned (on a phone that can Cast): Cast, Radio, Lyrics, Share, Queue. */
    private val castRow = topRowActions(setOf(CAST, RADIO, LYRICS, SHARE, QUEUE), canCast)

    /** The row's width on a phone [screenDp] wide: Now Playing keeps 24dp each side. */
    private fun rowWidth(screenDp: Float) = screenDp - 48f

    @Test fun `the default row fits at 48dp on every phone`() {
        for (screen in listOf(320f, 360f, 393f)) {
            val fit = fitTopRow(topRowActions(NowPlayingAction.DefaultPins, canCast), rowWidth(screen))
            assertEquals(listOf(RADIO), fit.row.leading)
            assertEquals(listOf(QUEUE), fit.row.trailing)
            assertEquals(emptyList<NowPlayingAction>(), fit.overflow)
            assertEquals(SLOT_PREFERRED_DP, fit.slotDp, 0f)
        }
    }

    @Test fun `a full row fits whole on a 393dp Pixel 5 and a 360dp phone`() {
        for (screen in listOf(393f, 360f)) {
            val fit = fitTopRow(fullRow, rowWidth(screen))
            assertEquals(listOf(RADIO, LYRICS, SHARE, DOWNLOAD), fit.row.leading)
            assertEquals(emptyList<NowPlayingAction>(), fit.overflow)
            assertFits(fit, rowWidth(screen))
        }
    }

    @Test fun `a full row on a 320dp phone drops the lowest-priority pin into the menu`() {
        val fit = fitTopRow(fullRow, rowWidth(320f))
        assertEquals(listOf(RADIO, LYRICS, SHARE), fit.row.leading)
        assertEquals(listOf(QUEUE), fit.row.trailing)
        assertEquals(listOf(DOWNLOAD), fit.overflow)
        assertFits(fit, rowWidth(320f))
    }

    @Test fun `Display size Largest on a Pixel 5 (about 314dp wide) still keeps Queue`() {
        // 1080px at 550dpi = 314dp; Settings' Largest (540dpi) is 320dp, covered above.
        val fit = fitTopRow(fullRow, rowWidth(314f))
        assertEquals(listOf(QUEUE), fit.row.trailing)
        assertEquals(listOf(RADIO, LYRICS, SHARE), fit.row.leading)
        assertEquals(listOf(DOWNLOAD), fit.overflow)
        assertFits(fit, rowWidth(314f))
    }

    @Test fun `a pinned Cast takes its 48dp and fits with three pins on 393dp and 360dp`() {
        for (screen in listOf(393f, 360f)) {
            val fit = fitTopRow(castRow, rowWidth(screen))
            assertEquals(listOf(CAST, RADIO, LYRICS, SHARE), fit.row.leading)
            assertEquals(emptyList<NowPlayingAction>(), fit.overflow)
            assertFits(fit, rowWidth(screen))
        }
    }

    @Test fun `a pinned Cast leads the priority order, so narrow screens drop the end first`() {
        val at320 = fitTopRow(castRow, rowWidth(320f))
        assertEquals(listOf(CAST, RADIO, LYRICS), at320.row.leading)
        assertEquals(listOf(SHARE), at320.overflow)
        assertFits(at320, rowWidth(320f))
        val at314 = fitTopRow(castRow, rowWidth(314f))
        assertEquals(listOf(CAST, RADIO), at314.row.leading)
        assertEquals(listOf(LYRICS, SHARE), at314.overflow)
        assertEquals(listOf(QUEUE), at314.row.trailing)
        assertFits(at314, rowWidth(314f))
    }

    @Test fun `a wide window shows every pin at 48dp`() {
        val fit = fitTopRow(castRow, rowWidth(600f))
        assertEquals(4, fit.row.leading.size)
        assertEquals(SLOT_PREFERRED_DP, fit.slotDp, 0f)
    }

    @Test fun `overflowed pins come back as ordinary menu rows in canonical order`() {
        val pins = setOf(CAST, RADIO, LYRICS, SHARE, QUEUE)
        val fit = fitTopRow(topRowActions(pins, canCast), rowWidth(314f))
        val menu = menuActions(pins, canCast, fit.overflow)
        assertTrue(LYRICS in menu)
        assertTrue(SHARE in menu)
        assertFalse(CAST in menu)
        assertFalse(QUEUE in menu)
        assertEquals(menu, NowPlayingAction.entries.filter { it in menu })
    }

    // ── Cast ─────────────────────────────────────────────────────────────────────────────────

    @Test fun `by default Cast is a menu row, first, on a phone that can Cast`() {
        val row = topRowActions(NowPlayingAction.DefaultPins, canCast)
        assertFalse(CAST in row.leading)
        assertEquals(CAST, menuActions(NowPlayingAction.DefaultPins, canCast).first())
    }

    @Test fun `Cast shows exactly where its button did - a phone that can Cast, outside a room`() {
        assertFalse(CAST in menuActions(emptySet(), solo)) // no Play Services
        assertFalse(CAST in menuActions(emptySet(), canCast.copy(inRoom = true)))
        assertFalse(CAST in topRowActions(setOf(CAST), canCast.copy(inRoom = true)).leading)
        assertTrue(CAST in topRowActions(setOf(CAST), canCast).leading)
        // Casting itself keeps Cast (it's how you disconnect) and still hides Speed.
        val casting = canCast.copy(casting = true)
        assertTrue(CAST in menuActions(emptySet(), casting))
        assertFalse(PLAYBACK_SPEED in menuActions(emptySet(), casting))
    }

    @Test fun `the editor lists Cast only on a phone that can Cast, unless still pinned`() {
        assertFalse(CAST in editableActions(emptySet(), solo))
        assertTrue(CAST in editableActions(emptySet(), canCast))
        assertTrue(CAST in editableActions(setOf(CAST), solo))
        assertEquals(R.string.np_hidden_no_cast, hiddenReason(CAST, solo))
        assertEquals(R.string.np_hidden_together, hiddenReason(CAST, canCast.copy(inRoom = true)))
    }

    /** Every shrinking slot is at least 44dp, a pinned Cast gets 48dp, and the row fits the width. */
    private fun assertFits(fit: TopRowFit, width: Float) {
        assertTrue("slot ${fit.slotDp} under the 44dp floor", fit.slotDp >= SLOT_MIN_DP)
        val cast = CAST in fit.row.leading
        val slots = 2 + fit.row.size - (if (cast) 1 else 0) // Dismiss + ⋮ + the shown pins
        val used = slots * fit.slotDp + if (cast) CAST_SLOT_DP else 0f
        assertTrue("row needs $used dp of $width", used <= width + 0.001f)
    }


    @Test fun `an All Songs file hides what needs a library row or an online identity, pinned or not`() {
        val ctx = ActionContext(isScannedSong = true, communityAvailable = true, isDownloaded = true)
        val pins = setOf(NowPlayingAction.DOWNLOAD, NowPlayingAction.SHARE, NowPlayingAction.RADIO, NowPlayingAction.QUEUE)
        val shown = topRowActions(pins, ctx).leading + topRowActions(pins, ctx).trailing + menuActions(pins, ctx)
        for (hidden in SCANNED_HIDDEN) {
            assertTrue("$hidden must not show", hidden !in shown)
            assertEquals(R.string.np_hidden_scanned, hiddenReason(hidden, ctx))
        }
        // What still works on a file: its lyrics, the queue, a radio from it, its speed.
        assertTrue(NowPlayingAction.LYRICS in shown)
        assertTrue(NowPlayingAction.QUEUE in shown)
        assertTrue(NowPlayingAction.RADIO in shown)
        assertTrue(NowPlayingAction.PLAYBACK_SPEED in shown)
        // A library song keeps them all.
        assertTrue(SCANNED_HIDDEN.all { isActionAvailable(it, ctx.copy(isScannedSong = false, sessionsOn = true)) })
    }

    // ── View Album / View Artist ─────────────────────────────────────────────────────────────

    @Test fun `View Artist is a menu row right after View Album, and pins like any action`() {
        val menu = menuActions(NowPlayingAction.DefaultPins, solo)
        assertEquals(menu.indexOf(VIEW_ALBUM) + 1, menu.indexOf(VIEW_ARTIST))
        assertEquals(listOf(RADIO, VIEW_ARTIST), topRowActions(setOf(RADIO, VIEW_ARTIST), solo).leading)
        assertTrue(VIEW_ARTIST in editableActions(NowPlayingAction.DefaultPins, solo))
    }

    @Test fun `a song with no album offers no View Album, and one with no artist no View Artist, pinned or not`() {
        val noAlbum = solo.copy(hasAlbum = false)
        assertFalse(VIEW_ALBUM in menuActions(emptySet(), noAlbum))
        assertFalse(VIEW_ALBUM in topRowActions(setOf(VIEW_ALBUM), noAlbum).leading)
        assertTrue(VIEW_ARTIST in menuActions(emptySet(), noAlbum))
        assertEquals(R.string.np_hidden_no_album, hiddenReason(VIEW_ALBUM, noAlbum))

        val noArtist = solo.copy(hasArtist = false)
        assertFalse(VIEW_ARTIST in menuActions(emptySet(), noArtist))
        assertFalse(VIEW_ARTIST in topRowActions(setOf(VIEW_ARTIST), noArtist).leading)
        assertTrue(VIEW_ALBUM in menuActions(emptySet(), noArtist))
        assertEquals(R.string.np_hidden_no_artist, hiddenReason(VIEW_ARTIST, noArtist))
        // In a room the reason is still the song's, not the room's.
        assertEquals(R.string.np_hidden_no_artist, hiddenReason(VIEW_ARTIST, noArtist.copy(inRoom = true)))
    }

    @Test fun `View Album and View Artist stay in a room, on a cast and for a file from your folders`() {
        listOf(ActionContext(inRoom = true), ActionContext(casting = true), ActionContext(isScannedSong = true)).forEach { ctx ->
            assertTrue("$ctx", isActionAvailable(VIEW_ALBUM, ctx))
            assertTrue("$ctx", isActionAvailable(VIEW_ARTIST, ctx))
        }
    }

    @Test fun `View Artist's words come from the screen, its icon is its own`() {
        val v = actionVisual(VIEW_ARTIST, ActionVisualState(viewArtistLabel = "View Artist"), resources)
        assertEquals("View Artist", v.label)
        assertFalse(v.icon == actionVisual(VIEW_ALBUM, ActionVisualState(), resources).icon)
    }

    @Test fun `a cloud song can't be flagged as a wrong match but keeps download and share`() {
        val ctx = ActionContext(isCloudSong = true, communityAvailable = true)
        assertTrue(!isActionAvailable(NowPlayingAction.FLAG_WRONG_MATCH, ctx))
        assertEquals(R.string.np_hidden_cloud, hiddenReason(NowPlayingAction.FLAG_WRONG_MATCH, ctx))
        assertTrue(isActionAvailable(NowPlayingAction.DOWNLOAD, ctx))
        assertTrue(isActionAvailable(NowPlayingAction.SHARE, ctx))
        assertTrue(isActionAvailable(NowPlayingAction.SAVE_TO_PLAYLIST, ctx))
    }
}
