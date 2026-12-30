package com.stash.feature.nowplaying.session

import com.stash.core.media.listen.ListenTogetherState
import com.stash.core.media.listen.SessionRole
import com.stash.core.model.community.Station
import com.stash.core.model.listen.RoomProtocol
import com.stash.core.model.listen.SessionInfo
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min

/*
 * A session on Now Playing (the pull-up room, the owner's pick of 2026-12-14; private ones too since 2026-12-26, spec
 * docs/superpowers/specs/2026-12-26-private-sessions-design.md): the session is a layer on the player, not a screen in
 * its place. These are its rules with no Android in them, so each is unit-tested
 * (SessionPlayerUiTest): what the pill between the times says, what the top bar says when the room isn't simply
 * live, what a listener has where the host has the transport, the session's menu, what the open room lists, and the
 * panel's sizes and gestures. The composables (SessionLayer, SessionRoomPanel) only draw these.
 */

/**
 * A private session: friends with the invite, no station and nobody in Community listening. Only the rules below ask,
 * where the two kinds differ; everything else in the room is the same for both.
 */
internal val ListenTogetherState.InRoom.isPrivate: Boolean get() = session == null

// ── The pill between the progress bar's two times ────────────────────────────

internal enum class LivePillUi { NONE, LIVE, BACK_TO_LIVE }

/**
 * LIVE for whoever is with the room, BACK TO LIVE for a listener who paused on this phone (a tap rejoins the host's
 * position). A public session's host is the air itself: LIVE while their music plays, nothing while they are paused
 * (the top bar says why). A private session's host isn't on the air, so they have no pill, nor has a phone in no room.
 */
internal fun livePill(room: ListenTogetherState.InRoom?, playing: Boolean): LivePillUi = when {
    room == null -> LivePillUi.NONE
    !room.isHost -> if (room.pausedLocally) LivePillUi.BACK_TO_LIVE else LivePillUi.LIVE
    room.session != null && playing -> LivePillUi.LIVE
    else -> LivePillUi.NONE
}

// ── What the top bar says when the room isn't simply live ────────────────────

/**
 * One thing the listener should know about the session right now. [offAir]: this phone isn't hearing the room, so
 * the bar drops LIVE and says only this; otherwise the notice follows LIVE in place of the listener count.
 */
internal enum class SessionNotice(val offAir: Boolean) {
    /** The socket is down; playback carries on from the last timeline. */
    RECONNECTING(offAir = true),

    /** The host is paused: nobody hears anything until they press play. */
    HOST_PAUSED(offAir = true),

    /** The room has no song yet (the host hasn't started one). */
    NOTHING_PLAYING(offAir = true),

    /** This phone can't play the room's song. */
    UNAVAILABLE(offAir = true),

    /** This phone has the song; the room holds it until the host's phone has it too. */
    WAITING_FOR_HOST(offAir = true),

    /** The host called the playing song the last one: the session ends when it does. */
    LAST_SONG(offAir = false),

    /** The host's Stash isn't on their screen: requests wait (or play by themselves). */
    HOST_AWAY(offAir = false),

    /** A private session's host dropped out: the music carries on, and after a minute someone else hosts. */
    HOST_GONE(offAir = false),

    /** A guest's copy of the song runs shorter or longer than the room's, so it may be seconds off. */
    OTHER_VERSION(offAir = false),
}

/**
 * The most pressing [SessionNotice], or null when the room is simply live. What stops this phone from hearing the
 * room comes first (the connection, the host's pause, no song, a song it can't play, the wait for the host), then
 * what is about to change (the last song), then what is merely worth knowing (the host is away or gone, another
 * version of the song). The last two are a private session's: a public one ends with its host.
 */
internal fun sessionNotice(room: ListenTogetherState.InRoom, playing: Boolean): SessionNotice? = when {
    room.reconnecting -> SessionNotice.RECONNECTING
    room.isHost && !playing -> SessionNotice.HOST_PAUSED
    room.track == null -> SessionNotice.NOTHING_PLAYING
    room.unavailable -> SessionNotice.UNAVAILABLE
    room.waitingForHost -> SessionNotice.WAITING_FOR_HOST
    room.session?.lastSong == true -> SessionNotice.LAST_SONG
    !room.isHost && room.session?.presence == SessionInfo.AWAY -> SessionNotice.HOST_AWAY
    room.isPrivate && room.members.none { it.id == room.hostId } -> SessionNotice.HOST_GONE
    // The host's copy sets the time, so theirs is never the one that's off.
    room.isPrivate && !room.isHost && room.versionMismatch -> SessionNotice.OTHER_VERSION
    else -> null
}

