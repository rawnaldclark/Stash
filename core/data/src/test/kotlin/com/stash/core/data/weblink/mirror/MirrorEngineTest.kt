package com.stash.core.data.weblink.mirror

import com.google.common.truth.Truth.assertThat
import com.stash.core.data.weblink.FakeBrowser
import com.stash.core.data.weblink.FakeSyncServer
import com.stash.core.data.weblink.InMemoryWebLinkStore
import com.stash.core.data.weblink.PairingSession
import com.stash.core.data.weblink.PairingState
import com.stash.core.data.weblink.SyncCrypto
import com.stash.core.data.weblink.SyncErrorCode
import com.stash.core.data.weblink.SyncResult
import com.stash.core.data.weblink.WebLinkRepository
import com.stash.core.data.weblink.merge.PlVersion
import com.stash.core.data.weblink.merge.PlayRec
import com.stash.core.data.weblink.merge.PlaylistMerge
import com.stash.core.data.weblink.merge.SyncHashes
import com.stash.core.model.weblink.Hlc
import kotlinx.coroutines.test.runTest
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The phone's mirror against a scripted browser (sync-v1 §5.2–5.4, §7): each first-merge choice, LWW likes with tombstones,
 * grow-only plays and both clears, three-way playlists with edits on both sides, read-only playlists, compaction (never over a
 * gap), a key change, and offline then online.
 */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [33])
class MirrorEngineTest {
    private val server = FakeSyncServer()
    private val store = InMemoryWebLinkStore()
    private val repo = WebLinkRepository(server, store)
    private var clock = 3_000_000L
    private val session = PairingSession(server, store, repo, phoneName = { "Pixel 5" }, now = { clock }, sleep = { clock += it })
    private val lib = FakeMirrorLibrary()
    private val records = InMemoryMirrorStore()
    private var minted = 0

    /**
     * The most one pushed batch seals to: the app's part, unless a test sets [SMALL_PART] before the engine is first used. Filling
     * the app's 768,000 bytes takes 20,000 songs of random words, and the engine's run is real CPU on Dispatchers.IO, never the
     * test scheduler: L-N5 at that size took 44 s on an idle PC and over 60 s on a loaded CI runner, past runTest's timeout.
     */
    private var partBytes = SyncCrypto.PART_BYTES
    private val engine by lazy { MirrorEngine(server, store, repo, records, lib, { clock }, { "m_Phone%011d".format(++minted) }, partBytes) }
    private lateinit var web: WebSide
    private val me: String get() = store.id!!.deviceId

    private suspend fun link(): FakeBrowser {
        val b = FakeBrowser(server, name = "Chrome on Windows")
        val link = b.openCode()
        server.onAnswered = { slot ->
            b.readAnswer(slot)
            b.reply()
        }
        session.open(link)
        assertThat(session.confirm()).isEqualTo(PairingState.Linked("Chrome on Windows", b.deviceId))
        repo.refresh()
        web = WebSide(server, b)
        return b
    }

    private suspend fun run() = engine.sync().also { clock += 1_000 }

    private fun likeOps(device: String) = web.ops(device).filterIsInstance<MirrorOp.Like>()

    // ------------------------------------------------------------------------------------------------ likes, first merge

    /** The browser turned likes on and shared its own (B, C); the phone holds A, B. */
    private suspend fun browserTurnsLikesOn(dir: Dir = Dir.BOTH) {
        lib.like(song("A"))
        lib.like(song("B"))
        web.configure(likes = dir)
        val since = web.head
        web.post(MirrorOp.Like(song("B"), true, web.at()), MirrorOp.Like(song("C"), true, web.at()), MirrorOp.Joined(Kind.LIKES, since))
    }

    @Test fun `both sides hold likes, the phone asks, and Combine keeps both everywhere`() = runTest {
        link()
        browserTurnsLikesOn()
        assertThat(run()).isEqualTo(MirrorRun.Done)
        val q = engine.status.value.question!!
        assertThat(listOf(q.here, q.there, q.both, q.combined, if (q.oneWay) 1 else 0)).containsExactly(2, 2, 1, 3, 0).inOrder()
        assertThat(lib.likedTitles()).containsExactly("A", "B") // nothing changes before the answer

        assertThat(engine.answer(FirstMergeChoice.COMBINE)).isEqualTo(MirrorRun.Done)
        assertThat(lib.likedTitles()).containsExactly("A", "B", "C")
        // The phone sends what the space lacks (A) and its `joined` mark.
        assertThat(likeOps(me).map { it.s.title to it.on }).containsExactly("A" to true)
        assertThat(web.ops(me).filterIsInstance<MirrorOp.Joined>().single().kind).isEqualTo(Kind.LIKES)
        assertThat(engine.status.value.question).isNull()
    }

    @Test fun `every like here is already there - no question, the other side's extras come here (as Combine)`() = runTest {
        link()
        lib.like(song("B"))
        lib.like(song("D"))
        web.configure(likes = Dir.BOTH)
        val since = web.head
        web.post(*listOf("A", "B", "C", "D").map { MirrorOp.Like(song(it), true, web.at()) }.toTypedArray(), MirrorOp.Joined(Kind.LIKES, since))
        assertThat(run()).isEqualTo(MirrorRun.Done)
        assertThat(engine.status.value.question).isNull()
        assertThat(lib.likedTitles()).containsExactly("A", "B", "C", "D")
        // Nothing of this phone's was missing there: no like to send, only the `joined` mark.
        assertThat(likeOps(me)).isEmpty()
        assertThat(web.ops(me).filterIsInstance<MirrorOp.Joined>().single().kind).isEqualTo(Kind.LIKES)
        assertThat(engine.status.value.joined).contains(Kind.LIKES)
    }

    @Test fun `web to phone only, every like here already there - Add and Replace end the same, so neither is asked`() = runTest {
        link()
        lib.like(song("A"))
        web.configure(likes = Dir.TO_PHONE)
        val since = web.head
        web.post(MirrorOp.Like(song("A"), true, web.at()), MirrorOp.Like(song("B"), true, web.at()), MirrorOp.Joined(Kind.LIKES, since))
        run()
        assertThat(engine.status.value.question).isNull()
        assertThat(lib.likedTitles()).containsExactly("A", "B")
        assertThat(likeOps(me)).isEmpty()
    }

    @Test fun `Use the browser's, the phone's extras go, except a Spotify like it can't undo, which isn't sent back`() = runTest {
        link()
        lib.like(song("S"), external = true)
        browserTurnsLikesOn()
        run()
        engine.answer(FirstMergeChoice.THEIRS)
        assertThat(lib.likedTitles()).containsExactly("B", "C", "S")
        assertThat(likeOps(me)).isEmpty()
        run()
        assertThat(likeOps(me)).isEmpty()
    }

    @Test fun `Use this phone's, the browser's extras get tombstones`() = runTest {
        link()
        browserTurnsLikesOn()
        run()
        engine.answer(FirstMergeChoice.MINE)
        assertThat(lib.likedTitles()).containsExactly("A", "B")
        assertThat(likeOps(me).map { it.s.title to it.on }).containsExactly("A" to true, "C" to false)
    }

    @Test fun `web to phone only offers Add or Replace, never Use this phone's`() = runTest {
        link()
        browserTurnsLikesOn(Dir.TO_PHONE)
        run()
        assertThat(engine.status.value.question!!.oneWay).isTrue()
        engine.answer(FirstMergeChoice.MINE)
        assertThat(engine.status.value.question).isNotNull() // not an answer one-way
        engine.answer(FirstMergeChoice.THEIRS)
        assertThat(lib.likedTitles()).containsExactly("B", "C")
        assertThat(likeOps(me)).isEmpty() // the phone only receives
    }

    @Test fun `the phone waits for the browser's joined mark before it compares`() = runTest {
        link()
        lib.like(song("A"))
        web.configure(likes = Dir.BOTH)
        run()
        assertThat(engine.status.value.waiting).isTrue()
        assertThat(engine.status.value.question).isNull()
        assertThat(web.ops(me)).isEmpty() // nothing of that kind is sent while it waits
        web.post(MirrorOp.Joined(Kind.LIKES, web.config()!!.likes.since)) // the browser had no likes
        run()
        assertThat(engine.status.value.waiting).isFalse()
        assertThat(likeOps(me).map { it.s.title }).containsExactly("A") // nothing there: combined without asking
    }

    @Test fun `the phone turning likes on joins at once and sends everything`() = runTest {
        link()
        lib.like(song("A"))
        engine.configure(MirrorChange(dirs = mapOf(Kind.LIKES to Dir.BOTH)))
        val cfg = web.config()!!
        assertThat(cfg.likes.by).isEqualTo(me)
        assertThat(likeOps(me).map { it.s.title }).containsExactly("A")
    }

    // ------------------------------------------------------------------------------------------------ likes, LWW

    private suspend fun likesMirroring() {
        browserTurnsLikesOn()
        run()
        engine.answer(FirstMergeChoice.COMBINE)
    }

    @Test fun `last writer wins, an unlike from the web goes, a stale like doesn't come back, a phone like offline goes later`() = runTest {
        link()
        likesMirroring()
        web.wall = server.serverNow + 60_000
        web.post(MirrorOp.Like(song("A"), false, web.at()))
        run()
        assertThat(lib.likedTitles()).containsExactly("B", "C")
        // A like of A stamped before the unlike (a device with an old clock): ignored.
        web.post(MirrorOp.Like(song("A"), true, Hlc(1_000, 0, web.id)))
        run()
        assertThat(lib.likedTitles()).doesNotContain("A")

        // Offline: the like waits in the diff, then goes.
        lib.like(song("D"))
        server.failNext("postLog", SyncResult.Error(503, "unavailable"))
        assertThat(run()).isInstanceOf(MirrorRun.Retry::class.java)
        assertThat(likeOps(me).map { it.s.title }).doesNotContain("D")
        assertThat(run()).isEqualTo(MirrorRun.Done)
        assertThat(likeOps(me).last().let { it.s.title to it.on }).isEqualTo("D" to true)
    }

    @Test fun `a phone edit not sent yet wins over a remote op read in the same run`() = runTest {
        link()
        likesMirroring()
        lib.unlike(song("B")) // here, not sent
        web.post(MirrorOp.Like(song("B"), true, web.at())) // a browser re-like, read in the same run
        run()
        assertThat(lib.likedTitles()).doesNotContain("B")
        assertThat(likeOps(me).last().let { it.s.title to it.on }).isEqualTo("B" to false)
    }

    // -- A run that stops (review M1): the library is written before the base moves, and the next run starts from the last save

    @Test fun `M1 - a like that couldn't be written here comes in on the next run and is never sent back as an unlike`() = runTest {
        link()
        likesMirroring()
        web.post(MirrorOp.Like(song("D"), true, web.at()))
        lib.failLikes = 1 // the library refuses the like once (a full disk, a lock)
        assertThat(run()).isInstanceOf(MirrorRun.Retry::class.java)
        assertThat(lib.likedTitles()).doesNotContain("D")

        assertThat(run()).isEqualTo(MirrorRun.Done)
        assertThat(lib.likedTitles()).contains("D")
        assertThat(likeOps(me).filter { !it.on }.map { it.s.title }).doesNotContain("D")
    }

    @Test fun `M1 - a clear of other devices' plays that couldn't be done here is done on the next run`() = runTest {
        link()
        lib.plays += PlayRec(song("Mine"), 1_000)
        lib.plays += PlayRec(song("Other old"), 1_500, "d_other0000000000")
        web.configure(plays = Dir.BOTH)
        val since = web.head
        web.post(MirrorOp.ClearPlays(2_000, web.at(), all = true), MirrorOp.Joined(Kind.PLAYS, since))
        lib.failDrops = 1
        assertThat(run()).isInstanceOf(MirrorRun.Retry::class.java)
        assertThat(lib.plays.map { it.s.title }).contains("Other old")

        assertThat(run()).isEqualTo(MirrorRun.Done)
        assertThat(lib.plays.map { it.s.title }).contains("Mine")
        assertThat(lib.plays.map { it.s.title }).doesNotContain("Other old")
    }

