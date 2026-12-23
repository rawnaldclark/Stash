package com.stash.core.data.weblink.mirror

import com.google.common.truth.Truth.assertThat
import com.stash.core.data.weblink.FakeBrowser
import com.stash.core.data.weblink.FakeSyncServer
import com.stash.core.data.weblink.InMemoryWebLinkStore
import com.stash.core.data.weblink.PairingSession
import com.stash.core.data.weblink.WebLinkRepository
import kotlinx.coroutines.test.runTest
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * A phone linked to a browser, with no account, restores a backup. What the listener chose for the web goes on: the playlists only
 * this phone writes (a service's list, and every one while Playlists goes phone to web only) reach it as before, none twice, and
 * nothing else is sent in their place.
 */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [33])
class LinkedBrowserAfterRestoreTest {
    private val server = FakeSyncServer()
    private val store = InMemoryWebLinkStore()
    private val repo = WebLinkRepository(server, store)
    private var clock = 3_000_000L
    private val session = PairingSession(server, store, repo, phoneName = { "Pixel 5" }, now = { clock }, sleep = { clock += it })
    private val lib = FakeMirrorLibrary()
    private val records = InMemoryMirrorStore()
    private var minted = 0
    private fun newEngine() = MirrorEngine(server, store, repo, records, lib, { clock }, { "m_Phone%011d".format(++minted) })
    private var engine = newEngine()
    private lateinit var web: WebSide

    private suspend fun link() {
        val b = FakeBrowser(server, name = "Chrome on Windows")
        val link = b.openCode()
        server.onAnswered = { slot ->
            b.readAnswer(slot)
            b.reply()
        }
        session.open(link)
        session.confirm()
        repo.refresh()
        web = WebSide(server, b)
    }

    private suspend fun run(times: Int = 1) = repeat(times) { engine.sync().also { clock += 1_000 } }

    /** Every version of a playlist this phone sent, in order. */
    private fun ops() = web.ops(store.id!!.deviceId).filterIsInstance<MirrorOp.Pl>()
    private fun sent() = ops().map { "${it.name} ${it.items?.map { s -> s.title }}" }

    private fun pl(name: String, vararg titles: String, ro: Boolean = false) = FakeMirrorLibrary.Pl(name, titles.map { song(it) }, ro)

    /** The library is [backup]'s now, and the app started again. */
    private suspend fun restored(backup: Map<Long, FakeMirrorLibrary.Pl> = lib.backup()) {
        lib.restore(backup)
        records.startedAgain()
        engine = newEngine()
    }

    /** "Chill", a list Spotify syncs here, chosen for the web. */
    private suspend fun spotifyListOnTheWeb(dir: Dir = Dir.BOTH): Long {
        link()
        val chill = lib.addPlaylist("Chill", listOf(song("S1"), song("S2")), ro = true)
        engine.configure(MirrorChange(dirs = mapOf(Kind.PLAYLISTS to dir), add = listOf(chill)))
        run()
        assertThat(sent()).containsExactly("Chill [S1, S2]")
        return chill
    }

    @Test fun `a Spotify playlist on the web goes on changing there after a restore, and nothing is sent before it does`() = runTest {
        val chill = spotifyListOnTheWeb()
        restored()
        run(2)
        assertThat(sent()).hasSize(1)
        assertThat(engine.status.value.mirrored.values).containsExactly(chill)
        lib.playlists.getValue(chill).items += song("S3")
        run()
        assertThat(sent()).containsExactly("Chill [S1, S2]", "Chill [S1, S2, S3]").inOrder()
        assertThat(ops().map { it.id }.distinct()).hasSize(1)
    }

    @Test fun `an older backup under other numbers - the web shows the Spotify playlist as the phone does, and nothing else goes`() = runTest {
        for (dir in listOf(Dir.BOTH, Dir.TO_PHONE)) with(LinkedBrowserAfterRestoreTest()) {
            spotifyListOnTheWeb(dir)
            restored(mapOf(100L to pl("Other", "O1", ro = true), 7L to pl("Chill", "S1", ro = true)))
            run(3)
            assertThat(sent()).containsExactly("Chill [S1, S2]", "Chill [S1]").inOrder()
            assertThat(engine.status.value.mirrored.values).containsExactly(7L)
            assertThat(web.config()!!.ids).hasSize(1)
        }
    }

