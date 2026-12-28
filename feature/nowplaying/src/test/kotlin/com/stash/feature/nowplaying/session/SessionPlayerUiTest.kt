package com.stash.feature.nowplaying.session

import com.google.common.truth.Truth.assertThat
import com.stash.core.media.listen.ListenTogetherState
import com.stash.core.media.listen.SessionRole
import com.stash.core.model.community.Station
import com.stash.core.model.listen.DeckSeat
import com.stash.core.model.listen.DecksInfo
import com.stash.core.model.listen.RoomMember
import com.stash.core.model.listen.RoomProtocol
import com.stash.core.model.listen.SessionInfo
import com.stash.core.model.listen.SongStats
import com.stash.core.model.share.SharedTrack
import com.stash.feature.nowplaying.ui.NpSpacingDefaults
import org.junit.Test

/** A session on Now Playing, as rules ([livePill], [sessionNotice], [guestControls], [sessionMenu], [roomSections], [RoomPanelMath]). */
class SessionPlayerUiTest {

    private val song = SharedTrack("Redbone", "Childish Gambino")

    private fun room(
        role: SessionRole? = SessionRole.LISTENER,
        session: SessionInfo? = SessionInfo("St4tion1", listeners = 14),
        track: SharedTrack? = song,
        decks: DecksInfo? = null,
        stats: SongStats? = null,
    ) = ListenTogetherState.InRoom(
        code = "K7QA2PXM", url = "u", myId = "me", isHost = role == SessionRole.HOST,
        hostId = if (role == SessionRole.HOST) "me" else "h",
        members = listOf(RoomMember("h", "Maya"), RoomMember("me", "Rawn"), RoomMember("b", "Ben")),
        suggestions = emptyList(), track = track, session = session, role = role, decks = decks, songStats = stats,
    )

    private val guest = room()
    private val cohost = room(role = SessionRole.COHOST)
    private val host = room(role = SessionRole.HOST)

    /** A private session, as a guest and as its host. */
    private val friend = room(role = null, session = null)
    private val friendHost = friend.copy(isHost = true, hostId = "me", members = friend.members.filter { it.id != "h" })

    // ── LIVE / BACK TO LIVE ─────────────────────────────────────────────

    @Test fun `a listener's pill says LIVE with the room, and BACK TO LIVE once they pause on this phone`() {
        assertThat(livePill(guest, playing = true)).isEqualTo(LivePillUi.LIVE)
        // Their pause is this phone's alone: the player stops, the room marks it, and the pill offers the way back.
        assertThat(livePill(guest.copy(pausedLocally = true), playing = false)).isEqualTo(LivePillUi.BACK_TO_LIVE)
        // A stream that stalls is not a pause: the pill still says LIVE.
        assertThat(livePill(guest, playing = false)).isEqualTo(LivePillUi.LIVE)
        assertThat(livePill(cohost.copy(pausedLocally = true), playing = false)).isEqualTo(LivePillUi.BACK_TO_LIVE)
    }

    @Test fun `a session's host is LIVE while their music plays and has no pill while paused`() {
        assertThat(livePill(host, playing = true)).isEqualTo(LivePillUi.LIVE)
        assertThat(livePill(host, playing = false)).isEqualTo(LivePillUi.NONE)
        // Never BACK TO LIVE: the host has nobody to catch up with.
        assertThat(livePill(host.copy(pausedLocally = true), playing = false)).isEqualTo(LivePillUi.NONE)
    }

    @Test fun `a private room keeps its pill for a listener only, and no room has none`() {
        val listener = room(role = null, session = null)
        assertThat(livePill(listener, playing = true)).isEqualTo(LivePillUi.LIVE)
        assertThat(livePill(listener.copy(pausedLocally = true), playing = false)).isEqualTo(LivePillUi.BACK_TO_LIVE)
        assertThat(livePill(listener.copy(isHost = true, hostId = "me"), playing = true)).isEqualTo(LivePillUi.NONE)
        assertThat(livePill(null, playing = true)).isEqualTo(LivePillUi.NONE)
    }

    // ── The top bar's notice ────────────────────────────────────────────