    @Test fun `M1 - the listener's answer outlives a run that stops after it`() = runTest {
        link()
        browserTurnsLikesOn()
        run()
        lib.failLikes = 1 // Combine's own like write fails: the run stops after the answer was given
        assertThat(engine.answer(FirstMergeChoice.COMBINE)).isInstanceOf(MirrorRun.Retry::class.java)

        assertThat(run()).isEqualTo(MirrorRun.Done)
        assertThat(engine.status.value.question).isNull() // never asked again
        assertThat(lib.likedTitles()).containsExactly("A", "B", "C")
    }

    @Test fun `M1 - a playlist chosen in a run that stops later is still mirrored by the next one`() = runTest {
        link()
        web.configure(playlists = Dir.BOTH, ids = listOf("m_WebPlaylist00007"))
        val since = web.head
        web.post(MirrorOp.Pl("m_WebPlaylist00007", web.at(), null, "Web mix", listOf(song("W1"))), MirrorOp.Joined(Kind.PLAYLISTS, since))
        val p = lib.addPlaylist("Mine", listOf(song("M1")))
        lib.failPut = true // the settings go in with "Mine" chosen; then writing the web's playlist here fails
        assertThat(engine.configure(MirrorChange(add = listOf(p)))).isInstanceOf(MirrorRun.Retry::class.java)
        lib.failPut = false

        assertThat(run()).isEqualTo(MirrorRun.Done)
        val mid = web.config()!!.ids.single { it != "m_WebPlaylist00007" }
        assertThat(engine.status.value.mirrored[mid]).isEqualTo(p)
        assertThat(web.ops(me).filterIsInstance<MirrorOp.Pl>().map { it.id to it.name }).contains(mid to "Mine")
    }

    // -- What a pull applied is saved page by page (review M-a): an entry read again would undo an edit made here since ---------

    @Test fun `M-a - a run that stops after a page of the log keeps what it applied - a like given again here is never undone`() = runTest {
        link()
        likesMirroring()
        server.logPage = 1
        web.wall = server.serverNow + 60_000
        web.post(MirrorOp.Like(song("B"), false, web.at())) // the browser unlikes B
        val unlike = web.head
        web.post(MirrorOp.Like(song("D"), true, web.at())) // on the next page
        server.failLogAfter = unlike // that page never comes
        assertThat(run()).isNotEqualTo(MirrorRun.Done)
        assertThat(lib.likedTitles()).doesNotContain("B")

        server.failLogAfter = null
        lib.like(song("B")) // the listener likes it again
        assertThat(run()).isEqualTo(MirrorRun.Done)
        assertThat(lib.likedTitles()).containsAtLeast("B", "D")
        assertThat(likeOps(me).last { it.s.title == "B" }.on).isTrue()
    }

    @Test fun `M-a - an entry in a newer format stops its page, and what the page applied before it stays applied`() = runTest {
        link()
        likesMirroring()
        web.wall = server.serverNow + 60_000
        web.post(MirrorOp.Like(song("B"), false, web.at()))
        val unlike = web.head
        web.postText(MirrorWire.opsJson(web.id, listOf(MirrorOp.Like(song("E"), true, web.at()))).replace("\"v\":1", "\"v\":9"))
        assertThat(run()).isInstanceOf(MirrorRun.Failed::class.java)
        assertThat(lib.likedTitles()).doesNotContain("B")
        // Saved up to the unlike: the next run never reads it again over a like given here meanwhile.
        assertThat(records.record!!.seen).isEqualTo(unlike)
        assertThat(records.record!!.baseLikes.single { it.s.title == "B" }.on).isFalse()
    }

    @Test fun `a like the phone can't hold isn't sent back as an unlike`() = runTest {
        link()
        lib.unholdable += "Ghost"
        likesMirroring()
        web.post(MirrorOp.Like(song("Ghost"), true, web.at()))
        run()
        lib.like(song("Real"))
        run()
        assertThat(likeOps(me).filter { !it.on }.map { it.s.title }).isEmpty()
    }

    // ------------------------------------------------------------------ a browser's likes and plays, sent on through the phone

    @Test fun `a first merge sends nothing on to the services, a browser's live like and unlike do`() = runTest {
        link()
        likesMirroring() // Combine took the browser's B and C: never sent on
        run()
        assertThat(lib.likedTitles()).containsExactly("A", "B", "C")
        assertThat(lib.sentOn).isEmpty()

        web.post(MirrorOp.Like(song("D"), true, web.at()))
        run()
        assertThat(lib.sentOn).containsExactly("D" to true)
        web.wall = server.serverNow + 60_000
        web.post(MirrorOp.Like(song("D"), false, web.at()))
        run()
        assertThat(lib.sentOn).containsExactly("D" to true, "D" to false).inOrder()

        // A heart made here goes out to the browser only: it already went on through LikeCoordinator when it was made
        lib.like(song("E"))
        run()
        assertThat(lib.sentOn.map { it.first }).doesNotContain("E")
    }

    @Test fun `phone first - the browser's first merge arrives as ordinary ops and none of it goes on`() = runTest {
        link()
        engine.configure(MirrorChange(dirs = mapOf(Kind.LIKES to Dir.BOTH))) // the phone joins at once, waiting for no one
        val since = web.config()!!.likes.since
        // The browser's first merge: its likes from before the link, split over two pushes, the joined mark in the last
        web.post(MirrorOp.Like(song("Old 1"), true, web.at()), MirrorOp.Like(song("Old 2"), true, web.at()))
        web.post(MirrorOp.Like(song("Old 3"), true, web.at()), MirrorOp.Joined(Kind.LIKES, since))
        run()
        assertThat(lib.likedTitles()).containsAtLeast("Old 1", "Old 2", "Old 3")
        assertThat(lib.sentOn).isEmpty()

        // After it, a heart on the web goes on
        web.post(MirrorOp.Like(song("New"), true, web.at()))
        run()
        assertThat(lib.sentOn).containsExactly("New" to true)
    }

    @Test fun `a push that changes more than 5 likes at once is a bulk change, never sent on, even split in parts`() = runTest {
        link()
        likesMirroring()
        // A Spotify-export import on the web: one push, one stamp
        val import = web.at()
        web.post(*(1..6).map { MirrorOp.Like(song("Imported $it"), true, import) }.toTypedArray())
        // A push of the same stamp read in two batches (the parts of a split push): 3 + 3
        val split = web.at()
        web.post(*(1..3).map { MirrorOp.Like(song("Part A $it"), true, split) }.toTypedArray())
        web.post(*(1..3).map { MirrorOp.Like(song("Part B $it"), true, split) }.toTypedArray())
        // Five hearts in one push are still hearts
        val hearts = web.at()
        web.post(*(1..5).map { MirrorOp.Like(song("Heart $it"), true, hearts) }.toTypedArray())
        run()

        assertThat(lib.likedTitles()).containsAtLeast("Imported 6", "Part B 3", "Heart 5")
        assertThat(lib.sentOn.map { it.first }).containsExactly("Heart 1", "Heart 2", "Heart 3", "Heart 4", "Heart 5")
    }

    @Test fun `one run sends on only the newest 20 of a browser's like changes, the rest stay likes here`() = runTest {
        link()
        likesMirroring()
        val all = (1..25).map { "Heart $it" }
        all.chunked(5).forEach { push -> web.post(*push.map { MirrorOp.Like(song(it), true, web.at()) }.toTypedArray()) }
        run()
        assertThat(lib.likedTitles()).containsAtLeastElementsIn(all)
        assertThat(lib.sentOn.map { it.first }).containsExactlyElementsIn(all.drop(5)).inOrder()

        // The next run has room again
        web.post(MirrorOp.Like(song("Next"), true, web.at()))
        run()
        assertThat(lib.sentOn).hasSize(MirrorEngine.MAX_LIKES_ONWARD + 1)
        assertThat(lib.sentOn.last()).isEqualTo("Next" to true)
    }

    @Test fun `a like and an unlike of the same song in one run send nothing`() = runTest {
        link()
        likesMirroring()
        web.post(MirrorOp.Like(song("Changed mind"), true, web.at()))
        web.post(MirrorOp.Like(song("Changed mind"), false, web.at()))
        run()
        assertThat(lib.likedTitles()).doesNotContain("Changed mind")
        assertThat(lib.sentOn).isEmpty()
    }

    @Test fun `a browser's plays read live may go on to YouTube history, never the ones a first merge brings`() = runTest {
        link()
        web.configure(plays = Dir.BOTH)
        val since = web.head
        web.post(MirrorOp.Play(song("Before"), 2_000), MirrorOp.Joined(Kind.PLAYS, since))
        run()
        assertThat(lib.plays.map { it.s.title }).contains("Before")
        assertThat(lib.livePlays).isEmpty()

        web.post(MirrorOp.Play(song("Live"), 3_000))
        run()
        assertThat(lib.livePlays).containsExactly("Live")
    }

    @Test fun `phone first - the plays a browser's first merge sends are not live`() = runTest {
        link()
        engine.configure(MirrorChange(dirs = mapOf(Kind.PLAYS to Dir.BOTH)))
        val since = web.config()!!.plays.since
        web.post(MirrorOp.Play(song("Its old play"), 2_000), MirrorOp.Joined(Kind.PLAYS, since))
        run()
        assertThat(lib.plays.map { it.s.title }).contains("Its old play")
        assertThat(lib.livePlays).isEmpty()

        web.post(MirrorOp.Play(song("Live"), 3_000))
        run()
        assertThat(lib.livePlays).containsExactly("Live")
    }

    @Test fun `a playlist song the phone can't hold isn't sent back as removed`() = runTest {
        link()
        lib.unholdable += "Ghost"
        web.configure(playlists = Dir.BOTH, ids = listOf("m_WebPlaylist00002"))
        val since = web.head
        web.post(MirrorOp.Pl("m_WebPlaylist00002", web.at(), null, "Mix", listOf(song("One"), song("Ghost"))), MirrorOp.Joined(Kind.PLAYLISTS, since))
        run()
        run()
        assertThat(web.ops(me).filterIsInstance<MirrorOp.Pl>()).isEmpty()
    }

    @Test fun `a playlist song the phone couldn't hold comes in with the same version once it can`() = runTest {
        link()
        lib.unholdable += "Ghost"
        val mix = webPlaylist("m_WebPlaylist00002", listOf("One", "Ghost"))
        assertThat(lib.playlists.getValue(mix).items.map { it.title }).containsExactly("One")
        lib.unholdable.clear() // its file was imported here since
        web.configure(playlists = Dir.OFF)
        run()
        assertThat(webPlaylist("m_WebPlaylist00002", listOf("One", "Ghost"))).isEqualTo(mix) // turned on again, the web sends it again
        assertThat(lib.playlists.getValue(mix).items.map { it.title }).containsExactly("One", "Ghost").inOrder()
        assertThat(web.ops(me).filterIsInstance<MirrorOp.Pl>()).isEmpty()
    }

    // ------------------------------------------------------------------------------------------------ Phase 6 review

    /** The web sends playlist [items] under [mid]; returns the phone's local id for it. */
    private suspend fun webPlaylist(mid: String, items: List<String>): Long {
        web.configure(playlists = Dir.BOTH, ids = listOf(mid))
        val since = web.head
        web.post(MirrorOp.Pl(mid, web.at(), null, "Mix", items.map { song(it) }), MirrorOp.Joined(Kind.PLAYLISTS, since))
        run()
        return lib.playlists.entries.single { it.value.name == "Mix" }.key
    }

    private fun lastPl() = web.ops(me).filterIsInstance<MirrorOp.Pl>().lastOrNull()

    private fun lastWebHash(mid: String): String {
        val pl = web.ops(web.id).filterIsInstance<MirrorOp.Pl>().last { it.id == mid }
        return SyncHashes.playlistHash(pl.name, pl.items, pl.follow)
    }

