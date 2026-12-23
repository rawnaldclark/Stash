package com.stash.core.data.weblink.account

import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import com.stash.core.data.weblink.SyncErrorCode
import com.stash.core.data.weblink.SyncResult
import com.stash.core.data.weblink.account.AccountPhones.Phone
import com.stash.core.data.weblink.mirror.FakeMirrorLibrary
import com.stash.core.data.weblink.mirror.InMemoryMirrorStore
import com.stash.core.data.weblink.mirror.MirrorRun
import com.stash.core.data.weblink.mirror.song
import kotlinx.coroutines.test.runTest
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * A phone signed in to an account restores a backup, and its next sync is a first merge again: nothing is doubled or
 * swapped, here or on the listener's other devices. (With a real library and a real restore: [OwnBackupRestoreTest].)
 */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [33])
class AccountAfterRestoreTest {
    private val phones = AccountPhones()
    private val a = phones.Phone("Pixel 5", FakeMirrorLibrary(), InMemoryMirrorStore())
    private val b = phones.Phone("Pixel 6", FakeMirrorLibrary(), InMemoryMirrorStore())

    /** [backup]'s playlists are the library here now, and the app started again. */
    private suspend fun Phone<FakeMirrorLibrary, InMemoryMirrorStore>.restored(backup: Map<Long, FakeMirrorLibrary.Pl> = lib.backup()) {
        lib.restore(backup)
        records.startedAgain()
        start()
    }

    private suspend fun bothSignedIn() {
        a.creates()
        b.signsIn()
        phones.rounds(a, b)
    }

    @Test fun `two playlists of one name with the same songs each stay the one they were to a computer after a restore`() = runTest {
        bothSignedIn()
        b.lib.addPlaylist("Mix", listOf(song("One"), song("Two")))
        b.lib.addPlaylist("Mix", listOf(song("One"), song("Two")))
        phones.rounds(b, a)
        val was = a.lib.playlists.mapValues { it.value.copyOf }
        assertThat(was.values.filterNotNull().distinct()).hasSize(2)
        // The library lists the second one first now.
        a.restored(a.lib.backup().entries.reversed().associate { it.key to it.value })
        phones.rounds(a, b)
        assertThat(a.lib.playlists.mapValues { it.value.copyOf }).isEqualTo(was)
        assertThat(a.engine.status.value.mirrored).isEqualTo(was.entries.associate { it.value!! to it.key })
        assertThat(b.lib.playlists).hasSize(2)
    }

    @Test fun `a playlist goes by its lasting id again only once the record knows it, and a sync that stops there does it the next time`() = runTest {
        bothSignedIn()
        b.lib.addPlaylist("Late night", listOf(song("Gooey")))
        phones.rounds(b, a)
        val (id, playlist) = a.lib.playlists.entries.single()
        val was = playlist.copyOf!!

        a.restored()
        var known: Long? = null
        a.lib.beforeKeyBack = { _, mirrorId ->
            known = a.records.record!!.map[mirrorId]?.localId
            throw IllegalStateException("the app was killed")
        }
        assertThat(a.sync()).isNotEqualTo(MirrorRun.Done)
        // Else that leaves a playlist the account's next version of that id is written over, whatever is in it by then.
        assertThat(known).isEqualTo(id)
        assertThat(a.lib.playlists.getValue(id).copyOf).isNull()
        a.lib.beforeKeyBack = null
        a.start()
        assertThat(a.sync()).isEqualTo(MirrorRun.Done)
        assertThat(a.lib.playlists.mapValues { it.value.copyOf }).containsExactly(id, was)
    }

    @Test fun `until the service answers after a restore the playlists keep the ids the rest of the app knows them by`() = runTest {
        bothSignedIn()
        b.lib.addPlaylist("Late night", listOf(song("Gooey")))
        phones.rounds(b, a)
        val was = a.lib.playlists.values.single().copyOf
        a.restored()
        phones.server.failNext("space", SyncResult.Error(503, SyncErrorCode.HTTP))
        assertThat(a.sync()).isNotEqualTo(MirrorRun.Done)
        assertThat(a.lib.playlists.values.single().copyOf).isEqualTo(was)
        phones.rounds(a, b)
        assertThat(a.lib.playlists.values.single().copyOf).isEqualTo(was)
        assertThat(b.lib.shown()).containsExactly("Late night [Gooey]")
    }

    /** #1110: a copy of a list Spotify syncs here goes from this phone, but not one the listener changed here. */
    @Test fun `a copy of a Spotify list the listener changed here stays after a restore, whoever changed it last`() = runTest {
        bothSignedIn()
        b.lib.addPlaylist("Chill", listOf(song("S1"), song("S2")))
        phones.rounds(b, a)
        val copy = a.lib.playlists.entries.single()
        copy.value.items += song("Mine")
        phones.rounds(a, b)
        b.lib.playlists.values.single().items += song("S3")
        phones.rounds(b, a)
        // Spotify syncs its own list here from now on.
        val spotify = a.lib.addPlaylist("Chill", listOf(song("S1"), song("S2"), song("S3")), ro = true)
        phones.rounds(a, b)
        assertThat(a.lib.playlists.keys).containsExactly(copy.key, spotify)

        a.restored()
        phones.rounds(a, b, n = 3)
        assertThat(a.lib.playlists.keys).containsExactly(copy.key, spotify)
        assertThat(a.lib.shown().first()).isEqualTo("Chill [S1, S2, Mine, S3]")
        assertThat(b.lib.shown()).containsExactly("Chill [S1, S2, Mine, S3]")
    }

    /** [n] playlists made here, each with one more song on the other phone since the backup this answers with. */
    private suspend fun eachWithOneMoreSince(n: Int): Map<Long, FakeMirrorLibrary.Pl> {
        for (i in 1..n) a.lib.addPlaylist("Playlist $i", listOf(song("Song $i")))
        bothSignedIn()
        val backup = a.lib.backup()
        b.lib.playlists.values.forEach { it.items += song("New") }
        phones.rounds(b, a)
        assertThat(a.lib.shown()).isEqualTo((1..n).map { "Playlist $it [Song $it, New]" })
        return backup
    }

    @Test fun `an app killed while it takes up the account's playlists after a restore doubles none, on any device`() = runTest {
        for (stopAt in 1..4) {
            val here = AccountAfterRestoreTest()
            with(here) {
                val backup = eachWithOneMoreSince(4)
                a.restored(backup)
                var writes = 0
                a.lib.beforePut = { if (++writes == stopAt) throw IllegalStateException("the app was killed") }
                assertThat(a.sync()).isNotEqualTo(MirrorRun.Done)
                a.lib.beforePut = null
                a.start()
                phones.rounds(a, b)
                val all = (1..4).map { "Playlist $it [Song $it, New]" }
                assertWithMessage("killed at playlist $stopAt, here").that(a.lib.shown()).isEqualTo(all)
                assertWithMessage("killed at playlist $stopAt, on the other phone").that(b.lib.shown()).isEqualTo(all)
                assertThat(a.engine.status.value.mirrored.values).containsExactlyElementsIn(backup.keys)
            }
        }
    }

    @Test fun `the first sync after a restore writes its record no more often for forty playlists than for four`() = runTest {
        val writes = listOf(4, 40).map { n ->
            with(AccountAfterRestoreTest()) {
                a.restored(eachWithOneMoreSince(n))
                a.records.saves = 0
                assertThat(a.sync()).isEqualTo(MirrorRun.Done)
                assertThat(a.engine.status.value.mirrored).hasSize(n)
                a.records.saves
            }
        }
        assertThat(writes[1]).isEqualTo(writes[0])
    }
}
