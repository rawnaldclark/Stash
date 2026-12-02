package com.stash.core.mornye

import android.content.Context

/**
 * Whether the person still has to be told that extension sign-ins were reset (the key that seals them was made again). It is
 * written when the engine opens and finds the key replaced, and cleared when the person has seen the notice, so it is not
 * lost when the screen is not opened in the run the key was lost.
 */
object MornyeResetNotice {
    private const val FILE = "mornye_notice"
    private const val PENDING = "reset_pending"

    private fun prefs(context: Context) = context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    fun markPending(context: Context) {
        prefs(context).edit().putBoolean(PENDING, true).apply()
    }

    fun isPending(context: Context): Boolean = prefs(context).getBoolean(PENDING, false)

    fun clear(context: Context) {
        prefs(context).edit().putBoolean(PENDING, false).apply()
    }
}