    @Test fun `B2 - a song the phone can't hold stays in place in every version it sends after a local edit`() = runTest {
        link()
        lib.unholdable += "Ghost"
        val id = webPlaylist("m_WebPlaylist00003", listOf("One", "Ghost", "Two"))
        assertThat(lib.playlists.getValue(id).items.map { it.title }).containsExactly("One", "Two").inOrder()
        lib.playlists.getValue(id).items = lib.playlists.getValue(id).items + song("Three")
        run()
        assertThat(lastPl()!!.items!!.map { it.title }).containsExactly("One", "Ghost", "Two", "Three").inOrder()
        // And again after another edit (the carried song survives every push).
        lib.playlists.getValue(id).items = listOf(song("Zero")) + lib.playlists.getValue(id).items
        run()
        assertThat(lastPl()!!.items!!.map { it.title }).containsExactly("Zero", "One", "Ghost", "Two", "Three").inOrder()
    }

    @Test fun `B2 - a repeated song the library keeps once is carried, not removed`() = runTest {
        link()
        val id = webPlaylist("m_WebPlaylist00004", listOf("A", "A", "B"))
        assertThat(lib.playlists.getValue(id).items.map { it.title }).containsExactly("A", "B").inOrder()
        lib.playlists.getValue(id).items = lib.playlists.getValue(id).items + song("C")
        run()
        assertThat(lastPl()!!.items!!.map { it.title }).containsExactly("A", "A", "B", "C").inOrder()
    }

    @Test fun `B2 - a matcher failure aborts the run, writes nothing and never pushes an emptied playlist`() = runTest {
        link()
        val id = webPlaylist("m_WebPlaylist00005", listOf("One", "Two"))
        lib.failPut = true
        web.post(MirrorOp.Pl("m_WebPlaylist00005", web.at(), lastWebHash("m_WebPlaylist00005"), "Mix", listOf(song("One"), song("Two"), song("New"))))
        assertThat(run()).isInstanceOf(MirrorRun.Retry::class.java)
        assertThat(lib.playlists.getValue(id).items.map { it.title }).containsExactly("One", "Two").inOrder()
        assertThat(web.ops(me).filterIsInstance<MirrorOp.Pl>()).isEmpty()
        lib.failPut = false
        assertThat(run()).isEqualTo(MirrorRun.Done)
        assertThat(lib.playlists.getValue(id).items.map { it.title }).containsExactly("One", "Two", "New").inOrder()
    }

    @Test fun `B5 S5 - a mirrored playlist gone without a choice (unfollow, a Home delete) is Only here, never deleted elsewhere`() = runTest {
        link()
        val p = lib.addPlaylist("Run", listOf(song("R1")))
        engine.configure(MirrorChange(dirs = mapOf(Kind.PLAYLISTS to Dir.BOTH), add = listOf(p)))
        val mid = web.config()!!.ids.single()
        lib.playlists.remove(p) // deleted by a path that asked nothing
        run()
        assertThat(web.ops(me).filterIsInstance<MirrorOp.Pl>().none { it.items == null }).isTrue()
        assertThat(web.config()!!.ids).doesNotContain(mid)
    }

    @Test fun `R-S2 - a playlist removed without the dialog isn't brought back by a remote edit pulled before the push`() = runTest {
        link()
        val p = lib.addPlaylist("Run", listOf(song("R1")))
        engine.configure(MirrorChange(dirs = mapOf(Kind.PLAYLISTS to Dir.BOTH), add = listOf(p)))
        val mid = web.config()!!.ids.single()
        val sent = web.ops(me).filterIsInstance<MirrorOp.Pl>().single()
        lib.playlists.remove(p) // an unfollow, a Home delete: no choice asked
        web.post(MirrorOp.Pl(mid, web.at(), SyncHashes.playlistHash(sent.name, sent.items, sent.follow), "Run", listOf(song("R1"), song("R2"))))
        run()
        assertThat(lib.playlists.values.none { it.name == "Run" }).isTrue()
        assertThat(web.config()!!.ids).doesNotContain(mid)
        assertThat(web.ops(me).filterIsInstance<MirrorOp.Pl>().none { it.items == null }).isTrue()
    }

    @Test fun `R-S4 - Everywhere is offered only when the phone sends playlists and has joined, otherwise it is Only here`() = runTest {
        link()
        val p = lib.addPlaylist("Run", listOf(song("R1")))
        engine.configure(MirrorChange(dirs = mapOf(Kind.PLAYLISTS to Dir.BOTH), add = listOf(p)))
        assertThat(engine.canDeleteEverywhere(p)).isTrue()
        engine.configure(MirrorChange(dirs = mapOf(Kind.PLAYLISTS to Dir.TO_PHONE)))
        assertThat(engine.isMirrored(p)).isTrue()
        assertThat(engine.canDeleteEverywhere(p)).isFalse()
        val mid = web.config()!!.ids.single()
        engine.beforeDelete(p, everywhere = true) // a stale dialog: refused, Only here
        lib.playlists.remove(p)
        run()
        assertThat(web.ops(me).filterIsInstance<MirrorOp.Pl>().none { it.items == null }).isTrue()
        assertThat(web.config()!!.ids).doesNotContain(mid)
    }

    @Test fun `B5 - Everywhere, chosen in the dialog, deletes it on every device`() = runTest {
        link()
        val p = lib.addPlaylist("Run", listOf(song("R1")))
        engine.configure(MirrorChange(dirs = mapOf(Kind.PLAYLISTS to Dir.BOTH), add = listOf(p)))
        val mid = web.config()!!.ids.single()
        engine.beforeDelete(p, everywhere = true)
        lib.playlists.remove(p)
        run()
        assertThat(lastPl()!!.items).isNull()
        // Later runs keep its id chosen, so a device reading the delete afterwards still applies it (found on the Pixel 5).
        run()
        run()
        assertThat(web.config()!!.ids).contains(mid)
        assertThat(web.ops(me).filterIsInstance<MirrorOp.Pl>().count { it.items == null }).isEqualTo(1)
    }

    @Test fun `S2 - Only here made offline stays deleted, the settings change is retried, and an edit elsewhere doesn't bring it back`() = runTest {
        link()
        val id = webPlaylist("m_WebPlaylist00006", listOf("G1"))
        engine.beforeDelete(id, everywhere = false)
        lib.playlists.remove(id)
        server.failNext("putConfig", SyncResult.Error(503, "unavailable"))
        assertThat(run()).isInstanceOf(MirrorRun.Retry::class.java)
        web.post(MirrorOp.Pl("m_WebPlaylist00006", web.at(), lastWebHash("m_WebPlaylist00006"), "Mix", listOf(song("G1"), song("G2"))))
        assertThat(run()).isEqualTo(MirrorRun.Done)
        assertThat(lib.playlists.values.none { it.name == "Mix" }).isTrue()
        assertThat(web.config()!!.ids).doesNotContain("m_WebPlaylist00006")
    }

    @Test fun `S1 - a push cut short after its first batch never re-sends that batch`() = runTest {
        partBytes = SMALL_PART
        link()
        likesMirroring()
        val n = SMALL_PART_SONGS
        val rnd = java.util.Random(7)
        val chars = "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789"
        fun word() = (1..24).map { chars[rnd.nextInt(62)] }.joinToString("")
        repeat(n) { lib.like(song(word(), word())) }
        server.failPostsAfter = 1
        assertThat(run()).isInstanceOf(MirrorRun.Retry::class.java)
        val landed = likeOps(me).count { it.on }
        assertThat(landed).isGreaterThan(3) // the first batch landed...
        assertThat(landed).isLessThan(n) // ...and the rest didn't
        server.failPostsAfter = null
        assertThat(run()).isEqualTo(MirrorRun.Done)
        val sent = likeOps(me).filter { it.on }.map { it.s.title }
        assertThat(sent.size).isEqualTo(sent.toSet().size) // nothing went twice
        assertThat(sent.toSet().size).isAtLeast(n)
    }

    @Test fun `S3 - Also on Pixel clears every own play the mirror sent, not just the last two days`() = runTest {
        link()
        server.serverNow = 30L * 86_400_000
        repeat(3) { lib.plays += PlayRec(song("Old $it"), 1_000L + it) }
        engine.configure(MirrorChange(dirs = mapOf(Kind.PLAYS to Dir.BOTH)))
        clock += 10L * 86_400_000
        server.serverNow += 10L * 86_400_000
        run()
        web.post(MirrorOp.Joined(Kind.PLAYS, web.config()!!.plays.since), MirrorOp.ClearPlays(5_000, web.at(), all = true))
        run()
        assertThat(lib.plays).isEmpty()
    }

    @Test fun `S11 - an answer given to other counts is not applied, the question comes back with the new ones`() = runTest {
        link()
        browserTurnsLikesOn()
        run()
        assertThat(engine.status.value.question!!.there).isEqualTo(2)
        web.post(MirrorOp.Like(song("D"), true, web.at())) // the browser likes one more before the answer runs
        engine.answer(FirstMergeChoice.MINE)
        assertThat(likeOps(me).none { !it.on }).isTrue() // nothing removed on the strength of the old counts
        assertThat(engine.status.value.question!!.there).isEqualTo(3)
        engine.answer(FirstMergeChoice.MINE)
        assertThat(likeOps(me).filter { !it.on }.map { it.s.title }).containsExactly("C", "D")
    }

    @Test fun `N7 - one run that would unlike a big part of the likes is held until the listener sends it`() = runTest {
        link()
        repeat(100) { lib.like(song("L$it")) }
        engine.configure(MirrorChange(dirs = mapOf(Kind.LIKES to Dir.BOTH)))
        repeat(60) { lib.unlike(song("L$it")) }
        run()
        assertThat(engine.status.value.heldRemovals).isEqualTo(60)
        assertThat(likeOps(me).none { !it.on }).isTrue()
        engine.releaseRemovals(send = true)
        assertThat(likeOps(me).count { !it.on }).isEqualTo(60)
        assertThat(engine.status.value.heldRemovals).isEqualTo(0)
    }

    @Test fun `R-N3 - a few unlikes are never held, and a confirmed Use this phone's is never held`() = runTest {
        link()
        repeat(20) { lib.like(song("L$it")) }
        engine.configure(MirrorChange(dirs = mapOf(Kind.LIKES to Dir.BOTH)))
        repeat(6) { lib.unlike(song("L$it")) }
        run()
        assertThat(likeOps(me).count { !it.on }).isEqualTo(6)
    }

    @Test fun `R-N3 - Use this phone's over many of the browser's likes sends every tombstone it confirmed`() = runTest {
        link()
        lib.like(song("A"))
        web.configure(likes = Dir.BOTH)
        val since = web.head
        web.post(*(0 until 80).map { MirrorOp.Like(song("W$it"), true, web.at()) }.toTypedArray(), MirrorOp.Joined(Kind.LIKES, since))
        run()
        engine.answer(FirstMergeChoice.MINE, engine.status.value.question)
        assertThat(engine.status.value.heldRemovals).isEqualTo(0)
        assertThat(likeOps(me).count { !it.on }).isEqualTo(80)
    }

    @Test fun `F-N4 - Use this phone's with nothing to unlike doesn't let a later mass removal through unheld`() = runTest {
        link()
        repeat(300) { lib.like(song("P$it")) }
        lib.like(song("X"))
        lib.like(song("W")) // the browser's one is liked here too: Use this phone's then unlikes nothing
        web.configure(likes = Dir.BOTH)
        val since = web.head
        web.post(*(0 until 300).map { MirrorOp.Like(song("P$it"), true, web.at()) }.toTypedArray(), MirrorOp.Like(song("W"), true, web.at()), MirrorOp.Joined(Kind.LIKES, since))
        run()
        val q = engine.status.value.question
        assertThat(q).isNotNull()
        engine.answer(FirstMergeChoice.MINE, q)
        assertThat(engine.status.value.joined).contains(Kind.LIKES)
        assertThat(likeOps(me).none { !it.on }).isTrue()
        repeat(200) { lib.unlike(song("P$it")) }
        run()
        assertThat(engine.status.value.heldRemovals).isEqualTo(200) // F-N7: 200 or more is held
        assertThat(likeOps(me).none { !it.on }).isTrue()
    }