    @Test fun `a restored library that leaves it in doubt which playlist was on the web sends none in its place`() = runTest {
        val backups = listOf(
            mapOf(7L to pl("Chill", "A1", ro = true), 8L to pl("Chill", "B1", ro = true)), // two of that name
            mapOf(7L to pl("Chill", "Mine")), // one of the listener's own, with the name of Spotify's
            mapOf(7L to pl("Gym", "G1", ro = true)), // none
        )
        for (backup in backups) with(LinkedBrowserAfterRestoreTest()) {
            spotifyListOnTheWeb()
            restored(backup)
            run(3)
            assertThat(engine.status.value.lastRunOk).isTrue()
            assertThat(sent()).hasSize(1)
            assertThat(engine.status.value.mirrored).isEmpty()
        }
    }

    @Test fun `one playlist here and two of its name on the web - it is sent in place of neither after a restore`() = runTest {
        link()
        val one = lib.addPlaylist("Chill", listOf(song("S1")), ro = true)
        val two = lib.addPlaylist("Chill", listOf(song("T1")), ro = true)
        engine.configure(MirrorChange(dirs = mapOf(Kind.PLAYLISTS to Dir.BOTH), add = listOf(one, two)))
        run()
        assertThat(sent()).containsExactly("Chill [S1]", "Chill [T1]")
        restored(mapOf(7L to pl("Chill", "T1", ro = true)))
        run(3)
        assertThat(engine.status.value.lastRunOk).isTrue()
        assertThat(sent()).hasSize(2)
        assertThat(engine.status.value.mirrored).isEmpty()
    }

    @Test fun `a Spotify playlist deleted everywhere isn't sent again after a restore of a backup from before`() = runTest {
        val chill = spotifyListOnTheWeb()
        val backup = lib.backup()
        engine.load()
        engine.beforeDelete(chill, everywhere = true)
        lib.playlists.remove(chill)
        run(2)
        assertThat(sent()).containsExactly("Chill [S1, S2]", "Chill null").inOrder()
        restored(backup)
        run(3)
        assertThat(engine.status.value.lastRunOk).isTrue()
        assertThat(sent()).hasSize(2)
    }

    @Test fun `phone to web - an own playlist goes on after a restore, and ticked again it is still one on the web`() = runTest {
        link()
        val mine = lib.addPlaylist("Road trip", listOf(song("R1"), song("R2")))
        engine.configure(MirrorChange(dirs = mapOf(Kind.PLAYLISTS to Dir.TO_WEB), add = listOf(mine)))
        run()
        restored(mapOf(3L to pl("Road trip", "R1", "R9")))
        run()
        engine.configure(MirrorChange(add = listOf(3L)))
        run(2)
        assertThat(sent()).containsExactly("Road trip [R1, R2]", "Road trip [R1, R9]").inOrder()
        assertThat(web.config()!!.ids).hasSize(1)
    }

    @Test fun `phone to web - what the web changed last isn't written over after a restore by the playlist of that name here`() = runTest {
        link()
        val mine = lib.addPlaylist("Road trip", listOf(song("R1"), song("R2")))
        engine.configure(MirrorChange(dirs = mapOf(Kind.PLAYLISTS to Dir.TO_WEB), add = listOf(mine)))
        run()
        val id = web.config()!!.ids.single()
        web.post(MirrorOp.Pl(id, web.at(), null, "Road trip", listOf(song("Web's"))))
        run()
        restored()
        run(3)
        assertThat(engine.status.value.lastRunOk).isTrue()
        assertThat(sent()).containsExactly("Road trip [R1, R2]")
    }

    /** "Evening", made on the web and written here for it, with Playlists turned to phone to web since. */
    private suspend fun madeOnTheWebThenPhoneToWeb(): Map.Entry<Long, FakeMirrorLibrary.Pl> {
        link()
        web.configure(playlists = Dir.BOTH, ids = listOf("m_WebPlaylist00001"))
        val since = web.head
        web.post(MirrorOp.Pl("m_WebPlaylist00001", web.at(), null, "Evening", listOf(song("E1"))), MirrorOp.Joined(Kind.PLAYLISTS, since))
        run()
        engine.configure(MirrorChange(dirs = mapOf(Kind.PLAYLISTS to Dir.TO_WEB)))
        return lib.playlists.entries.single()
    }

    @Test fun `phone to web - a playlist made on the web goes on after a restore, also when the phone never sent it before`() = runTest {
        val evening = madeOnTheWebThenPhoneToWeb().key
        run()
        restored()
        run(2)
        assertThat(sent()).isEmpty()
        assertThat(engine.status.value.mirrored).containsExactly("m_WebPlaylist00001", evening)
        assertThat(lib.playlists.getValue(evening).copyOf).isEqualTo("m_WebPlaylist00001")
        lib.playlists.getValue(evening).items += song("E2")
        run()
        assertThat(ops().map { it.id to it.items!!.map { s -> s.title } }).containsExactly("m_WebPlaylist00001" to listOf("E1", "E2"))
    }

