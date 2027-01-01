package com.stash.core.data.library

import android.content.Context

/** Files the user took out of the library but kept on the phone, so the next scan leaves them out. */
object RemovedDeviceFiles {
    private fun prefs(context: Context) = context.getSharedPreferences("removed_device_files", Context.MODE_PRIVATE)

    fun all(context: Context): Set<String> = prefs(context).all.keys

    fun add(context: Context, uri: String) {
        prefs(context).edit().putBoolean(uri, true).apply()
    }

    /** Forgets a removed folder's files, so adding it again brings them all back. */
    fun forgetUnder(context: Context, prefix: String) {
        val editor = prefs(context).edit()
        all(context).filter { it.startsWith(prefix) }.forEach { editor.remove(it) }
        editor.apply()
    }
}