    @Test fun `L-N5 - Use this phone's, a push cut short after its first batch, then the retry sends the rest unheld once`() = runTest {
        partBytes = SMALL_PART
        link()
        lib.like(song("Mine"))
        web.configure(likes = Dir.BOTH)
        val since = web.head
        val rnd = java.util.Random(11)
        val chars = "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789"
        fun word() = (1..24).map { chars[rnd.nextInt(62)] }.joinToString("")
        val n = SMALL_PART_SONGS
        web.post(*(0 until n).map { MirrorOp.Like(song(word(), word()), true, web.at()) }.toTypedArray(), MirrorOp.Joined(Kind.LIKES, since))
        run()
        val q = engine.status.value.question!!
        server.failPostsAfter = 1
        engine.answer(FirstMergeChoice.MINE, q)
        val first = likeOps(me).count { !it.on }
        assertThat(first).isGreaterThan(0) // the first batch landed...
        assertThat(first).isLessThan(n) // ...and the rest didn't
        server.failPostsAfter = null
        assertThat(run()).isEqualTo(MirrorRun.Done)
        // The retry sends the rest under the consent given, nothing twice, nothing held.
        assertThat(engine.status.value.heldRemovals).isEqualTo(0)
        val offs = likeOps(me).filter { !it.on }.map { it.s.title }
        assertThat(offs).hasSize(n)
        assertThat(offs.toSet()).hasSize(n)
        // The consent is spent: a later mass removal is held.
        repeat(MirrorEngine.MASS_REMOVALS) { lib.like(song("Again $it")) }
        run()
        repeat(MirrorEngine.MASS_REMOVALS) { lib.unlike(song("Again $it")) }
        run()
        assertThat(engine.status.value.heldRemovals).isEqualTo(MirrorEngine.MASS_REMOVALS)
    }

    @Test fun `R-N1 R-N2 - the answer binds to the counts shown, and a re-ask says the likes changed`() = runTest {
        link()
        browserTurnsLikesOn()
        run()
        val shown = engine.status.value.question!!
        web.post(MirrorOp.Like(song("D"), true, web.at()))
        run() // a background run saves a newer question meanwhile
        assertThat(engine.status.value.question!!.there).isEqualTo(3)
        engine.answer(FirstMergeChoice.MINE, shown) // what the listener saw: 2 there
        assertThat(likeOps(me).none { !it.on }).isTrue()
        assertThat(engine.status.value.question!!.changedSinceAnswer).isTrue()
    }

    @Test fun `R-N5 - a repeat the phone removed is not put back`() = runTest {
        link()
        val id = webPlaylist("m_WebPlaylist00007", listOf("A", "B", "A"))
        assertThat(lib.playlists.getValue(id).items.map { it.title }).containsExactly("A", "B").inOrder()
        lib.playlists.getValue(id).items = listOf(song("B"))
        run()
        assertThat(lastPl()!!.items!!.map { it.title }).containsExactly("B")
    }

    @Test fun `R-N6 - an Everywhere recorded but never carried out (a crash before the delete) goes stale`() = runTest {
        link()
        val p = lib.addPlaylist("Run", listOf(song("R1")))
        engine.configure(MirrorChange(dirs = mapOf(Kind.PLAYLISTS to Dir.BOTH), add = listOf(p)))
        engine.beforeDelete(p, everywhere = true) // and then the app died: the playlist was never deleted
        clock += 3 * 60_000
        server.serverNow += 3 * 60_000
        run()
        lib.playlists.remove(p) // later, removed by a path that asks nothing
        run()
        assertThat(web.ops(me).filterIsInstance<MirrorOp.Pl>().none { it.items == null }).isTrue()
    }

    @Test fun `N1 - a state file that can't be read back keeps the playlist mapping, so a rejoin doesn't copy the phone's playlists`() = runTest {
        link()
        val p = lib.addPlaylist("Run", listOf(song("R1")))
        engine.configure(MirrorChange(dirs = mapOf(Kind.PLAYLISTS to Dir.BOTH), add = listOf(p)))
        records.record = null // unreadable; the map backup survives
        run()
        assertThat(lib.playlists.values.count { it.name == "Run" }).isEqualTo(1)
    }

    @Test fun `a stamp more than 10 minutes past its row is skipped`() = runTest {
        link()
        likesMirroring()
        web.post(MirrorOp.Like(song("Z"), true, Hlc(server.serverNow + 3_600_000, 0, web.id)))
        run()
        assertThat(lib.likedTitles()).doesNotContain("Z")
    }

    // ------------------------------------------------------------------------------------------------ plays

    @Test fun `plays both ways, web plays come in with their origin, the phone's go out, clears drop only what they say`() = runTest {
        link()
        lib.plays += PlayRec(song("Mine"), 1_000)
        web.configure(plays = Dir.BOTH)
        val since = web.head
        web.post(MirrorOp.Play(song("Web 1"), 2_000), MirrorOp.Play(song("Web 2"), 3_000), MirrorOp.Joined(Kind.PLAYS, since))
        run()
        assertThat(lib.plays.filter { it.origin == web.id }.map { it.s.title }).containsExactly("Web 1", "Web 2")
        assertThat(web.ops(me).filterIsInstance<MirrorOp.Play>().map { it.s.title }).containsExactly("Mine")

        // A play from the web isn't sent back; a new one of the phone's goes.
        lib.plays += PlayRec(song("Mine 2"), 4_000)
        run()
        assertThat(web.ops(me).filterIsInstance<MirrorOp.Play>().map { it.s.title }).containsExactly("Mine", "Mine 2")

        // "Only here" on the web: drops only the web's own plays on the phone, before then.
        web.post(MirrorOp.ClearPlays(2_500, web.at()))
        run()
        assertThat(lib.plays.map { it.s.title }).containsExactly("Mine", "Web 2", "Mine 2")
        // "Also on Pixel 5": every play before then.
        web.post(MirrorOp.ClearPlays(3_500, web.at(), all = true))
        run()
        assertThat(lib.plays.map { it.s.title }).containsExactly("Mine 2")
        // An older remote play doesn't come back after that clear.
        web.post(MirrorOp.Play(song("Old"), 3_000))
        run()
        assertThat(lib.plays.map { it.s.title }).containsExactly("Mine 2")
    }

    @Test fun `F-N1 - a clear-all read on a join drops other devices' older plays here, never the phone's own`() = runTest {
        link()
        lib.plays += PlayRec(song("Mine"), 1_000)
        lib.plays += PlayRec(song("Other old"), 1_500, "d_other0000000000")
        web.configure(plays = Dir.BOTH)
        val since = web.head
        web.post(MirrorOp.ClearPlays(2_000, web.at(), all = true), MirrorOp.Joined(Kind.PLAYS, since))
        run()
        assertThat(lib.plays.map { it.s.title }).contains("Mine")
        assertThat(lib.plays.map { it.s.title }).doesNotContain("Other old")
    }

    @Test fun `F-N1 - a clear-all read from a snapshot drops older plays of a device the snapshot no longer lists`() = runTest {
        link()
        web.configure(plays = Dir.BOTH)
        val since = web.head
        web.post(MirrorOp.Joined(Kind.PLAYS, since))
        run()
        web.post(MirrorOp.ClearPlays(2_500, web.at(), all = true))
        server.logLimit = server.spaces.getValue(web.spaceId).head.toInt()
        lib.plays += PlayRec(song("Mine new"), 4_000)
        assertThat(run()).isEqualTo(MirrorRun.Done)
        assertThat(web.snapshot()).isNotNull()
        // A phone that lost its state, holding an older play of a device whose plays were all cleared.
        lib.plays += PlayRec(song("Gone old"), 1_500, "d_gone00000000000")
        lib.plays += PlayRec(song("Mine old"), 1_200)
        records.record = null
        run()
        assertThat(lib.plays.map { it.s.title }).containsAtLeast("Mine new", "Mine old")
        assertThat(lib.plays.map { it.s.title }).doesNotContain("Gone old")
    }

    @Test fun `only the newest 5,000 of the phone's own plays go on a first merge`() = runTest {
        link()
        repeat(5_010) { lib.plays += PlayRec(song("P$it"), 10_000L + it) }
        engine.configure(MirrorChange(dirs = mapOf(Kind.PLAYS to Dir.TO_WEB)))
        val sent = web.ops(me).filterIsInstance<MirrorOp.Play>()
        assertThat(sent).hasSize(5_000)
        assertThat(sent.minOf { it.playedAt }).isEqualTo(10_010L)
    }

    // ------------------------------------------------------------------------------------------------ playlists

    @Test fun `a playlist edited on both sides keeps both edits`() = runTest {
        link()
        val drive = lib.addPlaylist("Night drive", listOf(song("1"), song("2"), song("3")))
        engine.configure(MirrorChange(dirs = mapOf(Kind.PLAYLISTS to Dir.BOTH), add = listOf(drive)))
        val mid = web.config()!!.ids.single()
        val first = web.ops(me).filterIsInstance<MirrorOp.Pl>().single()
        assertThat(first.items!!.map { it.title }).containsExactly("1", "2", "3").inOrder()
        assertThat(first.parent).isNull()

        // The web adds X after 1 (from the phone's version); the phone removes 3 meanwhile.
        val h = SyncHashes.playlistHash("Night drive", first.items, null)
        web.post(MirrorOp.Pl(mid, web.at(), h, "Night drive", listOf(song("1"), song("X"), song("2"), song("3"))))
        lib.playlists.getValue(drive).items = listOf(song("1"), song("2"))
        run()
        assertThat(lib.playlists.getValue(drive).items.map { it.title }).containsExactly("1", "X", "2").inOrder()
        val pushed = web.ops(me).filterIsInstance<MirrorOp.Pl>().last()
        assertThat(pushed.items!!.map { it.title }).containsExactly("1", "X", "2").inOrder()
    }