    @Test fun `a room that is simply live has nothing to say`() {
        assertThat(sessionNotice(guest, playing = true)).isNull()
        assertThat(sessionNotice(host, playing = true)).isNull()
        // A listener's own pause is the pill's to say, not the bar's.
        assertThat(sessionNotice(guest.copy(pausedLocally = true), playing = false)).isNull()
    }

    @Test fun `each state of the room has its notice`() {
        assertThat(sessionNotice(guest.copy(reconnecting = true), true)).isEqualTo(SessionNotice.RECONNECTING)
        assertThat(sessionNotice(host, playing = false)).isEqualTo(SessionNotice.HOST_PAUSED)
        assertThat(sessionNotice(room(track = null), true)).isEqualTo(SessionNotice.NOTHING_PLAYING)
        assertThat(sessionNotice(guest.copy(unavailable = true), true)).isEqualTo(SessionNotice.UNAVAILABLE)
        assertThat(sessionNotice(guest.copy(waitingForHost = true), true)).isEqualTo(SessionNotice.WAITING_FOR_HOST)
        assertThat(sessionNotice(room(session = SessionInfo("s", lastSong = true)), true)).isEqualTo(SessionNotice.LAST_SONG)
        assertThat(sessionNotice(room(session = SessionInfo("s", presence = SessionInfo.AWAY)), true)).isEqualTo(SessionNotice.HOST_AWAY)
    }

    @Test fun `what stops this phone hearing the room is said before what is merely coming`() {
        val ending = SessionInfo("s", lastSong = true, presence = SessionInfo.AWAY)
        assertThat(sessionNotice(room(session = ending).copy(reconnecting = true, unavailable = true), true)).isEqualTo(SessionNotice.RECONNECTING)
        assertThat(sessionNotice(room(session = ending).copy(unavailable = true), true)).isEqualTo(SessionNotice.UNAVAILABLE)
        // The last song outranks the host being away.
        assertThat(sessionNotice(room(session = ending), true)).isEqualTo(SessionNotice.LAST_SONG)
        // The host's own app is on their screen: they are never told they're away.
        assertThat(sessionNotice(room(role = SessionRole.HOST, session = SessionInfo("s", presence = SessionInfo.AWAY)), true)).isNull()
        // Only the notices that mean this phone hears nothing take LIVE off the bar.
        assertThat(SessionNotice.entries.filter { !it.offAir }).containsExactly(
            SessionNotice.LAST_SONG, SessionNotice.HOST_AWAY, SessionNotice.HOST_GONE, SessionNotice.OTHER_VERSION,
        )
    }

    @Test fun `a private session says when its host dropped out, and when this phone plays another version`() {
        assertThat(sessionNotice(friend, true)).isNull()
        val gone = friend.copy(members = friend.members.filter { it.id != "h" })
        assertThat(sessionNotice(gone, true)).isEqualTo(SessionNotice.HOST_GONE)
        assertThat(sessionNotice(friend.copy(versionMismatch = true), true)).isEqualTo(SessionNotice.OTHER_VERSION)
        assertThat(sessionNotice(gone.copy(versionMismatch = true), true)).isEqualTo(SessionNotice.HOST_GONE)
        // The room keeps the host's time, so the host is never told theirs is the other version.
        assertThat(sessionNotice(friendHost.copy(versionMismatch = true), true)).isNull()
        // This phone's own trouble still comes first.
        assertThat(sessionNotice(gone.copy(unavailable = true), true)).isEqualTo(SessionNotice.UNAVAILABLE)
        // A public session ends with its host, and its bar has the count to say.
        assertThat(sessionNotice(guest.copy(members = guest.members.filter { it.id != "h" }, versionMismatch = true), true)).isNull()
    }

    // ── A listener's controls ───────────────────────────────────────────

    @Test fun `the host keeps the transport, a listener gets pause and Request`() {
        assertThat(guestControls(host)).isNull()
        assertThat(guestControls(guest)).isEqualTo(GuestControls(RoomAsk.REQUEST, skip = false))
    }

    @Test fun `a private session's guest adds songs, or suggests them while the host approves each one`() {
        assertThat(guestControls(friend)).isEqualTo(GuestControls(RoomAsk.SUGGEST, skip = false))
        assertThat(guestControls(friend.copy(guestsAdd = true))).isEqualTo(GuestControls(RoomAsk.ADD, skip = false))
        assertThat(guestControls(friendHost)).isNull()
    }

