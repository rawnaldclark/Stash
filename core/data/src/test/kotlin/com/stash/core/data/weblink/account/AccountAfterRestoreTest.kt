package com.stash.core.data.weblink.account

import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import com.stash.core.data.weblink.SyncErrorCode
import com.stash.core.data.weblink.SyncResult
import com.stash.core.data.weblink.account.AccountPhones.Phone
import com.stash.core.data.weblink.merge.LikeOrigins.SPOTIFY
import com.stash.core.data.weblink.merge.LikeOrigins.STASH
import com.stash.core.data.weblink.mirror.FakeMirrorLibrary
import com.stash.core.data.weblink.mirror.FirstMergeChoice
import com.stash.core.data.weblink.mirror.InMemoryMirrorStore
import com.stash.core.data.weblink.mirror.LocalPlaylist
import com.stash.core.data.weblink.mirror.MirrorLibrary
import com.stash.core.data.weblink.mirror.MirrorOp
import com.stash.core.data.weblink.mirror.MirrorRun
import com.stash.core.data.weblink.mirror.song
import kotlinx.coroutines.test.runTest
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * A phone signed in to an account restores a backup, and its next sync is a first merge again: nothing is doubled, swapped, asked a
 * second time or taken out, here or on the listener's other devices. (With a real library and a real restore: [OwnBackupRestoreTest].)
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

    // ------------------------------------------------------------------------------------------------ playlists

    @Test fun `a restore landing while a sync reads the library for the account's settings leaves the settings alone`() = runTest {
        var restore: (() -> Unit)? = null
        val lib = FakeMirrorLibrary()
        val watched = object : MirrorLibrary by lib {
            override suspend fun playlists(): List<LocalPlaylist> {
                restore?.let {
                    restore = null
                    it()
                }
                return lib.playlists()
            }
        }
        val phone = phones.Phone("Pixel 7", watched, InMemoryMirrorStore())
        lib.addPlaylist("Late night", listOf(song("Gooey")))
        phone.creates()
        val space = phones.server.spaces.getValue(phone.spaceId)
        val before = space.config

        // Right before the run reads which playlists here the account doesn't have yet: it finds the backup's, by numbers of its own.
        restore = {
            lib.restore(mapOf(7L to FakeMirrorLibrary.Pl("Gym", listOf(song("Harder")))))
            phone.records.swapped = true
        }
        assertThat(phone.sync()).isInstanceOf(MirrorRun.Retry::class.java)
        assertThat(restore).isNull()
        assertThat(space.config).isEqualTo(before)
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

    /** An older backup left two of one name, one for each version, and the listener has made one a part of the other since. */
    @Test fun `of two playlists of one name, one holding part of the other's songs, neither is written over the other by a second restore`() = runTest {
        bothSignedIn()
        b.lib.addPlaylist("Party", listOf(song("One"), song("Two")))
        phones.rounds(b, a)
        val older = a.lib.backup()
        b.lib.playlists.values.single().items = listOf(song("One"), song("Three"))
        phones.rounds(b, a)
        a.restored(older)
        phones.rounds(a, b)
        assertThat(a.lib.shown()).containsExactly("Party [One, Two]", "Party [One, Three]")
        a.lib.playlists.values.first { p -> p.items.any { it.title == "Two" } }.items = listOf(song("One"))
        phones.rounds(a, b)

        a.restored()
        phones.rounds(a, b)
        assertThat(a.lib.shown()).containsExactly("Party [One]", "Party [One, Three]")
        assertThat(b.lib.shown()).containsExactly("Party [One]", "Party [One, Three]")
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

    // ------------------------------------------------------------------------------------------------ likes

    private suspend fun Phone<*, *>.unlikes(): List<String> = sent().filterIsInstance<MirrorOp.Like>().filter { !it.on }.map { it.s.title }

    @Test fun `after a restore no question stops the likes - both sides stay, and hearts go on in both directions`() = runTest {
        a.lib.like(song("Kept"))
        a.lib.like(song("Taken off since"))
        bothSignedIn()
        a.lib.unlike(song("Taken off since"))
        b.lib.like(song("Hearted since"))
        phones.rounds(a, b)
        assertThat(b.lib.likedTitles()).containsExactly("Kept", "Hearted since")

        a.lib.liked.clear()
        a.lib.like(song("Kept"))
        a.lib.like(song("Taken off since"))
        a.restored()
        phones.rounds(a, b)
        assertThat(a.engine.status.value.question).isNull()
        assertThat(a.lib.likedTitles()).containsExactly("Kept", "Taken off since", "Hearted since")
        assertThat(b.lib.likedTitles()).containsExactly("Kept", "Taken off since", "Hearted since")

        a.lib.like(song("New here"))
        b.lib.like(song("New there"))
        a.lib.unlike(song("Kept"))
        phones.rounds(a, b)
        assertThat(a.lib.likedTitles()).containsExactly("Taken off since", "Hearted since", "New here", "New there")
        assertThat(b.lib.likedTitles()).containsExactly("Taken off since", "Hearted since", "New here", "New there")
    }

    @Test fun `a phone still asks what to do with its likes at its first sign-in, and at one after a sign-out`() = runTest {
        b.lib.like(song("Theirs"))
        b.creates()
        a.lib.like(song("Mine"))
        a.signsIn()
        assertThat(a.engine.status.value.question).isNotNull()
        assertThat(a.engine.answer(FirstMergeChoice.COMBINE)).isEqualTo(MirrorRun.Done)
        phones.rounds(a, b)
        assertThat(b.lib.likedTitles()).containsExactly("Theirs", "Mine")

        // Signed out, another person's library was put here: that these likes were joined once says nothing about its likes.
        assertThat(a.accounts.signOut()).isEqualTo(AccountResult.Ok)
        a.lib.liked.clear()
        a.lib.like(song("Another person's"))
        a.restored()
        a.signsIn()
        phones.rounds(a, b)
        assertThat(a.engine.status.value.question).isNotNull()
        assertThat(a.lib.likedTitles()).containsExactly("Another person's")
        assertThat(b.lib.likedTitles()).containsExactly("Theirs", "Mine")
    }

    @Test fun `another person's library restored while signed in takes no like out of the account, nor does the listener's next Spotify sync`() = runTest {
        a.lib.likeOn(song("Hearted"), STASH)
        a.lib.likeOn(song("On Spotify"), SPOTIFY)
        a.lib.likeOn(song("On Spotify, theirs too"), SPOTIFY)
        b.lib.services.clear()
        bothSignedIn()
        b.lib.like(song("The other phone's"))
        phones.rounds(b, a)
        val before = a.records.record!!.view.likes.filter { it.on }.associate { it.s.title to it.likedOn }
        assertThat(before).hasSize(4)

        a.lib.liked.clear()
        a.lib.likeOn(song("Their heart"), STASH)
        a.lib.likeOn(song("Their Spotify"), SPOTIFY)
        a.lib.likeOn(song("On Spotify, theirs too"), SPOTIFY)
        a.restored(mapOf(7L to FakeMirrorLibrary.Pl("Gym", listOf(song("Harder")))))
        phones.rounds(a, b)
        assertThat(a.engine.status.value.question).isNull()
        assertThat(a.unlikes()).isEmpty()
        val with = before + mapOf("Their heart" to listOf(STASH), "Their Spotify" to listOf(SPOTIFY))
        assertThat(b.records.record!!.view.likes.filter { it.on }.associate { it.s.title to it.likedOn }).isEqualTo(with)
        assertThat(b.lib.likedTitles()).containsExactly("The other phone's", "Hearted", "Their heart")

        // The listener's own Spotify list again: only what the other person's list brought goes.
        a.lib.unlike(song("Their Spotify"))
        a.lib.likeOn(song("On Spotify"), SPOTIFY)
        phones.rounds(a, b)
        assertThat(a.unlikes()).containsExactly("Their Spotify")
        assertThat(b.records.record!!.view.likes.filter { it.on }.associate { it.s.title to it.likedOn }).isEqualTo(with - "Their Spotify")
    }

    @Test fun `a heart from before likes said where they were made stays on every device after a restore from before it, with Spotify's likes left out`() = runTest {
        a.include = false
        a.lib.unknownOrigins = true // as the version that sent it read its likes
        a.lib.likeOn(song("Gooey"), STASH, SPOTIFY)
        bothSignedIn()
        assertThat(b.lib.likedTitles()).containsExactly("Gooey")
        a.lib.unknownOrigins = false

        // In the backup it is on Spotify's list only.
        a.lib.likeOn(song("Gooey"), SPOTIFY)
        a.restored()
        phones.rounds(a, b)
        assertThat(a.unlikes()).isEmpty()
        assertThat(b.lib.likedTitles()).containsExactly("Gooey")
        assertThat(a.lib.originsOf("Gooey")).containsExactly(STASH, SPOTIFY)
    }
}