    /**
     * Audit A5: the phone and the browser edit one playlist from the same version and both push before reading the other's. The
     * phone's base is then its own edit, so "unchanged since the base, take the remote" dropped that edit here while the browser
     * dropped its own the same way. The phone now merges against the version both started from and pushes the merge, which the
     * browser (today's rules, replayed with [PlaylistMerge]) takes: both end with both edits.
     */
    @Test fun `concurrent edits from the same version converge on both edits, whichever push landed first`() {
        for (phoneFirst in listOf(true, false)) runTest {
            val server = FakeSyncServer()
            val store = InMemoryWebLinkStore()
            val repo = WebLinkRepository(server, store)
            val session = PairingSession(server, store, repo, phoneName = { "Pixel 5" }, now = { clock }, sleep = { clock += it })
            val lib = FakeMirrorLibrary()
            val engine = MirrorEngine(server, store, repo, InMemoryMirrorStore(), lib, { clock }, { "m_Phone%011d".format(++minted) })
            val b = FakeBrowser(server, name = "Chrome on Windows")
            val code = b.openCode()
            server.onAnswered = { slot ->
                b.readAnswer(slot)
                b.reply()
            }
            session.open(code)
            session.confirm()
            repo.refresh()
            val web = WebSide(server, b)
            val me = store.id!!.deviceId

            val drive = lib.addPlaylist("Night drive", listOf(song("1"), song("2"), song("3"), song("4")))
            engine.configure(MirrorChange(dirs = mapOf(Kind.PLAYLISTS to Dir.BOTH), add = listOf(drive)))
            clock += 1_000
            val mid = web.config()!!.ids.single()
            val v0 = web.ops(me).filterIsInstance<MirrorOp.Pl>().single()
            val h0 = MirrorView.hashOf(v0)

            // The phone removes 2 and adds P; the browser, still at V0, adds W after 1.
            val webEdit = MirrorOp.Pl(mid, web.at(), h0, "Night drive", listOf(song("1"), song("W"), song("2"), song("3"), song("4")))
            lib.playlists.getValue(drive).items = listOf(song("1"), song("3"), song("4"), song("P"))
            // The phone pulls (nothing new), then the browser's batch lands just before or just after the phone's own.
            if (!phoneFirst) server.beforeNextPost = { web.post(webEdit) }
            engine.sync()
            clock += 1_000
            if (phoneFirst) web.post(webEdit)
            val phoneEdit = web.ops(me).filterIsInstance<MirrorOp.Pl>().last()
            assertThat(phoneEdit.parent).isEqualTo(h0)

            engine.sync()
            clock += 1_000
            val merged = listOf("1", "W", "3", "4", "P")
            assertThat(lib.playlists.getValue(drive).items.map { it.title }).containsExactly(*merged.toTypedArray()).inOrder()
            val pushed = web.ops(me).filterIsInstance<MirrorOp.Pl>().last()
            assertThat(pushed.items!!.map { it.title }).containsExactly(*merged.toTypedArray()).inOrder()
            assertThat(pushed.parent).isEqualTo(MirrorView.hashOf(webEdit))

            // Today's browser: its base is its own edit, so it takes the phone's concurrent edit, then the phone's merge on top.
            var base = PlVersion(webEdit.name, webEdit.items, webEdit.at)
            var local = base
            for (op in web.ops(me).filterIsInstance<MirrorOp.Pl>().filter { it.at > v0.at }) {
                val res = PlaylistMerge.merge(
                    phone = false, base = base, local = local, localHash = SyncHashes.playlistHash(local.name, local.items, null),
                    remote = PlVersion(op.name, op.items, op.at), parent = op.parent, fromPhone = true,
                )
                if (res.action != PlaylistMerge.Action.KEEP) local = res.local!!
                base = res.base!!
            }
            assertThat(local.items!!.map { it.title }).containsExactly(*merged.toTypedArray()).inOrder()
            // Nothing left to send.
            val sent = web.ops(me).filterIsInstance<MirrorOp.Pl>().size
            engine.sync()
            assertThat(web.ops(me).filterIsInstance<MirrorOp.Pl>()).hasSize(sent)
        }
    }

    @Test fun `a playlist from the web becomes a playlist here, a delete everywhere removes it, a stale delete loses to an edit`() = runTest {
        link()
        web.configure(playlists = Dir.BOTH, ids = listOf("m_WebPlaylist00001"))
        val since = web.head
        web.post(MirrorOp.Pl("m_WebPlaylist00001", web.at(), null, "Gym", listOf(song("G1"))), MirrorOp.Joined(Kind.PLAYLISTS, since))
        run()
        val gym = lib.playlists.entries.single { it.value.name == "Gym" }.key
        assertThat(lib.playlists.getValue(gym).items.map { it.title }).containsExactly("G1")

        // The phone edits it; a delete stamped before that edit doesn't win.
        lib.playlists.getValue(gym).items = listOf(song("G1"), song("G2"))
        web.post(MirrorOp.Pl("m_WebPlaylist00001", Hlc(1_000, 0, web.id), "h_AAAAAAAAAAAAAAAAAAAAAA", "", null))
        run()
        assertThat(lib.playlists).containsKey(gym)
        // A newer delete removes it here.
        web.wall = server.serverNow + 300_000
        web.post(MirrorOp.Pl("m_WebPlaylist00001", web.at(), null, "", null))
        run()
        assertThat(lib.playlists).doesNotContainKey(gym)
    }

    @Test fun `a Spotify playlist goes phone to web read-only, and the phone ignores ops for it`() = runTest {
        link()
        val synced = lib.addPlaylist("Discover Weekly", listOf(song("S1")), ro = true)
        engine.configure(MirrorChange(dirs = mapOf(Kind.PLAYLISTS to Dir.TO_PHONE), add = listOf(synced)))
        val mid = web.config()!!.ids.single()
        val sent = web.ops(me).filterIsInstance<MirrorOp.Pl>().single()
        assertThat(sent.ro).isTrue()
        web.post(MirrorOp.Pl(mid, web.at(), null, "Hacked", listOf(song("W"))))
        run()
        assertThat(lib.playlists.getValue(synced).name).isEqualTo("Discover Weekly")
        assertThat(lib.playlists.getValue(synced).items.map { it.title }).containsExactly("S1")
    }

    @Test fun `same songs are one - a phone that forgot which playlist is which joins again with no second copy, and sends nothing`() = runTest {
        link()
        val p = lib.addPlaylist("Run", listOf(song("R1"), song("R2"), song("R3")))
        engine.configure(MirrorChange(dirs = mapOf(Kind.PLAYLISTS to Dir.BOTH), add = listOf(p)))
        run()
        val mid = web.config()!!.ids.single()
        val sent = web.ops(me).filterIsInstance<MirrorOp.Pl>().size
        // The mirror's state goes (as at a sign-out); meanwhile the playlist here lost a song and its order changed.
        engine.forget()
        lib.playlists.getValue(p).items = listOf(song("R3"), song("R1"))
        // The first try fails while it writes the space's songs here: no mapping and no base yet, so nothing can be read as
        // removed here and sent.
        lib.failPut = true
        assertThat(run()).isInstanceOf(MirrorRun.Retry::class.java)
        assertThat(lib.playlists.getValue(p).items.map { it.title }).containsExactly("R3", "R1").inOrder()
        assertThat(records.record?.map.orEmpty()).isEmpty()
        assertThat(records.record?.basePlaylists.orEmpty()).isEmpty()
        lib.failPut = false
        assertThat(run()).isEqualTo(MirrorRun.Done)
        // One "Run": the space's, its songs in its order, under its id.
        assertThat(lib.playlists.values.map { it.name to it.items.map { s -> s.title } }).containsExactly("Run" to listOf("R1", "R2", "R3"))
        assertThat(engine.status.value.mirrored).containsExactly(mid, p)
        assertThat(web.config()!!.ids).containsExactly(mid)
        assertThat(run()).isEqualTo(MirrorRun.Done)
        assertThat(web.ops(me).filterIsInstance<MirrorOp.Pl>()).hasSize(sent)
    }

    @Test fun `same songs are one - a playlist the web adds that this phone holds song for song becomes the one here`() = runTest {
        link()
        web.configure(playlists = Dir.BOTH, ids = listOf("m_WebPlaylist00001"))
        val since = web.head
        web.post(MirrorOp.Pl("m_WebPlaylist00001", web.at(), null, "Gym", listOf(song("G1"))), MirrorOp.Joined(Kind.PLAYLISTS, since))
        run()
        // Made here and not mirrored ("new playlists too" is off); the web then adds a playlist of that name holding its songs.
        val mine = lib.addPlaylist("Gym", listOf(song("G2")))
        web.configure(ids = listOf("m_WebPlaylist00001", "m_WebPlaylist00002"))
        web.post(MirrorOp.Pl("m_WebPlaylist00002", web.at(), null, "Gym", listOf(song("G2"), song("G3"))))
        run()
        assertThat(lib.playlists).hasSize(2)
        assertThat(lib.playlists.getValue(mine).items.map { it.title }).containsExactly("G2", "G3").inOrder()
        assertThat(engine.status.value.mirrored["m_WebPlaylist00002"]).isEqualTo(mine)
        assertThat(web.ops(me).filterIsInstance<MirrorOp.Pl>()).isEmpty()
    }

    @Test fun `M4 - a playlist holding a song the mirror doesn't carry goes by the songs it does carry, and keeps that one`() = runTest {
        link()
        web.configure(playlists = Dir.BOTH, ids = listOf("m_WebPlaylist00001"))
        val since = web.head
        web.post(MirrorOp.Pl("m_WebPlaylist00001", web.at(), null, "Gym", listOf(song("G1"))), MirrorOp.Joined(Kind.PLAYLISTS, since))
        run()
        // Made here and not mirrored, holding the web's next playlist's songs and a file with no tags besides.
        val mine = lib.addPlaylist("Gym", listOf(song("G2")))
        lib.playlists.getValue(mine).held = 1
        web.configure(ids = listOf("m_WebPlaylist00001", "m_WebPlaylist00002"))
        web.post(MirrorOp.Pl("m_WebPlaylist00002", web.at(), null, "Gym", listOf(song("G2"))))
        run()
        assertThat(engine.status.value.mirrored["m_WebPlaylist00002"]).isEqualTo(mine)
        assertThat(lib.playlists).hasSize(2)
        assertThat(lib.playlists.getValue(mine).let { it.items.map { s -> s.title } to it.held }).isEqualTo(listOf("G2") to 1)
        // One with nothing the mirror carries is no empty playlist: it never becomes one of the web's with other songs.
        val files = lib.addPlaylist("Voice notes", emptyList())
        lib.playlists.getValue(files).held = 2
        web.configure(ids = listOf("m_WebPlaylist00001", "m_WebPlaylist00002", "m_WebPlaylist00003"))
        web.post(MirrorOp.Pl("m_WebPlaylist00003", web.at(), null, "Voice notes", listOf(song("V1"))))
        run()
        assertThat(engine.status.value.mirrored["m_WebPlaylist00003"]).isNotEqualTo(files)
        assertThat(lib.playlists.getValue(files).items).isEmpty()
    }

    @Test fun `M4 - a playlist of nothing but files without an artist never becomes a new empty one of its name, nor goes with that one`() = runTest {
        link()
        web.configure(playlists = Dir.BOTH, ids = listOf("m_WebPlaylist00001"))
        val since = web.head
        web.post(MirrorOp.Pl("m_WebPlaylist00001", web.at(), null, "Gym", listOf(song("G1"))), MirrorOp.Joined(Kind.PLAYLISTS, since))
        run()
        val files = lib.addPlaylist("Voice notes", emptyList())
        lib.playlists.getValue(files).held = 3
        web.configure(ids = listOf("m_WebPlaylist00001", "m_WebPlaylist00002"))
        web.post(MirrorOp.Pl("m_WebPlaylist00002", web.at(), null, "Voice notes", emptyList()))
        run()
        assertThat(engine.status.value.mirrored["m_WebPlaylist00002"]).isNotEqualTo(files)
        web.post(MirrorOp.Pl("m_WebPlaylist00002", web.at(), null, "Voice notes", null))
        run()
        assertThat(lib.playlists.filterValues { it.name == "Voice notes" }.keys).containsExactly(files)
    }

    @Test fun `M4 - a mirrored playlist longer than the mirror carries goes once, then not while it is that long`() = runTest {
        link()
        val p = lib.addPlaylist("Big", listOf(song("B1"), song("B2")))
        lib.playlists.getValue(p).apply { held = 3; overCap = true }
        engine.configure(MirrorChange(dirs = mapOf(Kind.PLAYLISTS to Dir.BOTH), add = listOf(p)))
        run()
        fun sent() = web.ops(me).filterIsInstance<MirrorOp.Pl>()
        assertThat(sent().map { it.name }).containsExactly("Big") // its first songs, once
        // An insert at the top pushes a song past the cap here: never sent as removed.
        lib.playlists.getValue(p).items = listOf(song("B0"), song("B1"))
        run()
        assertThat(sent()).hasSize(1)
        // Back under the cap: it goes again, whole.
        lib.playlists.getValue(p).apply { held = 0; overCap = false; items = listOf(song("B0"), song("B1"), song("B2")) }
        run()
        assertThat(sent().last().items!!.map { it.title }).containsExactly("B0", "B1", "B2").inOrder()
    }

    @Test fun `M-b - a read-only playlist longer than the mirror carries goes again each time it changes`() = runTest {
        link()
        val p = lib.addPlaylist("Discover Weekly", listOf(song("D1"), song("D2")), ro = true)
        lib.playlists.getValue(p).apply { held = 3; overCap = true }
        engine.configure(MirrorChange(dirs = mapOf(Kind.PLAYLISTS to Dir.BOTH), add = listOf(p)))
        fun sent() = web.ops(me).filterIsInstance<MirrorOp.Pl>()
        assertThat(sent()).hasSize(1)
        // Only this phone writes it (the service's list): no other device's edit can lose a song to the cap.
        lib.playlists.getValue(p).items = listOf(song("D3"), song("D1"))
        run()
        assertThat(sent()).hasSize(2)
        assertThat(sent().last().items!!.map { it.title }).containsExactly("D3", "D1").inOrder()
    }