    @Test fun `a co-host answers requests and can skip`() {
        assertThat(guestControls(cohost)).isEqualTo(GuestControls(RoomAsk.REQUESTS, skip = true))
        // Open decks change nothing for them: the booth's list is still theirs.
        assertThat(guestControls(room(role = SessionRole.COHOST, decks = DecksInfo()))).isEqualTo(GuestControls(RoomAsk.REQUESTS, skip = true))
    }

    @Test fun `with the decks open, joining them takes Request's place`() {
        assertThat(guestControls(room(decks = DecksInfo()))!!.ask).isEqualTo(RoomAsk.JOIN_DECKS)
        assertThat(guestControls(room(decks = DecksInfo(djs = listOf(DeckSeat("me", ready = true)))))!!.ask).isEqualTo(RoomAsk.DECK_PICK)
        assertThat(guestControls(room(decks = DecksInfo(line = listOf("b", "me"))))!!.ask).isEqualTo(RoomAsk.DECK_PICK)
    }

    // ── The session's menu ──────────────────────────────────────────────

    private val maya = Station(id = "MAYA0001", name = "Maya's Desk Radio", vibe = "late-night r&b")

    @Test fun `a listener's menu invites, follows, tells about the station, opens the song's options and leaves`() {
        assertThat(sessionMenu(guest, maya, hasSong = true)).containsExactly(
            SessionMenuItem.INVITE, SessionMenuItem.FOLLOW, SessionMenuItem.ABOUT, SessionMenuItem.SONG_OPTIONS, SessionMenuItem.LEAVE,
        ).inOrder()
        assertThat(sessionMenu(guest, maya.copy(following = true), hasSong = true)[1]).isEqualTo(SessionMenuItem.UNFOLLOW)
    }

    @Test fun `the host ends instead of leaving and can't follow their own station`() {
        assertThat(sessionMenu(host, maya.copy(mine = true), hasSong = true)).containsExactly(
            SessionMenuItem.INVITE, SessionMenuItem.ABOUT, SessionMenuItem.SONG_OPTIONS, SessionMenuItem.END,
        ).inOrder()
    }

    @Test fun `a private session's menu has the same order, and its host can leave it to the others or end it`() {
        assertThat(sessionMenu(friend, station = null, hasSong = true)).containsExactly(
            SessionMenuItem.INVITE, SessionMenuItem.SONG_OPTIONS, SessionMenuItem.LEAVE,
        ).inOrder()
        assertThat(sessionMenu(friendHost, station = null, hasSong = false)).containsExactly(
            SessionMenuItem.INVITE, SessionMenuItem.LEAVE, SessionMenuItem.END,
        ).inOrder()
        // Alone there is nobody to leave it to.
        val alone = friendHost.copy(members = listOf(RoomMember("me", "Rawn")))
        assertThat(sessionMenu(alone, station = null, hasSong = false)).containsExactly(SessionMenuItem.INVITE, SessionMenuItem.END).inOrder()
    }

    @Test fun `until the station is read, and with no song on this phone, the menu still leaves and invites`() {
        assertThat(sessionMenu(guest, station = null, hasSong = false)).containsExactly(SessionMenuItem.INVITE, SessionMenuItem.LEAVE).inOrder()
    }

    @Test fun `the menu switches full art, which has no button in a session's top row`() {
        assertThat(sessionMenu(guest, maya, hasSong = true, fullArt = true)).contains(SessionMenuItem.STANDARD_ART)
        assertThat(sessionMenu(host, maya, hasSong = true, fullArt = false)).contains(SessionMenuItem.FULL_ART)
        // A song with no cover to fill the screen with: nothing to switch.
        val none = sessionMenu(guest, maya, hasSong = true, fullArt = null)
        assertThat(none).containsNoneOf(SessionMenuItem.FULL_ART, SessionMenuItem.STANDARD_ART)
    }

    // ── The open room ───────────────────────────────────────────────────

