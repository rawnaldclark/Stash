package com.stash.core.data.prefs

/**
 * Every action Now Playing offers for the current song. Each one lives either in the top row
 * (pinned) or in the ⋮ menu; the user moves them from inside the menu.
 *
 * Declaration order is the canonical order: pinned icons appear in the top row in this order
 * (with [QUEUE] held at the far right), and unpinned ones list in the menu in this order. The
 * names are persisted, so renaming one drops it from saved pins (it is ignored, not a crash):
 * add new values freely, but rename or remove with care.
 */
enum class NowPlayingAction {
    /**
     * Play on a Cast speaker. First, so a pinned Cast sits where the automatic button used to,
     * left of Radio. Not in [DefaultPins]: the default row is Radio · ⋮ · Queue, with Cast a
     * ⋮ menu row until the user pins it.
     */
    CAST,
    RADIO,
    LYRICS,
    QUEUE,
    /**
     * Start a session, private (friends with your invite) or public (your station). Named for what it was, Listen
     * together, since pins are saved by name. Go live was an action of its own until the two became one: see [parsePins].
     */
    LISTEN_TOGETHER,
    SAVE_TO_PLAYLIST,
    SHARE,
    POST_TO_COMMUNITY,
    VIEW_ALBUM,
    /**
     * The song's artist page (the first act credited on a collaboration), as a menu row next to View Album. Pins are
     * saved by name, so a new value needs no migration; not in [DefaultPins].
     */
    VIEW_ARTIST,
    PLAYBACK_SPEED,
    /**
     * The Sound sheet (the equalizer: looks, the curve, Bass and Treble), over Now Playing. A ⋮ menu row after
     * Speed until the user pins it; pins are saved by name, so it needs no migration.
     */
    SOUND,
    /**
     * Settings › Audio & Quality's streaming switches (Lossless, Save Data, Prefer Tidal AAC) in a
     * sheet, to change them mid-listen without leaving the song (#716). Only while songs stream.
     */
    STREAM_QUALITY,
    DOWNLOAD,
    FLAG_WRONG_MATCH,
    ;

    companion object {
        /** A fresh install's top row: Radio · ⋮ · Queue. */
        val DefaultPins: Set<NowPlayingAction> = setOf(RADIO, QUEUE)

        /**
         * How many actions fit the top row on a small (360dp) phone beside Dismiss, Cast and ⋮
         * at a still-tappable size: the two defaults plus three.
         */
        const val MAX_PINS = 5

        /** Saved names of actions that are part of another now: a pin of the old one pins that. */
        private val MERGED: Map<String, NowPlayingAction> = mapOf("GO_LIVE" to LISTEN_TOGETHER)

        /**
         * Reads persisted pin names. Null (never saved) is the default row; unknown names (a
         * value removed in a later release, or a hand-edited file) are skipped, but one that
         * became part of another ([MERGED]) pins that; more than [MAX_PINS] (only possible from
         * a corrupt file) keeps the first in canonical order.
         */
        fun parsePins(stored: Set<String>?): Set<NowPlayingAction> {
            if (stored == null) return DefaultPins
            val merged = stored.mapNotNull { MERGED[it] }
            return entries.filter { it.name in stored || it in merged }.take(MAX_PINS).toSet()
        }

        /**
         * The pin rule: pins or unpins [action] in [pins]. Unpinning always works; pinning
         * stops at [MAX_PINS], where the result is null (nothing changes).
         */
        fun togglePin(pins: Set<NowPlayingAction>, action: NowPlayingAction): Set<NowPlayingAction>? = when {
            action in pins -> pins - action
            pins.size >= MAX_PINS -> null
            else -> pins + action
        }
    }
}