    @Test fun `M-c - songs this phone can't hold that would push its version past the cap - nothing goes while it is that long`() = runTest {
        link()
        val capped = MirrorEngine(server, store, repo, records, lib, { clock }, { "m_Phone%011d".format(++minted) }, partBytes, plCap = 3)
        web.configure(playlists = Dir.BOTH, ids = listOf("m_WebPlaylist00001"))
        val since = web.head
        lib.unholdable += "W2"
        web.post(MirrorOp.Pl("m_WebPlaylist00001", web.at(), null, "Gym", listOf(song("W1"), song("W2"), song("W3"))), MirrorOp.Joined(Kind.PLAYLISTS, since))
        assertThat(capped.sync()).isEqualTo(MirrorRun.Done)
        val gym = lib.playlists.entries.single { it.value.name == "Gym" }.key
        assertThat(lib.playlists.getValue(gym).items.map { it.title }).containsExactly("W1", "W3").inOrder()

        // A song added here: with W2 carried in its place the version is four songs, past the cap. Readers would skip it.
        lib.playlists.getValue(gym).items = listOf(song("W1"), song("W3"), song("P1"))
        clock += 1_000
        assertThat(capped.sync()).isEqualTo(MirrorRun.Done)
        assertThat(web.ops(me).filterIsInstance<MirrorOp.Pl>()).isEmpty()
    }

    @Test fun `M-g - a version from elsewhere is written with the order the run read, so a move made meanwhile is never reset`() = runTest {
        link()
        web.configure(playlists = Dir.BOTH, ids = listOf("m_WebPlaylist00001"))
        val since = web.head
        web.post(MirrorOp.Pl("m_WebPlaylist00001", web.at(), null, "Gym", listOf(song("G1"), song("G2"))), MirrorOp.Joined(Kind.PLAYLISTS, since))
        run()
        val gym = lib.playlists.entries.single { it.value.name == "Gym" }.key
        // Moved here in Edit order; the web renames it meanwhile.
        lib.playlists.getValue(gym).items = listOf(song("G2"), song("G1"))
        val h = SyncHashes.playlistHash("Gym", listOf(song("G1"), song("G2")), null)
        web.post(MirrorOp.Pl("m_WebPlaylist00001", web.at(), h, "Gym days", listOf(song("G1"), song("G2"))))
        run()
        assertThat(lib.playlists.getValue(gym).name).isEqualTo("Gym days")
        assertThat(lib.putShown.last()).isEqualTo(listOf(lib.rowId("G2"), lib.rowId("G1")))
    }

    @Test fun `playlists turned off and on again start from a fresh base`() = runTest {
        link()
        val p = lib.addPlaylist("Run", listOf(song("R1")))
        engine.configure(MirrorChange(dirs = mapOf(Kind.PLAYLISTS to Dir.BOTH), add = listOf(p)))
        engine.configure(MirrorChange(dirs = mapOf(Kind.PLAYLISTS to Dir.OFF)))
        lib.playlists.getValue(p).items = listOf(song("R1"), song("R2"))
        engine.configure(MirrorChange(dirs = mapOf(Kind.PLAYLISTS to Dir.BOTH)))
        val last = web.ops(me).filterIsInstance<MirrorOp.Pl>().last()
        assertThat(last.items!!.map { it.title }).containsExactly("R1", "R2").inOrder()
        assertThat(last.parent).isNull() // the old base was dropped: sent again as new
    }

    // ------------------------------------------------------------------------------------------------ compaction, keys, offline

    @Test fun `409 compact, the phone writes a snapshot of the whole space, then sends, and a fresh reader starts from it`() = runTest {
        link()
        likesMirroring()
        server.logLimit = server.spaces.getValue(web.spaceId).head.toInt()
        lib.like(song("E"))
        assertThat(run()).isEqualTo(MirrorRun.Done)
        val snap = web.snapshot()!!
        assertThat(snap.likes.filter { it.on }.map { it.s.title }).containsAtLeast("A", "B", "C")
        assertThat(likeOps(me).map { it.s.title }).containsExactly("E") // after the snapshot, the log holds only the new batch

        // A phone that lost its state reads the snapshot again and changes nothing.
        records.record = null
        val before = lib.likedTitles()
        assertThat(run()).isEqualTo(MirrorRun.Done)
        assertThat(lib.likedTitles()).isEqualTo(before)
    }

    @Test fun `after the phone removes a device and rotates, it compacts under the new key before its next batch`() = runTest {
        val chrome = link()
        likesMirroring()
        // A second browser joins and is removed: the phone rotates (no inline snapshot), so the space is compactDue.
        val space = server.spaces.getValue(web.spaceId)
        space.devices["d_gone00000000000"] = FakeSyncServer.Dev("d_gone00000000000", "web", "x", "y", null)
        repo.remove("d_gone00000000000")
        assertThat(space.epoch).isEqualTo(2)
        assertThat(space.compactDue).isTrue()
        lib.like(song("F"))
        assertThat(run()).isEqualTo(MirrorRun.Done)
        assertThat(space.compactDue).isFalse()
        web.catchUp()
        assertThat(web.snapshot()!!.likes.map { it.s.title }).containsAtLeast("A", "B", "C")
        assertThat(likeOps(me).map { it.s.title }).containsExactly("F")
        assertThat(chrome.deviceId).isEqualTo(web.id)
    }

    @Test fun `C1 - the key before a rotation goes once a snapshot under the new key landed, never before`() = runTest {
        link()
        likesMirroring()
        val space = server.spaces.getValue(web.spaceId)
        space.devices["d_gone00000000000"] = FakeSyncServer.Dev("d_gone00000000000", "web", "x", "y", null)
        repo.remove("d_gone00000000000")
        assertThat(store.space()!!.epoch).isEqualTo(2)
        assertThat(store.space()!!.keyFor(1)).isNotNull() // the log under it is still to be read and compacted
        // The snapshot under the new key can't land: the key stays.
        server.failNext("putSnapshot", SyncResult.Error(503, SyncErrorCode.UNAVAILABLE))
        assertThat(run()).isInstanceOf(MirrorRun.Retry::class.java)
        assertThat(store.space()!!.keyFor(1)).isNotNull()

        assertThat(run()).isEqualTo(MirrorRun.Done)
        assertThat(space.compactDue).isFalse()
        assertThat(store.space()!!.keyFor(1)).isNull()
        assertThat(store.space()!!.keyFor(2)).isNotNull()
        web.catchUp()
        assertThat(web.snapshot()!!.likes.filter { it.on }.map { it.s.title }).containsAtLeast("A", "B", "C")
    }

    @Test fun `M1 - a snapshot another device took over is never taken for one that landed - no key goes for it`() = runTest {
        link()
        likesMirroring()
        val space = server.spaces.getValue(web.spaceId)
        space.devices["d_gone00000000000"] = FakeSyncServer.Dev("d_gone00000000000", "web", "x", "y", null)
        repo.remove("d_gone00000000000")
        assertThat(store.space()!!.epoch).isEqualTo(2)
        server.snapshotTakenOver = true // each part of the upload answered complete: false
        run()
        assertThat(space.compactDue).isTrue()
        assertThat(records.record!!.snapEpoch).isLessThan(2)
        assertThat(store.space()!!.keyFor(1)).isNotNull()

        server.snapshotTakenOver = false
        assertThat(run()).isEqualTo(MirrorRun.Done)
        assertThat(space.compactDue).isFalse()
        assertThat(store.space()!!.keyFor(1)).isNull()
    }

    @Test fun `two key changes before a run - the browser's batches under the first key are still read, and the log compacts`() = runTest {
        link()
        likesMirroring()
        // The browser unlikes A at epoch 1 while the phone's mirror is idle; then the phone removes two devices (two rotations).
        web.wall = server.serverNow + 60_000
        web.post(MirrorOp.Like(song("A"), false, web.at()))
        val space = server.spaces.getValue(web.spaceId)
        for (gone in listOf("d_gone00000000001", "d_gone00000000002")) {
            space.devices[gone] = FakeSyncServer.Dev(gone, "web", "x", "y", null)
            repo.remove(gone)
        }
        assertThat(space.epoch).isEqualTo(3)
        // The epoch-1 batch is read with the key kept from two rotations back: no gap, so the log compacts and unfreezes (A5).
        assertThat(run()).isEqualTo(MirrorRun.Done)
        assertThat(records.record!!.gaps).isEmpty()
        assertThat(lib.likedTitles()).doesNotContain("A")
        assertThat(space.compactDue).isFalse()
    }

    @Test fun `a clock set forward, or an HLC left in the future, never stamps the phone's ops from the future`() = runTest {
        link()
        likesMirroring()
        // The phone's clock runs 2 h slow for five runs, then automatic time sets it right.
        server.serverNow = 100_000_000_000L
        clock = server.serverNow - 2 * 3_600_000L
        repeat(5) { run() }
        clock += 2 * 3_600_000L
        lib.like(song("Z"))
        run()
        val z = likeOps(me).last { it.s.title == "Z" }
        assertThat(Hlc.fromTheFuture(z.at, server.serverNow)).isFalse()
        assertThat(lib.likedTitles()).contains("Z")

        // An HLC already stamped in the future (before this fix, or a clock that ran ahead): back to the server's time.
        records.record!!.last = Hlc(server.serverNow + 2 * 3_600_000L, 3, me)
        lib.like(song("Y"))
        run()
        val y = likeOps(me).last { it.s.title == "Y" }
        assertThat(Hlc.fromTheFuture(y.at, server.serverNow)).isFalse()
        assertThat(records.record!!.last!!.wall).isAtMost(server.serverNow + Hlc.MAX_FUTURE_MS)
    }

    @Test fun `a log entry under a key the phone never had is a gap, it never compacts over it`() = runTest {
        link()
        likesMirroring()
        // An entry sealed under an epoch older than any the phone holds.
        val space = server.spaces.getValue(web.spaceId)
        space.log += com.stash.core.data.weblink.LogEntry(++space.head, web.id, ++server.serverNow, com.stash.core.data.weblink.SyncEnvelope(0, "AAAAAAAAAAAAAAAA", "AAAA"))
        server.logLimit = space.head.toInt()
        lib.like(song("G"))
        assertThat(run()).isEqualTo(MirrorRun.Failed(MirrorEngine.CANT_COMPACT))
        assertThat(space.snapshot).isEmpty()
    }

    @Test fun `unlinked, the mirror's state goes, the library stays`() = runTest {
        link()
        likesMirroring()
        val liked = lib.likedTitles()
        repo.unlinkEverything()
        assertThat(run()).isEqualTo(MirrorRun.NotLinked)
        assertThat(records.record).isNull()
        assertThat(lib.likedTitles()).isEqualTo(liked)
    }

    @Test fun `a key change in the middle of a run is settled, and the run goes again`() = runTest {
        link()
        server.failNext("logAfter", SyncResult.Error(409, SyncErrorCode.ROTATION_DUE))
        assertThat(run()).isEqualTo(MirrorRun.Done) // a key change in the middle is settled and the run goes again
    }

    // ------------------------------------------------------------------------------------------------ #1110: a service's lists

    private fun plOps() = web.ops(me).filterIsInstance<MirrorOp.Pl>()

    /** A computer that took this phone's library sends the service's lists it holds as plain playlists, with Joined. */
    private suspend fun computerSends(vararg pls: MirrorOp.Pl) {
        web.configure(playlists = Dir.BOTH, ids = pls.map { it.id })
        val since = web.head
        web.post(*pls, MirrorOp.Joined(Kind.PLAYLISTS, since))
    }