// ── A listener's controls, where the host has the transport ──────────────────

/** What the wide button beside a listener's pause asks for. */
internal enum class RoomAsk {
    /** "Request a song": the Request sheet. */
    REQUEST,

    /** A co-host's "Requests": the booth's list, to answer. */
    REQUESTS,

    /** The decks are open and this phone isn't on them: "Join the decks". */
    JOIN_DECKS,

    /** On the decks or in their line: "Your pick". */
    DECK_PICK,

    /** A private session whose host lets guests add: "Add a song", straight into Up next. */
    ADD,

    /** A private session where the host approves each song first: "Suggest a song". */
    SUGGEST,
}

/** A listener's row: pause, the wide [ask] button, and for a co-host [skip]. */
internal data class GuestControls(val ask: RoomAsk, val skip: Boolean)

/**
 * A listener's controls in a session, or null for the host, who keeps the player's own transport. The rules are the
 * old room's bar: a co-host answers requests and can skip the song; with the decks open, joining them takes
 * Request's place (any song menu in the app still requests). In a private session a guest adds songs, or suggests them
 * while the host's "Let guests add songs" is off.
 */
internal fun guestControls(room: ListenTogetherState.InRoom): GuestControls? {
    if (room.isHost) return null
    if (room.isPrivate) return GuestControls(if (room.guestsAdd) RoomAsk.ADD else RoomAsk.SUGGEST, skip = false)
    val decks = decksUi(room)
    val ask = when {
        answersRequests(room) -> RoomAsk.REQUESTS
        decks == null -> RoomAsk.REQUEST
        decks.place == DeckPlace.OFF -> RoomAsk.JOIN_DECKS
        else -> RoomAsk.DECK_PICK
    }
    return GuestControls(ask, skip = room.role == SessionRole.COHOST)
}

// ── The session's menu, in the top bar ───────────────────────────────────────

internal enum class SessionMenuItem { FOLLOW, UNFOLLOW, INVITE, LEAVE, END, ABOUT, SONG_OPTIONS, FULL_ART, STANDARD_ART }

/**
 * The top bar's menu: everything the old room's header and its menu offered (Follow was a pill beside the name),
 * and two things of the player's own that its top row holds outside a session: the playing song's options, and
 * the switch between full art and the square cover. Follow only on someone else's station, once it is read; the
 * host ends where a listener leaves; the song's options only while this phone has a song. [fullArt]: full art is
 * out now, or null when the song has no cover to fill the screen with.
 *
 * One order for both kinds: Invite first, and leaving or ending last. A private session's host can leave it to the others
 * as well as end it, once there are others.
 */
internal fun sessionMenu(room: ListenTogetherState.InRoom, station: Station?, hasSong: Boolean, fullArt: Boolean? = null): List<SessionMenuItem> = buildList {
    add(SessionMenuItem.INVITE)
    if (!room.isPrivate && station != null) {
        if (!station.mine && !room.isHost) add(if (station.following) SessionMenuItem.UNFOLLOW else SessionMenuItem.FOLLOW)
        add(SessionMenuItem.ABOUT)
    }
    if (hasSong) add(SessionMenuItem.SONG_OPTIONS)
    if (fullArt != null) add(if (fullArt) SessionMenuItem.STANDARD_ART else SessionMenuItem.FULL_ART)
    // Last, where a slip of the thumb for Invite can't reach them.
    if (!room.isHost || (room.isPrivate && room.members.size > 1)) add(SessionMenuItem.LEAVE)
    if (room.isHost) add(SessionMenuItem.END)
}

// ── What the open room lists ─────────────────────────────────────────────────

/** Where a private session keeps its invite in the open room. */
internal enum class InvitePlace {
    /** Nobody else is here: the first thing in the room. */
    TOP,

    /** Friends are here: the last. */
    FOOT,
}

/** What a private session's guest is told under Up next about adding songs. */
internal enum class GuestSongsNote {
    /** "Your songs go straight in." */
    ADDS,

    /** "Rawn approves each song first." */
    APPROVED,