    @Test fun `phone to web - a playlist made on the web and changed there since isn't written over after a restore`() = runTest {
        madeOnTheWebThenPhoneToWeb()
        web.post(MirrorOp.Pl("m_WebPlaylist00001", web.at(), null, "Evening", listOf(song("E1"), song("Web's"))))
        run()
        restored()
        run(3)
        assertThat(engine.status.value.lastRunOk).isTrue()
        assertThat(sent()).isEmpty()
    }

    @Test fun `a playlist made on the web and sent from the phone since keeps its lasting id through a restore`() = runTest {
        val evening = madeOnTheWebThenPhoneToWeb()
        evening.value.items += song("E2")
        run()
        assertThat(sent()).containsExactly("Evening [E1, E2]")

        restored()
        var known: Long? = null
        lib.beforeKeyBack = { _, id -> known = records.record!!.map[id]?.localId }
        run(2)
        assertThat(known).isEqualTo(evening.key) // before it has that id again: see [MirrorEngine.keysBack]
        assertThat(engine.status.value.mirrored).containsExactly("m_WebPlaylist00001", evening.key)
        assertThat(lib.playlists.getValue(evening.key).copyOf).isEqualTo("m_WebPlaylist00001")
        assertThat(sent()).hasSize(1)
    }

    @Test fun `an app killed while the listener's choice of playlists is taken up doubles none, here or on the web`() = runTest {
        for (stopAt in 1..3) with(LinkedBrowserAfterRestoreTest()) {
            link()
            val ids = (1..3).map { "m_WebPlaylist0000$it" }
            web.configure(playlists = Dir.BOTH, ids = ids)
            val since = web.head
            val pls = ids.mapIndexed { i, id -> MirrorOp.Pl(id, web.at(), null, "Playlist $i", listOf(song("Song $i"), song("New"))) }
            web.post(*pls.toTypedArray(), MirrorOp.Joined(Kind.PLAYLISTS, since))
            run()
            // An older backup, and the listener ticks the three before the phone has synced again.
            restored(lib.backup().mapValues { (_, p) -> pl(p.name, p.items.first().title) })
            var writes = 0
            lib.beforePut = { if (++writes == stopAt) throw IllegalStateException("the app was killed") }
            assertThat(engine.configure(MirrorChange(add = lib.playlists.keys.toList()))).isNotEqualTo(MirrorRun.Done)
            // What was taken up before that is known for good.
            assertThat(records.record!!.map).hasSize(stopAt - 1)
            lib.beforePut = null
            engine = newEngine()
            run(2)
            assertThat(lib.playlists.values.map { p -> "${p.name} ${p.items.map { it.title }}" }).isEqualTo((0..2).map { "Playlist $it [Song $it, New]" })
            assertThat(engine.status.value.mirrored.keys).containsExactlyElementsIn(ids)
            assertThat(web.config()!!.ids).containsExactlyElementsIn(ids)
            assertThat(sent()).isEmpty()
        }
    }

    @Test fun `likes ask nothing again after a restore, and do once they were turned off and on`() = runTest {
        link()
        lib.like(song("Here"))
        web.configure(likes = Dir.BOTH)
        web.post(MirrorOp.Like(song("There"), true, web.at()), MirrorOp.Joined(Kind.LIKES, web.config()!!.likes.since))
        run()
        engine.answer(FirstMergeChoice.COMBINE)
        run()
        assertThat(lib.likedTitles()).containsExactly("Here", "There")

        lib.like(song("Only in the backup"))
        restored()
        run()
        assertThat(engine.status.value.question).isNull()
        assertThat(web.ops(store.id!!.deviceId).filterIsInstance<MirrorOp.Like>().map { it.s.title to it.on })
            .containsExactly("Here" to true, "Only in the backup" to true).inOrder()

        web.configure(likes = Dir.OFF)
        run()
        lib.like(song("While it was off"))
        web.configure(likes = Dir.BOTH)
        web.post(MirrorOp.Like(song("There again"), true, web.at()), MirrorOp.Joined(Kind.LIKES, web.config()!!.likes.since))
        run()
        assertThat(engine.status.value.question).isNotNull()
    }
}