    @Test fun `issue 1110 - a computer's plain copy of a Spotify list synced here is not made a second playlist, and its edits stay out`() = runTest {
        link()
        val synced = lib.addPlaylist("Chill", listOf(song("S1"), song("S2"), song("S3")), ro = true)
        val mine = lib.addPlaylist("Made in Stash", listOf(song("M1")))
        computerSends(
            MirrorOp.Pl("m_DeskPlaylist0001", web.at(), null, "Chill", listOf(song("S1"), song("S2"), song("S3"))),
            MirrorOp.Pl("m_DeskPlaylist0002", web.at(), null, "Made in Stash", listOf(song("M1"))),
        )
        assertThat(run()).isEqualTo(MirrorRun.Done)
        // One "Chill" (Spotify's, untouched) and one "Made in Stash" (same songs = one, as before).
        assertThat(lib.playlists.values.map { it.name }).containsExactly("Chill", "Made in Stash")
        assertThat(lib.playlists.getValue(synced).items.map { it.title }).containsExactly("S1", "S2", "S3").inOrder()
        assertThat(engine.status.value.mirrored).containsExactly("m_DeskPlaylist0002", mine)
        assertThat(records.record!!.shadowed).containsExactly("m_DeskPlaylist0001", synced)
        assertThat(plOps()).isEmpty()

        // An edit on the computer still makes no copy here and never writes Spotify's list.
        web.post(MirrorOp.Pl("m_DeskPlaylist0001", web.at(), null, "Chill", listOf(song("S1"), song("W"))))
        run()
        assertThat(lib.playlists).hasSize(2)
        assertThat(lib.playlists.getValue(synced).items.map { it.title }).containsExactly("S1", "S2", "S3").inOrder()
        assertThat(plOps()).isEmpty()
        // The computer's playlist is still chosen in the space: nothing here took it away.
        assertThat(web.config()!!.ids).containsExactly("m_DeskPlaylist0001", "m_DeskPlaylist0002")
    }

    @Test fun `issue 1110 - a Spotify list that moved on since the copy still counts, a playlist of its name with other songs comes in`() = runTest {
        link()
        lib.addPlaylist("Daily Mix 1", listOf(song("D1"), song("D2"), song("D3"), song("D5")), ro = true)
        lib.addPlaylist("Gym", listOf(song("G1"), song("G2"), song("G3")), ro = true)
        computerSends(
            MirrorOp.Pl("m_DeskPlaylist0001", web.at(), null, "Daily Mix 1", listOf(song("D1"), song("D2"), song("D3"), song("D4"))),
            MirrorOp.Pl("m_DeskPlaylist0002", web.at(), null, "Gym", listOf(song("X1"), song("X2"))),
        )
        run()
        assertThat(lib.playlists.values.map { it.name to it.ro })
            .containsExactly("Daily Mix 1" to true, "Gym" to true, "Gym" to false)
        assertThat(records.record!!.shadowed.keys).containsExactly("m_DeskPlaylist0001")
    }

    /** The state #1110 left phones in: the computer's copy came first, then Spotify synced the same list here. */
    private suspend fun alreadyDoubled(): Pair<Long, Long> {
        computerSends(MirrorOp.Pl("m_DeskPlaylist0001", web.at(), null, "Chill", listOf(song("S1"), song("S2"))))
        run()
        val copy = lib.playlists.entries.single { it.value.name == "Chill" }.key
        val synced = lib.addPlaylist("Chill", listOf(song("S1"), song("S2")), ro = true)
        return copy to synced
    }

    @Test fun `issue 1110 - a copy already made here goes from this phone only, and nothing is sent`() = runTest {
        link()
        val (copy, synced) = alreadyDoubled()
        assertThat(engine.status.value.mirrored).containsExactly("m_DeskPlaylist0001", copy)
        assertThat(run()).isEqualTo(MirrorRun.Done)
        assertThat(lib.playlists.keys).containsExactly(synced)
        assertThat(engine.status.value.mirrored).isEmpty()
        assertThat(records.record!!.shadowed).containsExactly("m_DeskPlaylist0001", synced)
        assertThat(records.record!!.deleting).isEmpty()
        // No delete went to the computer, and the playlist stays chosen there.
        assertThat(plOps()).isEmpty()
        assertThat(web.config()!!.ids).containsExactly("m_DeskPlaylist0001")
        run()
        assertThat(lib.playlists.keys).containsExactly(synced)
        assertThat(plOps()).isEmpty()
    }

    @Test fun `issue 1110 - told by its name alone, a copy goes only once the listener sees the list here, and never comes back with it`() = runTest {
        link()
        val (copy, synced) = alreadyDoubled()
        fun edit(vararg titles: String) = MirrorOp.Pl("m_DeskPlaylist0001", web.at(), web.ops(web.id).filterIsInstance<MirrorOp.Pl>().last().let { MirrorView.hashOf(it) }, "Chill", titles.map { song(it) })
        // Switched off in Download mode, say: the copy is the only one there is to see, and goes on as it was.
        lib.hidden += synced
        run()
        assertThat(lib.playlists.keys).containsExactly(copy, synced)
        web.post(edit("S1", "S2", "S3"))
        run()
        assertThat(lib.playlists.getValue(copy).items.map { it.title }).containsExactly("S1", "S2", "S3").inOrder()
        lib.hidden.clear()
        run()
        assertThat(lib.playlists.keys).containsExactly(synced)
        // Out of sight again: what the computer does with its own doesn't bring the copy back.
        lib.hidden += synced
        web.post(edit("S1", "S2"))
        run()
        assertThat(lib.playlists.keys).containsExactly(synced)
        assertThat(plOps()).isEmpty()
    }

    @Test fun `issue 1110 - told by its name alone, a copy still comes in while the listener doesn't see the list here`() = runTest {
        link()
        lib.hidden += lib.addPlaylist("Chill", listOf(song("S1"), song("S2")), ro = true)
        computerSends(MirrorOp.Pl("m_DeskPlaylist0001", web.at(), null, "Chill", listOf(song("S1"), song("S2"))))
        run()
        assertThat(lib.playlists.values.map { it.name to it.ro }).containsExactly("Chill" to true, "Chill" to false)
        assertThat(records.record!!.shadowed).isEmpty()
    }

    @Test fun `issue 1110 - a copy whose delete fails is deleted at the start of the next run, never sent as a playlist of its own`() = runTest {
        link()
        val (copy, synced) = alreadyDoubled()
        lib.failDeletes = 1
        run()
        assertThat(records.record!!.deleting).containsExactly("m_DeskPlaylist0001", copy)
        run()
        assertThat(lib.playlists.keys).containsExactly(synced)
        assertThat(records.record!!.deleting).isEmpty()
        assertThat(plOps()).isEmpty()
    }

    @Test fun `issue 1110 - a restore landing before such a copy goes loses none of its own playlists, and the run stops there`() = runTest {
        link()
        val (copy, _) = alreadyDoubled()
        records.beforeDelete = {
            lib.restore(mapOf(copy to FakeMirrorLibrary.Pl("Gym", listOf(song("G1")))))
            records.swapped = true
        }
        assertThat(run()).isInstanceOf(MirrorRun.Retry::class.java)
        assertThat(lib.playlists.values.map { it.name }).containsExactly("Gym")
    }

    @Test fun `issue 1110 - a copy edited here stays, and so does one this phone already sent its own version of`() = runTest {
        link()
        val (copy, _) = alreadyDoubled()
        // Changed here and not sent yet: kept, and the edit goes.
        lib.playlists.getValue(copy).items = listOf(song("S1"), song("S2"), song("Mine"))
        run()
        assertThat(lib.playlists).containsKey(copy)
        assertThat(plOps().last().items!!.map { it.title }).containsExactly("S1", "S2", "Mine").inOrder()
        // Once this phone's own version is the base, the playlist is the listener's here too: kept for good.
        run()
        run()
        assertThat(lib.playlists).containsKey(copy)
        assertThat(engine.status.value.mirrored).containsExactly("m_DeskPlaylist0001", copy)
        assertThat(records.record!!.shadowed).isEmpty()
    }

    @Test fun `issue 1110 - a copy with Download on stays, and goes once it is off`() = runTest {
        link()
        val (copy, synced) = alreadyDoubled()
        lib.playlists.getValue(copy).keepOffline = true
        run()
        assertThat(lib.playlists.keys).containsExactly(copy, synced)
        assertThat(engine.status.value.mirrored).containsExactly("m_DeskPlaylist0001", copy)
        lib.playlists.getValue(copy).keepOffline = false
        run()
        assertThat(lib.playlists.keys).containsExactly(synced)
        assertThat(plOps()).isEmpty()
    }

    @Test fun `issue 1110 - a copy with Download on stays also when the computer says what it is`() = runTest {
        link()
        lib.lists += listOf(mix, album, stashMix).map { it.second to true }
        computerSends(*copiesOfLists())
        run()
        val kept = lib.playlists.values.single { it.name == "An Album" }
        kept.keepOffline = true
        web.configure(from = mapOf(mix, album, stashMix))
        run()
        assertThat(lib.playlists.values.map { it.name }).containsExactly("An Album")
        // Still a copy like any other until then: the computer's edit comes in.
        web.post(MirrorOp.Pl(album.first, web.at(), SyncHashes.playlistHash("An Album", listOf(song("Track 1"), song("Track 2")), null), "An Album", listOf(song("Track 1"))))
        run()
        assertThat(kept.items.map { it.title }).containsExactly("Track 1")
        kept.keepOffline = false
        run()
        assertThat(lib.playlists).isEmpty()
        assertThat(plOps()).isEmpty()
    }

    @Test fun `issue 1110 - this phone's own playlist with a Spotify list's songs is never touched`() = runTest {
        link()
        val own = lib.addPlaylist("Chill", listOf(song("S1"), song("S2")))
        engine.configure(MirrorChange(dirs = mapOf(Kind.PLAYLISTS to Dir.BOTH), add = listOf(own)))
        run()
        val synced = lib.addPlaylist("Chill", listOf(song("S1"), song("S2")), ro = true)
        run()
        run()
        assertThat(lib.playlists.keys).containsExactly(own, synced)
        assertThat(records.record!!.shadowed).isEmpty()
    }

    @Test fun `issue 1110 - once the Spotify list is gone here, the computer's playlist comes in with its next edit`() = runTest {
        link()
        val synced = lib.addPlaylist("Chill", listOf(song("S1")), ro = true)
        computerSends(MirrorOp.Pl("m_DeskPlaylist0001", web.at(), null, "Chill", listOf(song("S1"))))
        run()
        assertThat(records.record!!.shadowed).containsKey("m_DeskPlaylist0001")
        lib.playlists.remove(synced)
        run()
        assertThat(records.record!!.shadowed).isEmpty()
        web.post(MirrorOp.Pl("m_DeskPlaylist0001", web.at(), null, "Chill", listOf(song("S1"), song("S2"))))
        run()
        val chill = lib.playlists.entries.single { it.value.name == "Chill" }
        assertThat(chill.value.ro).isFalse()
        assertThat(chill.value.items.map { it.title }).containsExactly("S1", "S2").inOrder()
    }

    // The computer says which list of the phone's each of its copies was taken from (sync-v1 §5.2 `from`).

    private val mix = "m_DeskPlaylist000A" to "spotify-37i9dQZF1E35w5OSqpLQLs"
    private val album = "m_DeskPlaylist000B" to "spotify-album-6dVIqQ8qmQ5GBnJ9shOYGE"
    private val stashMix = "m_DeskPlaylist000C" to "stash-mix-daily-discover"

    /** The copies of a Daily Mix (another day's songs), a saved album and a Stash Mix, as a computer holds them. */
    private fun copiesOfLists() = arrayOf(
        MirrorOp.Pl(mix.first, web.at(), null, "Daily Mix 1", listOf(song("Yesterday 1"), song("Yesterday 2"))),
        MirrorOp.Pl(album.first, web.at(), null, "An Album", listOf(song("Track 1"), song("Track 2"))),
        MirrorOp.Pl(stashMix.first, web.at(), null, "Daily Discover", listOf(song("Found"))),
    )