    /** "Rawn's Stash needs an update to let you add songs." */
    HOST_NEEDS_UPDATE,
}

/**
 * The parts of the open room that come and go with the phone's part in the session and the room's state. The feed,
 * Up next and the crowd are always there.
 */
internal data class RoomSections(
    /** Said in full at the top of the room (the top bar has one line for it). */
    val notice: SessionNotice?,
    /** "Crowd favourite · 9 saved this", once anyone has saved or it became one. */
    val songCrowd: Boolean,
    /** The host's "See all N": everything the room did. */
    val seeAll: Boolean,
    /** A listener's line under Up next: where the host is and what happens to requests. */
    val presence: HostPresence?,
    /**
     * The host's and co-hosts' requests line (Next, Queue, Pass, Auto-accept and the decks' switch behind it). A private
     * session's host has theirs: the guests' suggestions, with "Let guests add songs" behind it.
     */
    val requests: Boolean,
    /** The decks card, while they're open. */
    val decks: Boolean,
    /** Follow, on someone else's station. */
    val follow: Boolean,
    /** The station's card (its line, the vote), once the station is read. */
    val station: Boolean,
    /** The quick phrases: not in a private room on a server from before it had them. */
    val phrases: Boolean = true,
    /** A private session's guest: what happens to the songs they add. */
    val guestSongs: GuestSongsNote? = null,
    /** A private session's invite card. */
    val invite: InvitePlace? = null,
)

internal fun roomSections(
    room: ListenTogetherState.InRoom,
    playing: Boolean,
    activityCount: Int,
    station: Station?,
): RoomSections {
    val answers = answersRequests(room)
    val stats = room.songStats
    return RoomSections(
        notice = sessionNotice(room, playing),
        songCrowd = stats != null && (stats.favourite || stats.saves > 0),
        seeAll = room.isHost && activityCount > 0,
        presence = room.session?.takeIf { !answers }?.let(::hostPresence),
        requests = answers,
        decks = room.decks != null,
        follow = station != null && !station.mine && !room.isHost,
        station = station != null,
        phrases = !room.isPrivate || room.livelyRoom,
        guestSongs = when {
            !room.isPrivate || room.isHost -> null
            room.hostAppOutdated -> GuestSongsNote.HOST_NEEDS_UPDATE
            room.guestsAdd -> GuestSongsNote.ADDS
            else -> GuestSongsNote.APPROVED
        },
        invite = when {
            !room.isPrivate -> null
            room.members.size <= 1 -> InvitePlace.TOP
            else -> InvitePlace.FOOT
        },
    )
}

// ── The quick faces and the floaters ─────────────────────────────────────────

/**
 * The faces on the closed room's peek, one tap each; the rest are in the open room. Short ones, so four fit a
 * phone's width. All of [com.stash.core.model.listen.RoomProtocol.FACES], none of them a big one.
 */
internal val QUICK_FACES: List<String> = listOf("k:love", "k:yay", "k:cool", "k:bear")

/** The faces the room takes, the quick ones first: all of them, or the six emoji on a server from before private rooms had faces. */
internal fun roomFaces(room: ListenTogetherState.InRoom): List<String> =
    if (room.isPrivate && !room.livelyRoom) RoomProtocol.EMOJI else QUICK_FACES + RoomProtocol.FACES.filter { it !in QUICK_FACES }

/**
 * Where across the cover floater [id] rises, 0 (the leading edge) to 1: the mockup's spread, which walks the width
 * so that faces sent together don't climb on top of each other.
 */
internal fun floatLane(id: Long): Float = Math.floorMod(id * 67L, 210L) / 210f

/** A small cover is climbed to six tenths. */
private const val RISE_OF_COVER = 0.6f

/**
 * How far a face rises over a cover [coverHeight] tall, px: at most [max]. Never past the cover's own top edge, which is
 * [above] over where the face starts: a room pulled up leaves only the cover's top showing, and over that is the top bar.
 */
internal fun floatRise(max: Float, coverHeight: Float, above: Float): Float =
    min(min(max, coverHeight * RISE_OF_COVER), above).coerceAtLeast(0f)

// ── The panel's sizes and gestures ───────────────────────────────────────────

