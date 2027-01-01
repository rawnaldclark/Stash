package com.stash.core.model

/** How a song's cover takes over from the last one's (Settings > Appearance > Cover animation). Going back plays it in reverse. */
enum class CoverTransition(val family: Family) {
    FADE(Family.FADES),
    FADE_ZOOM(Family.FADES),
    FADE_BLUR(Family.FADES),

    PUSH_SIDEWAYS(Family.MOVES),
    PUSH_UP(Family.MOVES),
    SLIDE(Family.MOVES),
    SLIDE_PARALLAX(Family.MOVES),
    SLIDE_DIAGONAL(Family.MOVES),

    CUBE(Family.TURNS),
    FLIP_SIDEWAYS(Family.TURNS),
    FLIP_UP(Family.TURNS),
    SPIN(Family.TURNS),

    MOSAIC(Family.PATTERNS),
    COLUMNS(Family.PATTERNS),
    STRIPS(Family.PATTERNS),
    BLINDS(Family.PATTERNS),
    CIRCLE(Family.PATTERNS),
    CORNER(Family.PATTERNS),
    ;

    /** The groups Settings lists them in. */
    enum class Family { FADES, MOVES, TURNS, PATTERNS }

    companion object {
        /** The one stored as [name]: null (off) when nothing is, or for a name this version doesn't know. */
        fun named(name: String?): CoverTransition? = entries.firstOrNull { it.name == name }
    }
}
