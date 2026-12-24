package com.stash.data.cloud

import android.content.Context
import com.stash.core.data.db.LibrarySwaps
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Which library this app started with, told by how many restores had swapped it by then ([LibrarySwaps]). Cloud storage keeps
 * two things outside the library by an account's row number: its sign-in ([com.stash.data.cloud.auth.CloudTokenManager]) and
 * the upload choices ([com.stash.data.cloud.upload.CloudUploadSettings]). A restored library gives those numbers out again, to
 * other accounts.
 */
@Singleton
class LibraryAtStart internal constructor(private val swaps: () -> Long, firstCount: (count: Long) -> Long) {

    @Inject constructor(@ApplicationContext context: Context) : this({ LibrarySwaps.count(context) }, { keptFirstCount(context, it) })

    /**
     * Read at once, not when first needed, which could be after a restore: an app that is still running when one swaps the
     * library holds row numbers from before it.
     */
    val count: Long = swaps()

    /**
     * [count] when this version of Stash first started. Versions up to 0.9.128 kept sign-ins and choices without saying which
     * account they were for. They are about the library of that moment, also when a restore had swapped it before the update.
     *
     * Written down when it is first asked for. That is right after the app has started, before anyone could restore anything,
     * and off the main thread, which waits for none of this ([com.stash.data.cloud.upload.CloudUploads.start]).
     */
    val first: Long by lazy { firstCount(count) }

    /** No restore since this version of Stash first started: what an older one kept is still about this library. */
    fun sameSinceUpdate(): Boolean = count == first && swaps() == count

    private companion object {
        const val PREFS = "cloud_library"
        const val KEY_FIRST = "first_count"

        fun keptFirstCount(context: Context, count: Long): Long {
            val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            if (!prefs.contains(KEY_FIRST)) prefs.edit().putLong(KEY_FIRST, count).commit()
            return prefs.getLong(KEY_FIRST, count)
        }
    }
}