    @Test fun `a listener's room has the host's whereabouts and Follow, never the booth's parts`() {
        val sections = roomSections(guest, playing = true, activityCount = 9, station = maya)
        assertThat(sections).isEqualTo(
            RoomSections(
                notice = null, songCrowd = false, seeAll = false, presence = HostPresence.BOOTH,
                requests = false, decks = false, follow = true, station = true,
            ),
        )
        val away = room(session = SessionInfo("s", presence = SessionInfo.AWAY, autoAccept = true))
        assertThat(roomSections(away, true, 0, maya).presence).isEqualTo(HostPresence.AWAY_AUTO)
        assertThat(roomSections(away, true, 0, maya).notice).isEqualTo(SessionNotice.HOST_AWAY)
    }

    @Test fun `the host's room has the requests, See all once something happened, and no Follow`() {
        val mine = maya.copy(mine = true)
        val quiet = roomSections(host, playing = true, activityCount = 0, station = mine)
        assertThat(quiet).isEqualTo(
            RoomSections(
                notice = null, songCrowd = false, seeAll = false, presence = null,
                requests = true, decks = false, follow = false, station = true,
            ),
        )
        assertThat(roomSections(host, true, activityCount = 3, station = mine).seeAll).isTrue()
        assertThat(roomSections(host, playing = false, activityCount = 0, station = mine).notice).isEqualTo(SessionNotice.HOST_PAUSED)
    }

    @Test fun `a co-host has the requests but neither See all nor the host's whereabouts`() {
        val sections = roomSections(cohost, true, activityCount = 5, station = maya)
        assertThat(sections.requests).isTrue()
        assertThat(sections.seeAll).isFalse()
        assertThat(sections.presence).isNull()
        assertThat(sections.follow).isTrue()
    }

    @Test fun `the decks, the song's crowd line and the station's card show only when there is something to show`() {
        assertThat(roomSections(room(decks = DecksInfo()), true, 0, maya).decks).isTrue()
        assertThat(roomSections(room(stats = SongStats(trackKey = 3, reactions = 4)), true, 0, maya).songCrowd).isFalse()
        assertThat(roomSections(room(stats = SongStats(trackKey = 3, saves = 2)), true, 0, maya).songCrowd).isTrue()
        assertThat(roomSections(room(stats = SongStats(trackKey = 3, favourite = true)), true, 0, maya).songCrowd).isTrue()
        val unread = roomSections(guest, true, 0, station = null)
        assertThat(unread.station).isFalse()
        assertThat(unread.follow).isFalse()
    }

    @Test fun `a private session's room has its invite, and tells a guest what happens to their songs`() {
        val lively = friend.copy(livelyRoom = true, guestsAdd = true)
        assertThat(roomSections(lively, playing = true, activityCount = 9, station = null)).isEqualTo(
            RoomSections(
                notice = null, songCrowd = false, seeAll = false, presence = null, requests = false, decks = false, follow = false,
                station = false, phrases = true, guestSongs = GuestSongsNote.ADDS, invite = InvitePlace.FOOT,
            ),
        )
        assertThat(roomSections(friend, true, 0, null).guestSongs).isEqualTo(GuestSongsNote.APPROVED)
        assertThat(roomSections(friend.copy(hostAppOutdated = true), true, 0, null).guestSongs).isEqualTo(GuestSongsNote.HOST_NEEDS_UPDATE)
        // The host answers the guests' songs instead, and has the invite first while nobody else is here.
        val mine = roomSections(friendHost, true, 0, null)
        assertThat(mine.requests).isTrue()
        assertThat(mine.guestSongs).isNull()
        assertThat(mine.invite).isEqualTo(InvitePlace.FOOT)
        assertThat(roomSections(friendHost.copy(members = listOf(RoomMember("me", "Rawn"))), true, 0, null).invite).isEqualTo(InvitePlace.TOP)
        // A public session's invite is in its menu.
        assertThat(roomSections(guest, true, 0, maya).invite).isNull()
    }