    @Test fun `issue 1110 - a computer's copies of this phone's mixes, albums and Stash Mixes are known by the list they were taken from`() = runTest {
        link()
        // Shown here or not: a mix Spotify stopped offering, Stash Mixes switched off.
        lib.lists += mapOf(mix.second to false, album.second to true, stashMix.second to false)
        val roadTrip = "m_DeskPlaylist000D"
        web.configure(
            playlists = Dir.BOTH, ids = listOf(mix.first, album.first, stashMix.first, roadTrip),
            // Taken from a list this phone doesn't have (another phone's, say): the account's playlist like any other.
            from = mapOf(mix, album, stashMix, roadTrip to "spotify-5QzYhZ4vJkq0q8bQp2n7Lw"),
        )
        val since = web.head
        web.post(
            *copiesOfLists(),
            MirrorOp.Pl(roadTrip, web.at(), null, "Road trip", listOf(song("R1"))),
            MirrorOp.Joined(Kind.PLAYLISTS, since),
        )
        assertThat(run()).isEqualTo(MirrorRun.Done)
        assertThat(lib.playlists.values.map { it.name }).containsExactly("Road trip")
        // The next day's songs stay out too; nothing is sent, and the computer's playlists stay in the account.
        web.post(MirrorOp.Pl(mix.first, web.at(), null, "Daily Mix 1", listOf(song("Today 1"))))
        run()
        assertThat(lib.playlists.values.map { it.name }).containsExactly("Road trip")
        assertThat(plOps()).isEmpty()
        assertThat(web.config()!!.ids).containsExactly(mix.first, album.first, stashMix.first, roadTrip).inOrder()
    }

    @Test fun `issue 1110 - copies already made here go once the computer says what they are, but one the listener changed here`() = runTest {
        link()
        lib.lists += listOf(mix, album, stashMix).map { it.second to true }
        computerSends(*copiesOfLists())
        run()
        assertThat(lib.playlists.values.map { it.name }).containsExactly("Daily Mix 1", "An Album", "Daily Discover")
        // Kept by the listener under a song of their own.
        val kept = lib.playlists.entries.single { it.value.name == "Daily Mix 1" }
        kept.value.items = kept.value.items + song("Mine")
        run()
        val sent = plOps().size

        web.configure(from = mapOf(mix, album, stashMix))
        assertThat(run()).isEqualTo(MirrorRun.Done)
        assertThat(lib.playlists.values.map { it.name }).containsExactly("Daily Mix 1")
        assertThat(engine.status.value.mirrored).containsExactly(mix.first, kept.key)
        assertThat(records.record!!.deleting).isEmpty()
        assertThat(plOps()).hasSize(sent)
        assertThat(web.config()!!.ids).containsExactly(mix.first, album.first, stashMix.first).inOrder()
        // The changed one goes on as any playlist: another device's edit comes in.
        web.post(MirrorOp.Pl(mix.first, web.at(), plOps().last().let { SyncHashes.playlistHash(it.name, it.items, it.follow) }, "Daily Mix 1", listOf(song("Yesterday 1"), song("Mine"))))
        run()
        assertThat(lib.playlists.values.single().items.map { it.title }).containsExactly("Yesterday 1", "Mine").inOrder()
        // Theirs for good, however often it is changed elsewhere from now on.
        repeat(6) { i ->
            val was = lib.playlists.values.single().let { SyncHashes.playlistHash(it.name, it.items, it.follow) }
            web.post(MirrorOp.Pl(mix.first, web.at(), was, "Daily Mix 1", listOf(song("Edit $i"), song("Mine"))))
            run()
        }
        assertThat(lib.playlists.values.single().items.map { it.title }).containsExactly("Edit 5", "Mine").inOrder()
    }

    @Test fun `issue 1110 - a copy already made here stays while its list isn't shown here, so the only one left never goes`() = runTest {
        link()
        computerSends(*copiesOfLists())
        run()
        assertThat(lib.playlists).hasSize(3)
        // The listener had already taken the phone's own ones away to be rid of the doubles.
        lib.lists += listOf(mix, album, stashMix).map { it.second to false }
        web.configure(from = mapOf(mix, album, stashMix))
        run()
        web.post(MirrorOp.Pl(album.first, web.at(), SyncHashes.playlistHash("An Album", listOf(song("Track 1"), song("Track 2")), null), "An Album", listOf(song("Track 1"))))
        run()
        assertThat(lib.playlists.values.map { it.name to it.items.size }).containsExactly("Daily Mix 1" to 2, "An Album" to 1, "Daily Discover" to 1)
        // Shown again: then it is a double again.
        lib.lists[album.second] = true
        run()
        assertThat(lib.playlists.values.map { it.name }).containsExactly("Daily Mix 1", "Daily Discover")
        // Not shown once more (the mode changed, say): a copy goes once, it doesn't come and go with the list here.
        lib.lists[album.second] = false
        web.post(MirrorOp.Pl(album.first, web.at(), SyncHashes.playlistHash("An Album", listOf(song("Track 1")), null), "An Album", listOf(song("Track 1"), song("Track 2"))))
        run()
        assertThat(lib.playlists.values.map { it.name }).containsExactly("Daily Mix 1", "Daily Discover")
        assertThat(plOps()).isEmpty()
    }

    @Test fun `issue 1110 - once copies are named, a list with the name and songs of the listener's own playlist never stands for it`() = runTest {
        link()
        lib.lists[mix.second] = true
        val roadTrip = "m_DeskPlaylist000D"
        val gym = "m_DeskPlaylist000E"
        web.configure(playlists = Dir.BOTH, ids = listOf(mix.first, roadTrip), from = mapOf(mix))
        val since = web.head
        web.post(copiesOfLists().first(), MirrorOp.Pl(roadTrip, web.at(), null, "Road trip", listOf(song("R1"), song("R2"))), MirrorOp.Joined(Kind.PLAYLISTS, since))
        run()
        assertThat(lib.playlists.values.map { it.name }).containsExactly("Road trip")
        // Made on the computer and added to YouTube Music by the listener: the next sync brings it here as a list of that name.
        lib.addPlaylist("Road trip", listOf(song("R1"), song("R2")), ro = true)
        run()
        assertThat(lib.playlists.values.map { it.name to it.ro }).containsExactly("Road trip" to false, "Road trip" to true)
        // Nor is one kept out whose list came here first.
        lib.addPlaylist("Gym", listOf(song("G1")), ro = true)
        web.configure(ids = web.config()!!.ids + gym)
        web.post(MirrorOp.Pl(gym, web.at(), null, "Gym", listOf(song("G1"))))
        run()
        assertThat(lib.playlists.values.filter { it.name == "Gym" }.map { it.ro }).containsExactly(true, false)
        assertThat(records.record!!.shadowed).isEmpty()
        assertThat(plOps()).isEmpty()
    }

    @Test fun `issue 1110 - a playlist kept out for its name alone comes in as it is now once the computer names its copies`() = runTest {
        link()
        val chill = lib.addPlaylist("Chill", listOf(song("S1"), song("S2")), ro = true)
        val trip = lib.addPlaylist("Road trip", listOf(song("R1")), ro = true)
        computerSends(
            MirrorOp.Pl("m_DeskPlaylist0001", web.at(), null, "Chill", listOf(song("S1"), song("S2"))),
            // The listener's own, which they added to YouTube Music too.
            MirrorOp.Pl("m_DeskPlaylist0002", web.at(), null, "Road trip", listOf(song("R1"))),
        )
        run()
        web.post(MirrorOp.Pl("m_DeskPlaylist0002", web.at(), SyncHashes.playlistHash("Road trip", listOf(song("R1")), null), "Road trip", listOf(song("R1"), song("R2"))))
        run()
        assertThat(records.record!!.shadowed).containsExactly("m_DeskPlaylist0001", chill, "m_DeskPlaylist0002", trip)
        assertThat(lib.playlists.keys).containsExactly(chill, trip)

        // The computer is updated: its copy of the Spotify list is named, the other one is no copy.
        lib.lists["spotify-5QzYhZ4vJkq0q8bQp2n7Lw"] = true
        web.configure(from = mapOf("m_DeskPlaylist0001" to "spotify-5QzYhZ4vJkq0q8bQp2n7Lw"))
        assertThat(run()).isEqualTo(MirrorRun.Done)
        val back = lib.playlists.entries.single { it.key != chill && it.key != trip }
        assertThat(back.value.name to back.value.items.map { it.title }).isEqualTo("Road trip" to listOf("R1", "R2"))
        assertThat(engine.status.value.mirrored).containsExactly("m_DeskPlaylist0002", back.key)
        assertThat(records.record!!.shadowed).isEmpty()
        // It stays, and what the computer changes comes in as for any playlist; nothing went out for any of it.
        web.post(MirrorOp.Pl("m_DeskPlaylist0002", web.at(), SyncHashes.playlistHash("Road trip", listOf(song("R1"), song("R2")), null), "Road trip", listOf(song("R2"))))
        web.post(MirrorOp.Pl("m_DeskPlaylist0001", web.at(), null, "Chill", listOf(song("S1"))))
        run()
        assertThat(lib.playlists.keys).containsExactly(chill, trip, back.key)
        assertThat(back.value.items.map { it.title }).containsExactly("R2")
        assertThat(plOps()).isEmpty()
    }

    @Test fun `issue 1110 - settings written by an app that doesn't know where copies are from lose nothing here, and this phone writes it back`() = runTest {
        link()
        lib.lists[mix.second] = true
        web.configure(playlists = Dir.BOTH, ids = listOf(mix.first), from = mapOf(mix))
        val since = web.head
        web.post(copiesOfLists().first(), MirrorOp.Joined(Kind.PLAYLISTS, since))
        run()
        web.configure(from = emptyMap())
        assertThat(web.config()!!.from).isEmpty()
        web.post(MirrorOp.Pl(mix.first, web.at(), null, "Daily Mix 1", listOf(song("Today 1"))))
        run()
        assertThat(lib.playlists).isEmpty()
        // A playlist added here writes the settings: with it goes what the last ones left out.
        val mine = lib.addPlaylist("Mine", listOf(song("M1")))
        engine.configure(MirrorChange(add = listOf(mine)))
        run()
        assertThat(web.config()!!.from).containsExactly(mix.first, mix.second)
        // A playlist no longer chosen takes its entry with it.
        web.configure(ids = web.config()!!.ids - mix.first)
        run()
        assertThat(MirrorWire.readConfig(records.record!!.configJson!!).from).isEmpty()
    }

    @Test fun `issue 1110 - of two with one name and songs, this phone's own playlist is the one that isn't a copy of its list`() = runTest {
        link()
        lib.lists["spotify-5QzYhZ4vJkq0q8bQp2n7Lw"] = true
        val mine = lib.addPlaylist("Chill", listOf(song("S1"), song("S2")))
        web.configure(
            playlists = Dir.BOTH, ids = listOf("m_DeskPlaylist0001", "m_DeskPlaylist0002"),
            from = mapOf("m_DeskPlaylist0001" to "spotify-5QzYhZ4vJkq0q8bQp2n7Lw"),
        )
        val since = web.head
        web.post(
            MirrorOp.Pl("m_DeskPlaylist0001", web.at(), null, "Chill", listOf(song("S1"), song("S2"))),
            MirrorOp.Pl("m_DeskPlaylist0002", web.at(), null, "Chill", listOf(song("S1"), song("S2"))),
            MirrorOp.Joined(Kind.PLAYLISTS, since),
        )
        run()
        assertThat(lib.playlists.keys).containsExactly(mine)
        assertThat(engine.status.value.mirrored).containsExactly("m_DeskPlaylist0002", mine)
    }

    private companion object {
        /**
         * A tenth of the app's part, filled by a tenth of the songs ([SMALL_PART_SONGS] of random 24-letter words): a push of
         * them is cut into the same batches as 20,000 songs in a real part, with a tenth of the work.
         */
        const val SMALL_PART = SyncCrypto.PART_BYTES / 10
        const val SMALL_PART_SONGS = 2_000
    }
}
