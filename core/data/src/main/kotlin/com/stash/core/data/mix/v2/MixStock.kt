package com.stash.core.data.mix.v2

import android.content.Context
import android.content.SharedPreferences
import java.util.concurrent.TimeUnit

/**
 * How many finds a mix with [places] for them keeps at hand. It is refreshed every day, but it only looks for more songs when the ones
 * its listener hasn't heard yet run low: until then a search would find what it already has.
 */
data class MixStock(val places: Int) {
    /** What one search looks for: three days of all new songs, within what the slowest genres can give. */
    val want: Int get() = (places * 3).coerceIn(LEAST, MixPool.WANT)

    /** Enough songs nobody heard for today and tomorrow. */
    fun enough(unheard: Int): Boolean = places == 0 || unheard >= (places * 2).coerceAtMost(PLENTY)

    companion object {
        const val LEAST = 45
        const val PLENTY = 50
    }
}

/**
 * When each mix was last searched for, so a small genre with nothing more to give isn't searched every day. Kept in the mixes' own
 * SharedPreferences file ([StashMixRefreshStamp][com.stash.core.data.sync.workers.StashMixRefreshStamp] has the other key).
 */
class MixSearches internal constructor(private val prefs: SharedPreferences, private val nowMs: () -> Long) {

    constructor(context: Context) : this(context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE), System::currentTimeMillis)

    /** Notes a search Last.fm answered, for the mix's [picks]: [poor] when it found less than half of what it looked for. */
    fun searched(recipeId: Long, picks: String, poor: Boolean) {
        prefs.edit().putString(KEY + recipeId, "${nowMs()}|$poor|$picks").apply()
    }

    /** Whether another search can wait: other picks never wait, and someone who asks for one ([byHand]) only after a poor one. */
    fun rests(recipeId: Long, picks: String, byHand: Boolean): Boolean {
        val (at, poor, asked) = prefs.getString(KEY + recipeId, null)?.split("|", limit = 3)?.takeIf { it.size == 3 } ?: return false
        if (asked != picks) return false
        val since = nowMs() - (at.toLongOrNull() ?: return false)
        val wait = if (byHand) { if (poor.toBoolean()) AGAIN_MS else 0L } else if (poor.toBoolean()) POOR_MS else REST_MS
        return since in 0 until wait // a clock that was set back holds nothing up
    }

    companion object {
        internal const val PREFS_NAME = "stash_mix_refresh"
        internal const val KEY = "searched_"
        /** Every other day at most. */
        val REST_MS: Long = TimeUnit.HOURS.toMillis(40)

        /** Inside the week the phone keeps Last.fm's answers, so the next search passes over what the last one read for free. */
        val POOR_MS: Long = TimeUnit.HOURS.toMillis(6 * 24 - 2)
        val AGAIN_MS: Long = TimeUnit.HOURS.toMillis(1)
    }
}
