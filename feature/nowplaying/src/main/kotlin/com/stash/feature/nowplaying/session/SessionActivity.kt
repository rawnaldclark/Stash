package com.stash.feature.nowplaying.session

/**
 * What the room did, kept for the whole session (owner 12-02, the booth mockup C: "See all"): each face and phrase, who
 * tuned in, and each request, newest first. A face floats for a few seconds and the feed keeps a few lines; this is
 * where the host finds them afterwards. Names are kept as they were then, so someone who left still has theirs.
 * Nothing is stored: it lives as long as the session's screen. Same rules as the web player's and the PC's
 * src/lib/sessions/activity.ts.
 */
internal data class RoomActivity(val id: Long, val kind: Kind, val who: String, val name: String?, val what: String, val at: Long) {
    /**
     * [what] is the face's id for [FACE] (k:shrug), the phrase's id for [PHRASE] (tune), "Song · Artist" for
     * [REQUEST], and empty for [JOIN].
     */
    enum class Kind { FACE, PHRASE, JOIN, REQUEST }
}

/** The session's activity, newest first. Immutable: each change returns the next log. */
internal data class ActivityLog(val items: List<RoomActivity> = emptyList()) {

    fun add(kind: RoomActivity.Kind, who: String, name: String?, what: String, at: Long): ActivityLog {
        val id = (items.firstOrNull()?.id ?: 0L) + 1
        return ActivityLog((listOf(RoomActivity(id, kind, who, name, what, at)) + items).take(MAX))
    }

    companion object {
        /** A long session's history stops growing here (the oldest go first). */
        const val MAX = 500
    }
}

/** How many whole minutes ago [at] was (never below 0): the sheet says "now", "3 min" or "1 h 05" from it. */
internal fun minutesAgo(at: Long, now: Long): Long = (now - at).coerceAtLeast(0) / 60_000
