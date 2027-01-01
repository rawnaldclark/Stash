package com.stash.core.data.db

import android.content.Context
import androidx.annotation.VisibleForTesting
import java.util.Collections
import java.util.WeakHashMap

/**
 * How many times a restore has swapped this phone's library database for a backup's
 * ([DatabaseBackupManager.importDatabase], a replace). Row ids mean something only in the library that gave them out: the
 * swapped-in one gives the same ids out again, to other songs and playlists. So what is kept outside the database by row id is
 * about one library, and must never pass for the next one's. Two ways see to that:
 *
 *  - It keeps the count it was written under, and trusts nothing written under another: `:data:download`'s Send to computer
 *    memory of the songs the computer has, the Stash account's record of which playlist here is which of the account's, and the
 *    preferences files behind a [LibraryBoundStore] (the likes on their way to Spotify, YouTube Music and Last.fm, what was
 *    playing last, when the covers were last looked for, and the volumes given to single songs).
 *  - Each library has its own, under a name of its own ([nameFor]): the pages of the playlists made for the listener, the
 *    playlist deletes under way, the playlists left out of Send to browser, the playlists the record's mixes were saved to, and
 *    the tuning notes.
 *
 * In SharedPreferences, which a restore leaves alone and a backup never carries.
 */
object LibrarySwaps {
    private const val PREFS_NAME = "library_swaps"
    private const val COUNT_KEY = "count"
    private const val UNMARKED_KEY = "unmarked"

    /**
     * The count an app started with, noted when a swap moves the count on under it. Kept by its application, so it ends with
     * that one: the next to start, as in the next test, begins with nothing here.
     */
    private val started: MutableMap<Context, Long> = Collections.synchronizedMap(WeakHashMap())

    /** How many times the library has been swapped: 0 until the first replace-restore. */
    fun count(context: Context): Long = prefs(context).getLong(COUNT_KEY, 0L)

    /**
     * The count this app started with: the library whose row ids it holds. After a restore the app runs on until it starts
     * again, for a moment or for as long as the folder picker is open, and all that time it is about the library before it.
     */
    fun startedWith(context: Context): Long {
        val now = count(context) // before the look below: a swap counted in between is in there by then
        return started[context.applicationContext] ?: now
    }

    /**
     * The library a plain name is about, and a file that doesn't say. Versions up to 0.9.128 counted the restores and marked
     * little with them, so it is the library that was here when the first version with marks came, however many restores before.
     * Written down with the first restore such a version counts: until then no other library has come.
     */
    fun unmarked(context: Context): Long = prefs(context).getLong(UNMARKED_KEY, startedWith(context))

    /**
     * What [plain], a folder, a file or a key that goes by row id, is called for the library this app started with: [plain]
     * itself until a restore brings another library, and [plain] with the count from then on. So the app that restored goes on
     * under the old name until it starts again, also with what it opens only then, and the next start finds nothing of the
     * library before.
     */
    fun nameFor(context: Context, plain: String): String = name(plain, startedWith(context), unmarked(context))

    /**
     * What [plain] was called for the libraries before this app's. Nothing reads what is left under those names any more, so it
     * can go. The library a restore has just replaced is not among them until the app starts again: this one still writes there.
     */
    fun formerNames(context: Context, plain: String): List<String> {
        val first = unmarked(context)
        return (first until startedWith(context)).map { name(plain, it, first) }
    }

    private fun name(plain: String, library: Long, unmarked: Long): String = if (library == unmarked) plain else "$plain-$library"

    /**
     * A swap is about to happen (before it, so a phone that dies during it has let go already). Only [DatabaseBackupManager]
     * calls this. Open for the tests of the other modules that keep something by row id.
     */
    @VisibleForTesting(otherwise = VisibleForTesting.PACKAGE_PRIVATE)
    fun note(context: Context) {
        val prefs = prefs(context)
        val before = prefs.getLong(COUNT_KEY, 0L)
        started.putIfAbsent(context.applicationContext, before)
        val edit = prefs.edit().putLong(COUNT_KEY, before + 1)
        if (!prefs.contains(UNMARKED_KEY)) edit.putLong(UNMARKED_KEY, before)
        check(edit.commit()) { "The library swap could not be noted." }
    }

    /**
     * The swap that was noted didn't come about, and the library from before it is known to be in its place: the count is
     * [before] again, so everything kept by row id is good as it was, in this app and in the next one to start. Where this
     * can't be written the phone keeps the higher count, and all of that starts afresh, which is safe.
     */
    internal fun takeBack(context: Context, before: Long) {
        prefs(context).edit().putLong(COUNT_KEY, before).commit()
    }

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
}
