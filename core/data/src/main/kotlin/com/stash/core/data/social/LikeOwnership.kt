package com.stash.core.data.social

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import com.stash.core.data.db.LibraryBoundStore
import com.stash.core.data.db.LibrarySwaps
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.first

/**
 * Who made a like on a service, for [LikeDestinationDispatcher]'s rule "never take away a like Stash didn't make".
 *
 *  - The songs a service already had liked (or loved) when Stash went to like them there, or that Stash couldn't tell about: the
 *    service's like, not Stash's, so a later un-heart in Stash never takes it away. Written before the row's `*_saved_at` stamp,
 *    so a stamped row is never left without it; cleared when Stash itself makes the like later (the listener had removed it there).
 *  - The stamp epoch ([stampEpoch]): builds before this one stamped every like they sent, also on songs the listener had liked
 *    there for years, and kept no record of whose it was. A stamp older than the epoch is never un-liked.
 *
 *  - The account those likes went to, per service ([noteAccount]). Once hearts go to another one, every stamp until then is about
 *    the account before ([accountSince]) and is never un-liked: the same song may be liked by the listener in this one.
 *
 * All of it is about this library's songs: after a restore that replaces it, nothing is known ([LibraryBoundStore]), and a stamp
 * that came with the backup is never un-liked.
 */
@Singleton
class LikeOwnership internal constructor(store: DataStore<Preferences>, swaps: () -> Long = { 0L }) {

    @Inject constructor(@ApplicationContext context: Context) : this(context.likeMirrorDataStore, { LibrarySwaps.count(context) })

    private val store = LibraryBoundStore(store, swaps)

    /** See [LikeOutbox.swapped]: what is asked here is about a song number, and that is another song's by then. */
    fun swapped(): Boolean = store.swapped()

    suspend fun markLikedByService(destination: Destination, trackId: Long) {
        store.edit { it[KEY] = it[KEY].orEmpty() + entry(destination, trackId) }
    }

    suspend fun clear(destination: Destination, trackId: Long) {
        val entry = entry(destination, trackId)
        if (entry !in store.data.first()[KEY].orEmpty()) return
        store.edit { it[KEY] = it[KEY].orEmpty() - entry }
    }

    suspend fun isLikedByService(destination: Destination, trackId: Long): Boolean =
        entry(destination, trackId) in store.data.first()[KEY].orEmpty()

    /**
     * When this build first stamped a like: written once, before the first stamp (so every stamp this build writes is at or after
     * it), and the same ever after. Returns the epoch in force.
     */
    suspend fun stampEpoch(now: Long): Long {
        store.data.first()[EPOCH]?.let { return it }
        var epoch = now
        store.edit { p -> p[EPOCH]?.let { epoch = it } ?: run { p[EPOCH] = now } }
        return epoch
    }

    /** The stamp epoch, or null when this build has stamped nothing yet (every stamp there is came from an older build). */
    suspend fun epoch(): Long? = store.data.first()[EPOCH]

    /** The account ([LikeAccounts]) hearts on [destination] last went to, or null when that was never known. */
    suspend fun account(destination: Destination): String? = store.data.first()[accountKey(destination)]

    /** When hearts on [destination] began to go to another account than before; null when they always went to one. */
    suspend fun accountSince(destination: Destination): Long? = store.data.first()[accountSinceKey(destination)]

    /** Hearts on [destination] go to [account] from [now] on. */
    suspend fun noteAccount(destination: Destination, account: String, now: Long) {
        if (account(destination) == account) return
        store.edit { p ->
            val before = p[accountKey(destination)]
            if (before == account) return@edit
            p[accountKey(destination)] = account
            if (before == null) return@edit
            p[accountSinceKey(destination)] = now
            // What the service had already was the other account's too, and so was its Liked Songs as last fetched.
            p[KEY] = p[KEY].orEmpty().filterTo(HashSet()) { !it.startsWith("${destination.name}:") }
            if (destination == Destination.SPOTIFY) p.remove(SpotifyLikedSongsFetch.COMPLETE_AT)
        }
    }

    /** Whose the YouTube sign-in [signIn] is, once YouTube Music was asked ([rememberYouTubeAccount]). Both are marks. */
    suspend fun youTubeAccountOf(signIn: String): String? =
        store.data.first()[YOUTUBE_SIGN_IN]?.split('|')?.takeIf { it.size == 2 && it[0] == signIn }?.get(1)

    suspend fun rememberYouTubeAccount(signIn: String, account: String) {
        store.edit { it[YOUTUBE_SIGN_IN] = "$signIn|$account" }
    }

    private fun entry(destination: Destination, trackId: Long) = "${destination.name}:$trackId"
    private fun accountKey(destination: Destination) = stringPreferencesKey("account_${destination.name}_v1")
    private fun accountSinceKey(destination: Destination) = longPreferencesKey("account_since_${destination.name}_v1")

    private companion object {
        val KEY = stringSetPreferencesKey("liked_by_service_v1")
        val EPOCH = longPreferencesKey("stamp_epoch_v1")
        val YOUTUBE_SIGN_IN = stringPreferencesKey("youtube_sign_in_v1")
    }
}