    @Test fun `on a server from before private faces, the room offers the six emoji and no phrases`() {
        assertThat(roomSections(friend, true, 0, null).phrases).isFalse()
        assertThat(roomFaces(friend)).isEqualTo(RoomProtocol.EMOJI)
        val lively = friend.copy(livelyRoom = true)
        assertThat(roomSections(lively, true, 0, null).phrases).isTrue()
        assertThat(roomFaces(lively)).isEqualTo(roomFaces(guest))
        // Every face once, the quick ones first.
        assertThat(roomFaces(guest).take(4)).isEqualTo(QUICK_FACES)
        assertThat(roomFaces(guest)).containsExactlyElementsIn(RoomProtocol.FACES)
        assertThat(roomSections(guest, true, 0, maya).phrases).isTrue()
    }

    // ── Starting one ────────────────────────────────────────────────────

    @Test fun `public is there to pick only while Community is on and the server offers sessions`() {
        assertThat(publicStart(communityOn = true, available = true)).isEqualTo(PublicStart.READY)
        assertThat(publicStart(communityOn = false, available = false)).isEqualTo(PublicStart.COMMUNITY_OFF)
        assertThat(publicStart(communityOn = true, available = false)).isEqualTo(PublicStart.UNAVAILABLE)
    }

    // ── The quick faces and the floaters ────────────────────────────────

    @Test fun `the quick faces are four of the room's faces, none a big one`() {
        assertThat(QUICK_FACES).hasSize(4)
        assertThat(QUICK_FACES.toSet()).hasSize(4)
        assertThat(RoomProtocol.FACES).containsAtLeastElementsIn(QUICK_FACES)
        assertThat(QUICK_FACES.any(::isBigFace)).isFalse()
    }

    @Test fun `floaters spread across the cover and never leave it`() {
        val lanes = (0L until 40L).map(::floatLane)
        assertThat(lanes.all { it >= 0f && it < 1f }).isTrue()
        // Faces sent one after another start well apart, so they don't climb on top of each other.
        assertThat(lanes.zipWithNext().all { (a, b) -> kotlin.math.abs(a - b) > 0.2f }).isTrue()
        assertThat(lanes.take(6).toSet()).hasSize(6)
    }

    @Test fun `a face rises up to 230 dp, less over a small cover, and never past what a raised room leaves of one`() {
        assertThat(floatRise(max = 230f, coverHeight = 390f, above = 340f)).isEqualTo(230f)
        assertThat(floatRise(max = 230f, coverHeight = 200f, above = 150f)).isWithin(0.01f).of(120f)
        // The open room leaves the cover's top: a face stops there, short of the top bar's "PRIVATE".
        assertThat(floatRise(max = 230f, coverHeight = 330f, above = 107f)).isEqualTo(107f)
        // Less than a face's height left: it fades where it starts.
        assertThat(floatRise(max = 230f, coverHeight = 330f, above = -12f)).isEqualTo(0f)
    }

    // ── The panel ───────────────────────────────────────────────────────

    @Test fun `the peek is the mockup's on a phone, and the handle and the line on a short screen or with large text`() {
        assertThat(RoomPanelMath.PEEK_DP).isEqualTo(136f)
        assertThat(RoomPanelMath.PEEK_COMPACT_DP).isEqualTo(76f)
        assertThat(RoomPanelMath.peekDp(screenHeightDp = 844, fontScale = 1f)).isEqualTo(136f)
        assertThat(RoomPanelMath.peekDp(screenHeightDp = 640, fontScale = 1f)).isEqualTo(76f)
        assertThat(RoomPanelMath.peekDp(screenHeightDp = 360, fontScale = 1f)).isEqualTo(76f) // landscape
        assertThat(RoomPanelMath.peekDp(screenHeightDp = 844, fontScale = 1.3f)).isEqualTo(76f)
        assertThat(RoomPanelMath.peekDp(screenHeightDp = 844, fontScale = 1.15f)).isEqualTo(136f)
    }

    @Test fun `on a 640 dp screen the session's foot costs the cover no more than the Up next line gave back plus 34 dp`() {
        // In a session Now Playing drops its Up next line (the room has Up next) and stands on the closed room instead.
        val givenBack = NpSpacingDefaults.UP_NEXT_HEIGHT_DP + NpSpacingDefaults.CONTROLS_TO_UP_NEXT_DP
        val cost = RoomPanelMath.peekDp(640, 1f) - givenBack
        assertThat(cost).isAtMost(34f)
        // The full peek on that screen would cost 94, all of it out of the cover.
        assertThat(RoomPanelMath.PEEK_DP - givenBack).isEqualTo(94f)
    }

