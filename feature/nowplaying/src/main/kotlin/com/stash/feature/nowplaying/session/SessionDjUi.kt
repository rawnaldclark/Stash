package com.stash.feature.nowplaying.session

import com.stash.core.media.listen.ListenTogetherState
import com.stash.core.media.listen.SessionRole
import com.stash.core.model.listen.SessionInfo
import com.stash.core.model.share.SharedTrack

/**
 * The words and lists of a session's requests (Sessions step 3), worked out from the room with no screen in them, so
 * the rules are tested as plain functions.
 */

/** The most requests one listener can have waiting: the room's own rule, said on the sheet ("2 of 3"). */
internal const val MAX_WAITING = 3

/** Where the host is, as a listener's Request sheet says it. */
internal enum class HostPresence {
    /** "Maya is in the booth and sees requests." */
    BOOTH,

    /** "Maya is away. Requests wait." */
    AWAY_WAIT,

    /** "Maya is away. Requests play automatically." */
    AWAY_AUTO,

    /** In the booth with Auto-accept on: "Requests play automatically." */
    BOOTH_AUTO,
}

internal fun hostPresence(session: SessionInfo): HostPresence = when {
    session.presence == SessionInfo.AWAY && session.autoAccept -> HostPresence.AWAY_AUTO
    session.presence == SessionInfo.AWAY -> HostPresence.AWAY_WAIT
    session.autoAccept -> HostPresence.BOOTH_AUTO
    else -> HostPresence.BOOTH
}

/** The host's name as the room knows it, or null. */
internal fun hostName(room: ListenTogetherState.InRoom): String? =
    room.hostId?.let { id -> room.members.firstOrNull { it.id == id }?.name ?: room.names[id] }?.takeIf(String::isNotBlank)

/** One of this listener's requests, as "Your requests" shows it. */
internal data class MyRequest(
    val track: SharedTrack,
    /** True once the host took it: it is in Up next, at [queueIndex]. False while it waits for an answer. */
    val accepted: Boolean,
    /** Where it sits in the room's queue, for taking it back; -1 while it waits. */
    val queueIndex: Int = -1,
    /** The room's id for it while it waits, for taking it back; null once it's in Up next. */
    val id: String? = null,
    /** False for a song waiting in a private session: its host answers it, and it can't be taken back. */
    val canTakeBack: Boolean = true,
)

/** This listener's songs: the ones in Up next first (in the order they'll play), then the ones still waiting. */
internal fun myRequests(room: ListenTogetherState.InRoom): List<MyRequest> {
    val accepted = room.queue.mapIndexedNotNull { i, t -> if (t.addedBy == room.myId) MyRequest(t, accepted = true, queueIndex = i) else null }
    // A private session's are suggestions, which only its host answers.
    val waiting = if (room.isPrivate) {
        room.suggestions.filter { it.from == room.myId }.map { MyRequest(it.track, accepted = false, id = it.id, canTakeBack = false) }
    } else {
        room.requests.filter { it.from == room.myId }.map { MyRequest(it.track, accepted = false, id = it.id) }
    }
    return accepted + waiting
}

/** How many of this listener's requests wait for an answer: against [MAX_WAITING]. */
internal fun myWaiting(room: ListenTogetherState.InRoom): Int =
    if (room.isPrivate) room.suggestions.count { it.from == room.myId } else room.requests.count { it.from == room.myId }

/** The most songs one guest of a private session can have in Up next at once: the room's rule (MAX_GUEST_WAITING). */
internal const val MAX_ADDED = 20

/** Whether this listener has to wait before asking for another song: the room would refuse it. */
internal fun askFull(room: ListenTogetherState.InRoom): Boolean =
    if (room.isPrivate && room.guestsAdd) room.queue.count { it.addedBy == room.myId } >= MAX_ADDED else myWaiting(room) >= MAX_WAITING

/** A request as the booth lists it. */
internal data class WaitingRequest(val id: String, val track: SharedTrack, val from: String?)

/**
 * The requests the host and co-hosts answer, oldest first, each with who asked (null when the room has no name). In a
 * private session they are the guests' suggestions, and the host's alone.
 */
internal fun waitingRequests(room: ListenTogetherState.InRoom): List<WaitingRequest> {
    fun nameOf(id: String) = (room.members.firstOrNull { it.id == id }?.name ?: room.names[id])?.takeIf(String::isNotBlank)
    return if (room.isPrivate) {
        room.suggestions.map { WaitingRequest(it.id, it.track, nameOf(it.from)) }
    } else {
        room.requests.map { WaitingRequest(it.id, it.track, nameOf(it.from)) }
    }
}

/** Whether this phone answers requests: the host and the co-hosts; a private session has no co-hosts. */
internal fun answersRequests(room: ListenTogetherState.InRoom): Boolean =
    if (room.isPrivate) room.isHost else room.role == SessionRole.HOST || room.role == SessionRole.COHOST

/** What the host can do to a member from the crowd's list. [canHost]: hand them the session, a private one only. */
internal data class MemberActions(val canCohost: Boolean, val isCohost: Boolean, val canBoot: Boolean, val canHost: Boolean = false)

/**
 * Only the host acts on people, never on themselves. Making a 4th co-host isn't offered ([MAX_COHOSTS]); taking the
 * part away always is. A private session has neither co-hosts nor Boot; its host can make someone else the host.
 */
internal fun memberActions(room: ListenTogetherState.InRoom, memberId: String): MemberActions? {
    if (room.isPrivate) {
        return if (room.isHost && memberId != room.myId) MemberActions(canCohost = false, isCohost = false, canBoot = false, canHost = true) else null
    }
    if (room.role != SessionRole.HOST || memberId == room.myId || memberId == room.hostId) return null
    val cohosts = room.session?.cohosts.orEmpty()
    val isCohost = memberId in cohosts
    return MemberActions(canCohost = isCohost || cohosts.size < MAX_COHOSTS, isCohost = isCohost, canBoot = true)
}

/** The room's rule. */
internal const val MAX_COHOSTS = 3