/** The pull-up room's numbers, in dp. The panel's header is laid out from the same constants. */
internal object RoomPanelMath {
    /** The header's rows: the drag handle, who's here with the latest line, the quick faces, and the gaps. */
    const val HANDLE_DP = 20f
    const val ROW_DP = 48f
    const val GAP_DP = 8f
    const val FACES_DP = 48f
    const val FOOT_DP = 12f

    /** The closed room: handle, the line, the quick faces. The mockup's 138, on 48 dp touch targets. */
    const val PEEK_DP = HANDLE_DP + ROW_DP + GAP_DP + FACES_DP + FOOT_DP

    /** On a short screen, or with large text, the peek is the handle and the line: the faces come up with the room. */
    const val PEEK_COMPACT_DP = HANDLE_DP + ROW_DP + GAP_DP

    private const val COMPACT_BELOW_DP = 700
    private const val COMPACT_FONT_SCALE = 1.3f

    /** The open room takes this share of the screen's height (the mockup's 600 of 844). */
    private const val OPEN_SHARE = 0.71f

    /** This much under the status bar always stays clear of the open room: the top bar, and the cover's top with it. */
    private const val TOP_KEEP_DP = 64f

    /** A short screen's room still opens this tall when the screen has it (landscape: all but [TOP_KEEP_DP]). */
    private const val OPEN_MIN_DP = 440f

    private const val SIDE_DP = 20f
    private const val QUICK_FACE_DP = 58f

    /** A release faster than this goes the way it was moving, wherever the panel is. */
    const val FLING_DP_S = 500f

    /** The player behind the open room dims by this much. */
    const val SCRIM_ALPHA = 0.35f

    /**
     * Whether the peek leaves out the quick faces: a short screen (a 640 dp phone has about 150 dp left for a square
     * cover even so), or text large enough that the lines above need the height.
     */
    fun compact(screenHeightDp: Int, fontScale: Float): Boolean = screenHeightDp < COMPACT_BELOW_DP || largeText(fontScale)

    /** Text large enough that the room's rows drop what they can: the faces from the peek, a second face, "Room". */
    fun largeText(fontScale: Float): Boolean = fontScale >= COMPACT_FONT_SCALE

    /** The closed room's height above the navigation bar: what Now Playing's own layout gives up at its foot. */
    fun peekDp(screenHeightDp: Int, fontScale: Float): Float =
        if (compact(screenHeightDp, fontScale)) PEEK_COMPACT_DP else PEEK_DP

    /**
     * The open room's height, the navigation bar's inset included: [OPEN_SHARE] of the screen, more on a short one
     * (up to [OPEN_MIN_DP]), and never past [TOP_KEEP_DP] under the status bar. Always taller than the peek.
     */
    fun openDp(heightDp: Float, topInsetDp: Float, navInsetDp: Float, peekDp: Float): Float {
        val ceiling = heightDp - topInsetDp - TOP_KEEP_DP
        val wanted = max(heightDp * OPEN_SHARE, min(ceiling, OPEN_MIN_DP))
        return min(wanted, ceiling).coerceAtLeast(peekDp + navInsetDp + 1f)
    }

    /** How many quick faces fit the row beside the "all reactions" button: four on a phone, down to two. */
    fun quickFaces(widthDp: Float, fontScale: Float): Int {
        val row = widthDp - 2 * SIDE_DP - FACES_DP
        val each = QUICK_FACE_DP * max(fontScale, 1f) + GAP_DP
        return floor(row / each).toInt().coerceIn(2, QUICK_FACES.size)
    }

    /** How many listeners' faces sit beside the host's on the peek: fewer where the line needs the width. */
    fun peekFaces(widthDp: Float, fontScale: Float): Int = if (widthDp < 340f || largeText(fontScale)) 1 else 2

    /**
     * Whether a vertical drag that began on the room is the room's. [dyDown]: the finger's movement so far, + down;
     * [fraction]: 0 the peek, 1 the open room. A closed room takes only an upward drag: a downward one is left for
     * the player sheet under it, which closes the player, so the two drags never pull against each other.
     */
    fun takesDrag(dyDown: Float, fraction: Float): Boolean = fraction > 0f || dyDown < 0f

    /** Where a released panel goes: with a fling, the fling's way; otherwise to the nearer end. */
    fun settlesOpen(fraction: Float, velocityUpDpS: Float): Boolean =
        if (abs(velocityUpDpS) >= FLING_DP_S) velocityUpDpS > 0f else fraction >= 0.5f
}
