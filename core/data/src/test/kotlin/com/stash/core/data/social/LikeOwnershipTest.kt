package com.stash.core.data.social

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import com.google.common.truth.Truth.assertThat
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * Whose a like is, on disk: the stamp epoch is written once and kept across process restarts, and so is the record, until a
 * restore replaces the library.
 */
class LikeOwnershipTest {

    @get:Rule val tmp = TemporaryFolder()

    @Test fun `the stamp epoch is written once, before anything is stamped, and kept for good`() = runBlocking<Unit> {
        val file = File(tmp.root, "like_mirror.preferences_pb")
        val scopes = mutableListOf<CoroutineScope>()
        fun open(): LikeOwnership {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO).also { scopes += it }
            return LikeOwnership(PreferenceDataStoreFactory.create(scope = scope) { file })
        }

        val first = open()
        assertThat(first.epoch()).isNull() // nothing stamped by this build: every stamp there is is older
        assertThat(first.stampEpoch(1_000L)).isEqualTo(1_000L)
        assertThat(first.stampEpoch(5_000L)).isEqualTo(1_000L) // a later stamp never moves it
        first.markLikedByService(Destination.SPOTIFY, 7L)
        scopes.removeAt(0).coroutineContext[Job]!!.cancelAndJoin() // the process ends

        val second = open()
        assertThat(second.epoch()).isEqualTo(1_000L)
        assertThat(second.stampEpoch(9_000L)).isEqualTo(1_000L)
        assertThat(second.isLikedByService(Destination.SPOTIFY, 7L)).isTrue()
        assertThat(second.isLikedByService(Destination.YT_MUSIC, 7L)).isFalse()
        scopes.removeAt(0).coroutineContext[Job]!!.cancelAndJoin()
    }

    @Test fun `after a backup replaced the library, no stamp in it is Stash's until this phone stamps one`() = runBlocking<Unit> {
        val file = File(tmp.root, "like_mirror.preferences_pb")
        var restores = 0L
        val scopes = mutableListOf<CoroutineScope>()
        fun open(): LikeOwnership {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO).also { scopes += it }
            return LikeOwnership(PreferenceDataStoreFactory.create(scope = scope) { file }, { restores })
        }

        val before = open()
        before.stampEpoch(1_000L)
        before.markLikedByService(Destination.SPOTIFY, 7L)
        restores++
        // The app that made the restore, for the moment it runs on
        assertThat(before.swapped()).isTrue()
        assertThat(before.epoch()).isNull()
        assertThat(before.isLikedByService(Destination.SPOTIFY, 7L)).isFalse()
        before.markLikedByService(Destination.SPOTIFY, 8L)
        scopes.removeAt(0).coroutineContext[Job]!!.cancelAndJoin()

        val after = open()
        assertThat(after.swapped()).isFalse()
        assertThat(after.epoch()).isNull()
        assertThat(after.stampEpoch(9_000L)).isEqualTo(9_000L) // a new one: 1_000 would claim the likes the backup came with
        assertThat(after.epoch()).isEqualTo(9_000L)
        // The first write starts the record afresh: 7 and 8 are other songs now
        assertThat(after.isLikedByService(Destination.SPOTIFY, 7L)).isFalse()
        assertThat(after.isLikedByService(Destination.SPOTIFY, 8L)).isFalse()
        scopes.removeAt(0).coroutineContext[Job]!!.cancelAndJoin()
    }

    @Test fun `a fetch of Spotify's Liked Songs from before the restore says nothing about the copy the backup brought`() = runBlocking<Unit> {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val store = PreferenceDataStoreFactory.create(scope = scope) { File(tmp.root, "like_mirror.preferences_pb") }
        var restores = 0L
        val before = SpotifyLikedSongsFetch(store, { restores })
        before.fetched(complete = true, at = 5_000L)
        assertThat(before.completeAt()).isEqualTo(5_000L)
        val syncing = SpotifyLikedSongsFetch(store, { restores }) // made when the app started, not asked anything yet

        restores++
        // "Not in it" would mean "not liked there", and an un-heart would later take the listener's own like away
        assertThat(before.completeAt()).isNull()
        syncing.fetched(complete = true, at = 6_000L) // a sync from before the restore ends after it
        val after = SpotifyLikedSongsFetch(store, { restores })
        assertThat(after.completeAt()).isNull()

        after.fetched(complete = true, at = 7_000L)
        assertThat(after.completeAt()).isEqualTo(7_000L)
        scope.coroutineContext[Job]!!.cancelAndJoin()
    }

    @Test fun `what is remembered goes with the account`() = runBlocking<Unit> {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val store = PreferenceDataStoreFactory.create(scope = scope) { File(tmp.root, "like_mirror.preferences_pb") }
        val ownership = LikeOwnership(store)
        val fetch = SpotifyLikedSongsFetch(store)
        ownership.stampEpoch(1L)
        for (service in listOf(Destination.SPOTIFY, Destination.YT_MUSIC)) ownership.markLikedByService(service, 7L)
        fetch.fetched(complete = true, at = 2L)

        // The first account Stash learns of is the one there was all along, and the same one again changes nothing
        ownership.noteAccount(Destination.SPOTIFY, "first", 10L)
        ownership.noteAccount(Destination.SPOTIFY, "first", 20L)
        assertThat(ownership.accountSince(Destination.SPOTIFY)).isNull()
        assertThat(ownership.isLikedByService(Destination.SPOTIFY, 7L)).isTrue()
        assertThat(fetch.completeAt()).isEqualTo(2L)

        ownership.noteAccount(Destination.SPOTIFY, "second", 30L)
        assertThat(ownership.account(Destination.SPOTIFY)).isEqualTo("second")
        assertThat(ownership.accountSince(Destination.SPOTIFY)).isEqualTo(30L)
        assertThat(ownership.isLikedByService(Destination.SPOTIFY, 7L)).isFalse()
        assertThat(fetch.completeAt()).isNull()
        // YouTube Music is another matter
        assertThat(ownership.accountSince(Destination.YT_MUSIC)).isNull()
        assertThat(ownership.isLikedByService(Destination.YT_MUSIC, 7L)).isTrue()

        // Back to the first: what was given there before is not told apart from the second's any more, so it stays there
        ownership.noteAccount(Destination.SPOTIFY, "first", 40L)
        assertThat(ownership.accountSince(Destination.SPOTIFY)).isEqualTo(40L)
        scope.coroutineContext[Job]!!.cancelAndJoin()
    }
}