    @Test fun `the open room leaves the cover's top in sight and is always taller than the peek`() {
        // The mockup's phone: 600 of 844.
        assertThat(RoomPanelMath.openDp(heightDp = 844f, topInsetDp = 47f, navInsetDp = 24f, peekDp = 136f)).isWithin(1f).of(599f)
        // A short phone: 71% of it, which still leaves the top bar and the cover's top.
        val short = RoomPanelMath.openDp(heightDp = 640f, topInsetDp = 24f, navInsetDp = 24f, peekDp = 76f)
        assertThat(short).isWithin(1f).of(454f)
        assertThat(640f - short).isAtLeast(24f + 64f)
        // Landscape: everything under the top bar.
        assertThat(RoomPanelMath.openDp(heightDp = 360f, topInsetDp = 24f, navInsetDp = 0f, peekDp = 76f)).isEqualTo(272f)
        // A window too small for both: still a room to pull up.
        assertThat(RoomPanelMath.openDp(heightDp = 200f, topInsetDp = 24f, navInsetDp = 48f, peekDp = 76f)).isEqualTo(125f)
    }

    @Test fun `four quick faces fit a phone, fewer a narrow one or large text`() {
        assertThat(RoomPanelMath.quickFaces(widthDp = 360f, fontScale = 1f)).isEqualTo(4)
        assertThat(RoomPanelMath.quickFaces(widthDp = 412f, fontScale = 1f)).isEqualTo(4)
        assertThat(RoomPanelMath.quickFaces(widthDp = 900f, fontScale = 1f)).isEqualTo(4)
        assertThat(RoomPanelMath.quickFaces(widthDp = 320f, fontScale = 1f)).isEqualTo(3)
        assertThat(RoomPanelMath.quickFaces(widthDp = 360f, fontScale = 1.3f)).isEqualTo(3)
        assertThat(RoomPanelMath.quickFaces(widthDp = 360f, fontScale = 2f)).isEqualTo(2)
        assertThat(RoomPanelMath.quickFaces(widthDp = 200f, fontScale = 2f)).isEqualTo(2)
        assertThat(RoomPanelMath.peekFaces(widthDp = 360f, fontScale = 1f)).isEqualTo(2)
        assertThat(RoomPanelMath.peekFaces(widthDp = 320f, fontScale = 1f)).isEqualTo(1)
        assertThat(RoomPanelMath.peekFaces(widthDp = 412f, fontScale = 1.5f)).isEqualTo(1)
        assertThat(RoomPanelMath.largeText(1.29f)).isFalse()
        assertThat(RoomPanelMath.largeText(1.3f)).isTrue()
    }

    @Test fun `a closed room takes an upward drag and leaves a downward one to the player sheet`() {
        assertThat(RoomPanelMath.takesDrag(dyDown = -12f, fraction = 0f)).isTrue()
        assertThat(RoomPanelMath.takesDrag(dyDown = 12f, fraction = 0f)).isFalse()
        // Open, or on its way: both directions are the room's, so the player never closes under an open room.
        assertThat(RoomPanelMath.takesDrag(dyDown = 12f, fraction = 1f)).isTrue()
        assertThat(RoomPanelMath.takesDrag(dyDown = 12f, fraction = 0.1f)).isTrue()
        assertThat(RoomPanelMath.takesDrag(dyDown = -12f, fraction = 1f)).isTrue()
    }

    @Test fun `a released panel follows a fling, else goes to the nearer end`() {
        assertThat(RoomPanelMath.settlesOpen(fraction = 0.1f, velocityUpDpS = 800f)).isTrue()
        assertThat(RoomPanelMath.settlesOpen(fraction = 0.9f, velocityUpDpS = -800f)).isFalse()
        assertThat(RoomPanelMath.settlesOpen(fraction = 0.6f, velocityUpDpS = -100f)).isTrue()
        assertThat(RoomPanelMath.settlesOpen(fraction = 0.4f, velocityUpDpS = 100f)).isFalse()
        assertThat(RoomPanelMath.settlesOpen(fraction = 0.5f, velocityUpDpS = 0f)).isTrue()
    }
}
