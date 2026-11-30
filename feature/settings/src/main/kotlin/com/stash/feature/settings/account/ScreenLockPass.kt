package com.stash.feature.settings.account

import android.os.SystemClock

/**
 * The phone's screen lock was just passed: what a new password set without the old one, and "sign out everywhere", need
 * first (design §4.4). Held in this process's memory only, never in a route or saved state: a screen restored hours later
 * (or in a new process after the old one died) finds no pass and asks again. A pass is good for [VALID_MS] and for one
 * action ([spend]).
 *
 * Read and written on the main thread (the prompt's callbacks and the flow's view model); [Volatile] all the same.
 */
internal object ScreenLockPass {
    /** About two minutes: long enough to type a new password, short enough that a phone left unlocked on a table needs another. */
    const val VALID_MS = 2 * 60_000L

    /** Elapsed real time: changing the wall clock can't stretch a pass. Swapped in tests. */
    @Volatile
    internal var now: () -> Long = { SystemClock.elapsedRealtime() }

    @Volatile
    private var passedAt: Long? = null

    /** The screen lock was passed just now. */
    fun grant() {
        passedAt = now()
    }

    /** A pass younger than [VALID_MS] is held. (A clock read that went backwards counts as none.) */
    val fresh: Boolean
        get() {
            val at = passedAt ?: return false
            return now() - at in 0..VALID_MS
        }

    /** The action it was for went through: the next one asks again. */
    fun spend() {
        passedAt = null
    }
}

/**
 * Whether the account flow started at [start] ([AccountStart]) needs a fresh [ScreenLockPass] for its action: a new password
 * chosen from the account page or from its "Set a new password" notice, and "sign out everywhere". Not the new password
 * that comes right after a recovery-code sign-in in the same flow (started at [AccountStart.SIGN_IN]): that listener has
 * just proved the code.
 */
internal fun needsScreenLock(start: String): Boolean = start == AccountStart.PASSWORD || start == AccountStart.EVERYWHERE
