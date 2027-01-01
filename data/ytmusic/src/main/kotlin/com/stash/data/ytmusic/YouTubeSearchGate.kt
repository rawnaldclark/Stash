package com.stash.data.ytmusic

import javax.inject.Inject
import javax.inject.Singleton

/**
 * Whether YouTube Music's search refuses this phone just now: it answered HTTP 403 or 429, as it does for a while after many
 * searches in a row. On a Pixel 5 (2026-12-29) each refusal took 6 to 10 seconds to come, for a quarter of an hour, and a
 * song that needed a search asked up to four times for every try to play it, in silence.
 *
 * Whoever needs an answer soon ([refuses]: the player), or asks for many things in a row (the artist photos), looks here
 * first and doesn't ask for [REFUSED_FOR_NS] after a refusal. Any search that is answered, the Search tab's too, ends that.
 */
@Singleton
class YouTubeSearchGate internal constructor(private val nanoTime: () -> Long) {
    @Inject constructor() : this(System::nanoTime)

    /** When the last refusal came, null: none since a search was answered. */
    @Volatile private var refusedAtNs: Long? = null

    /** True for a while after YouTube refused a search. */
    val refuses: Boolean get() = refusedAtNs?.let { nanoTime() - it < REFUSED_FOR_NS } == true

    /** Notes how a search went: [statusCode] of its answer. No answer at all (offline, a timeout) says nothing here. */
    fun note(statusCode: Int) {
        when (statusCode) {
            403, 429 -> refusedAtNs = nanoTime()
            in 200..299 -> refusedAtNs = null
        }
    }

    companion object {
        /** Short enough that a song asked for again soon after YouTube answers once more is found. */
        const val REFUSED_FOR_NS = 2 * 60_000_000_000L
    }
}
