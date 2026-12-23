package com.stash.core.data.weblink.mirror

import com.google.common.truth.Truth.assertThat
import com.stash.core.data.weblink.FakeBrowser
import com.stash.core.data.weblink.FakeSyncServer
import com.stash.core.data.weblink.InMemoryWebLinkStore
import com.stash.core.data.weblink.PairingSession
import com.stash.core.data.weblink.PairingState
import com.stash.core.data.weblink.SyncCrypto
import com.stash.core.data.weblink.SyncResult
import com.stash.core.data.weblink.WebLinkRepository
import kotlinx.coroutines.test.runTest
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Where a like was made (sync-v1 §7.1 "Where a like was made", rules 4-10) on the phone, against a scripted browser: the relabel of
 * the service-only likes sent before origins (once, in batches, never held), what a received like without `stash` does here, the
 * catch-up of a record saved before origins (from the log and through a snapshot), a snapshot from an app before origins, "Keep"
 * on held unlikes of service-only likes, and the first merge.
 */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [33])
class MirrorLikeOriginsTest {
    private val server = FakeSyncServer()
    private val store = InMemoryWebLinkStore()
    private val repo = WebLinkRepository(server, store)
    private var clock = 3_000_000L
    private val session = PairingSession(server, store, repo, phoneName = { "Pixel 5" }, now = { clock }, sleep = { clock += it })
    private val lib = FakeMirrorLibrary()
    private val records = InMemoryMirrorStore()
    private var minted = 0
    private var partBytes = SyncCrypto.PART_BYTES
    private val engine by lazy { MirrorEngine(server, store, repo, records, lib, { clock }, { "m_Phone%011d".format(++minted) }, partBytes) }
    private lateinit var web: WebSide
    private lateinit var browser: FakeBrowser
    private val me: String get() = store.id!!.deviceId

    private suspend fun link() {
        val b = FakeBrowser(server, name = "Chrome on Windows")
        val link = b.openCode()
        server.onAnswered = { slot ->
            b.readAnswer(slot)
            b.reply()
        }
        session.open(link)
        assertThat(session.confirm()).isEqualTo(PairingState.Linked("Chrome on Windows", b.deviceId))
        repo.refresh()
        browser = b
        web = WebSide(server, b)
    }

    private suspend fun run() = engine.sync().also { clock += 1_000 }

    private fun likeOps(device: String) = web.ops(device).filterIsInstance<MirrorOp.Like>()

    /** The phone turns likes on: it joins at once and sends what it holds. */
    private suspend fun likesOn() = assertThat(engine.configure(MirrorChange(dirs = mapOf(Kind.LIKES to Dir.BOTH)))).isEqualTo(MirrorRun.Done)

    /** The browser's next ops are newer than anything the phone stamped so far. */
    private fun webAhead() {
        web.wall = server.serverNow + 60_000
    }

    private fun only(vararg services: String) {
        lib.services.clear()
        lib.services += services
    }

    private fun record() = records.record!!

    /** The browser writes a snapshot of [st] at the log's head. */
    private suspend fun webSnapshot(st: (Long) -> MirrorState) {
        val uptoSeq = web.head
        val space = server.spaces.getValue(web.spaceId)
        val key = SyncCrypto.dataKey(store.space()!!.keyFor(space.epoch)!!, web.spaceId)
        val envs = SyncCrypto.sealParts(key, web.spaceId, space.epoch, { p, n -> SyncCrypto.Place.snapshot(uptoSeq, p, n) }, MirrorWire.stateJson(st(uptoSeq)))
        for ((i, e) in envs.withIndex()) check(server.putSnapshot(browser.auth, web.spaceId, uptoSeq, i, envs.size, e) is SyncResult.Ok)
    }

    /** As an app from before origins saved its record: no `likedOn` kept anywhere, no notes in the base, and no `likesUpto`. */
    private fun forgetOrigins() {
        val r = record()
        r.baseLikes = r.baseLikes.map { it.copy(likedOn = null, listed = null) }
        r.view = r.view.copy(likes = r.view.likes.map { it.copy(likedOn = null) })
        r.likesUpto = 0
        records.record = r
    }

    // ------------------------------------------------------------------------------------------------ the relabel

    @Test fun `the relabel - each service-only like sent before origins goes once more with its service, in batches, never held`() = runTest {
        partBytes = SMALL_PART
        link()
        val rnd = java.util.Random(5)
        val chars = "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789"
        fun word() = (1..24).map { chars[rnd.nextInt(62)] }.joinToString("")
        val n = SMALL_PART_SONGS
        repeat(n) { lib.like(song(word(), word()), external = true) } // on the Spotify list only
        repeat(5) { lib.like(song("Heart $it")) }
        lib.unknownOrigins = true // the app before origins
        likesOn()
        val old = likeOps(me)
        assertThat(old).hasSize(n + 5)
        assertThat(old.all { it.on && it.likedOn == null }).isTrue()
        val batchesBefore = web.batches(me).size

        lib.unknownOrigins = false // updated
        server.failPostsAfter = 1
        assertThat(run()).isInstanceOf(MirrorRun.Retry::class.java)
        val first = likeOps(me).drop(n + 5)
        assertThat(first).isNotEmpty() // the first batch landed...
        assertThat(first.size).isLessThan(n) // ...and the rest didn't
        server.failPostsAfter = null
        assertThat(run()).isEqualTo(MirrorRun.Done)

        val relabel = likeOps(me).drop(n + 5)
        // Every Spotify-only like once, still liked, now saying where; a real Stash like sends nothing.
        assertThat(relabel).hasSize(n)
        assertThat(relabel.map { it.s.title }.toSet()).hasSize(n)
        assertThat(relabel.all { it.on && it.likedOn == listOf("spotify") }).isTrue()
        assertThat(relabel.none { it.s.title.startsWith("Heart") }).isTrue()
        assertThat(web.batches(me).size - batchesBefore).isAtLeast(2) // cut into batches as any push
        // Likes, not unlikes: thousands of them never trip the hold.
        assertThat(engine.status.value.heldRemovals).isEqualTo(0)
        assertThat(record().baseLikes.count { it.likedOn == listOf("spotify") }).isEqualTo(n)

        // Never again.
        run()
        run()
        assertThat(likeOps(me)).hasSize(2 * n + 5)
    }

    // ------------------------------------------------------------------------------------------------ receiving

    @Test fun `a like from another device without stash never makes a Stash like here, clears one, and touches no list`() = runTest {
        link()
        only("spotify") // this phone syncs Spotify's Liked Songs only
        lib.like(song("Heart here"))
        lib.likeOn(song("Heart and Spotify"), "stash", "spotify")
        likesOn()
        val sent = likeOps(me).size
        webAhead()
        web.post(
            MirrorOp.Like(song("YouTube there"), true, web.at(), listOf("youtube")), // not held here: nothing
            MirrorOp.Like(song("New heart"), true, web.at(), listOf("stash")),
            MirrorOp.Like(song("Heart here"), true, web.at(), listOf("soundcloud")), // un-hearted there, liked on SoundCloud there
            MirrorOp.Like(song("Heart and Spotify"), true, web.at(), listOf("spotify")), // un-hearted there
            MirrorOp.Like(song("Unknown"), true, web.at()), // from an app before origins: a Stash like, as always
        )
        assertThat(run()).isEqualTo(MirrorRun.Done)
        assertThat(lib.likedTitles()).containsExactly("New heart", "Heart and Spotify", "Unknown")
        assertThat(lib.originsOf("Heart and Spotify")).containsExactly("spotify") // still on its Spotify list
        assertThat(lib.originsOf("New heart")).containsExactly("stash")
        // Not a song this phone couldn't hold: the base keeps it liked, with its origins.
        val base = record().baseLikes.associate { it.s.title to (it.on to it.likedOn) }
        assertThat(base["YouTube there"]).isEqualTo(true to listOf("youtube"))
        assertThat(base["Heart here"]).isEqualTo(true to listOf("soundcloud"))
        // Nothing goes back: the YouTube and SoundCloud likes are another device's word here, and the rest agree.
        run()
        assertThat(likeOps(me)).hasSize(sent)
    }

    @Test fun `a like on a service this version doesn't know is never unliked here, and a heart made here is`() = runTest {
        link()
        likesOn()
        webAhead()
        web.post(MirrorOp.Like(song("Elsewhere"), true, web.at(), emptyList()), MirrorOp.Like(song("Heart"), true, web.at(), listOf("stash")))
        run()
        run()
        assertThat(lib.likedTitles()).containsExactly("Heart")
        assertThat(likeOps(me)).isEmpty()

        lib.unlike(song("Heart"))
        run()
        assertThat(likeOps(me).map { it.s.title to it.on }).containsExactly("Heart" to false)
        assertThat(record().view.likes.filter { it.on }.map { it.s.title }).containsExactly("Elsewhere")
    }

    // ------------------------------------------------------------------------------------------------ catching up (rule 10)

    @Test fun `a record saved before origins reads the log's likes again, fills them, and takes back the Stash like a service like became`() = runTest {
        link()
        only("youtube")
        likesOn()
        webAhead()
        web.post(MirrorOp.Like(song("Imported"), true, web.at(), listOf("spotify")), MirrorOp.Like(song("Heart"), true, web.at(), listOf("stash")))
        run()
        run()
        val sent = likeOps(me).size
        // What the app before origins kept: no origins, and the Spotify like taken as a Stash like.
        forgetOrigins()
        lib.like(song("Imported"))

        assertThat(run()).isEqualTo(MirrorRun.Done)
        assertThat(lib.likedTitles()).containsExactly("Heart")
        val r = record()
        assertThat(r.likesUpto).isEqualTo(r.seen)
        assertThat(r.baseLikes.associate { it.s.title to it.likedOn }).containsExactly("Imported", listOf("spotify"), "Heart", listOf("stash"))
        assertThat(r.view.likes.associate { it.s.title to it.likedOn }).containsExactly("Imported", listOf("spotify"), "Heart", listOf("stash"))
        // Nothing is sent for it: the Spotify like is the other device's word (this phone has no Spotify list).
        assertThat(likeOps(me)).hasSize(sent)
        // Done once: a later run reads nothing again.
        val reads = server.calls.count { it == "logAfter:0" }
        run()
        assertThat(server.calls.count { it == "logAfter:0" }).isEqualTo(reads)
    }

    @Test fun `origins read again leave the note of what the list here holds, so a song that leaves it later is taken back`() = runTest {
        link()
        only("spotify")
        lib.like(song("On both lists"), external = true)
        // From the web only: nothing is sent, so no push looks at the lists again.
        webShares(mapOf("On both lists" to listOf("spotify"), "Only there" to listOf("spotify")), Dir.TO_PHONE)
        run()
        forgetOrigins()
        assertThat(run()).isEqualTo(MirrorRun.Done)
        assertThat(record().baseLikes.associate { it.s.title to (it.likedOn to it.listed) }).containsExactly(
            "On both lists", listOf("spotify") to listOf("spotify"),
            "Only there", listOf("spotify") to emptyList<String>(),
        )

        lib.unlike(song("On both lists"))
        webAhead()
        web.configure(likes = Dir.BOTH)
        run()
        assertThat(likeOps(me).map { it.s.title to it.on }).containsExactly("On both lists" to false)
    }

    @Test fun `the catch-up goes through the snapshot when the log was compacted meanwhile`() = runTest {
        link()
        only("youtube")
        likesOn()
        webAhead()
        web.post(MirrorOp.Like(song("Imported"), true, web.at(), listOf("spotify")))
        run()
        run()
        // The browser compacts with the origins it holds; the phone's record is from before origins.
        val view = record().view
        webSnapshot { upto -> MirrorView.stateOf(view, upto) }
        forgetOrigins()
        lib.like(song("Imported"))

        assertThat(run()).isEqualTo(MirrorRun.Done)
        assertThat(lib.likedTitles()).isEmpty()
        val r = record()
        assertThat(r.likesUpto).isEqualTo(r.seen)
        assertThat(r.baseLikes.single().likedOn).containsExactly("spotify")
        assertThat(r.view.likes.single().likedOn).containsExactly("spotify")
    }

    @Test fun `a snapshot from an app before origins keeps the origins this phone holds, and takes nothing back`() = runTest {
        link()
        only("youtube")
        likesOn()
        webAhead()
        web.post(MirrorOp.Like(song("Imported"), true, web.at(), listOf("spotify")))
        run()
        val held = record().view
        val laterAt = web.at()
        web.post(MirrorOp.Like(song("Later"), true, laterAt))
        // An old app writes the snapshot at the head (past this phone's position): its likes without origins, the rest as it was.
        webSnapshot { upto ->
            val st = MirrorView.stateOf(held, upto)
            st.copy(likes = st.likes.map { it.copy(likedOn = null) } + MirrorState.StateLike(song("Later"), true, laterAt))
        }
        assertThat(run()).isEqualTo(MirrorRun.Done)
        val r = record()
        assertThat(r.snapUpto).isGreaterThan(0)
        assertThat(r.view.likes.single { it.s.title == "Imported" }.likedOn).containsExactly("spotify")
        assertThat(r.baseLikes.single { it.s.title == "Imported" }.likedOn).containsExactly("spotify")
        assertThat(lib.likedTitles()).containsExactly("Later")
    }

    // ------------------------------------------------------------------------------------------------ Keep on held unlikes

    @Test fun `keeping held unlikes of Spotify-only likes keeps them in the space, makes no heart of them, and doesn't hold again`() = runTest {
        link()
        repeat(MirrorEngine.MASS_REMOVALS) { lib.like(song("S$it"), external = true) }
        lib.like(song("Own"))
        likesOn()
        val sent = likeOps(me).size
        // They leave the Spotify list here (and the heart goes too): one run would unlike them all.
        repeat(MirrorEngine.MASS_REMOVALS) { lib.unlike(song("S$it")) }
        lib.unlike(song("Own"))
        run()
        assertThat(engine.status.value.heldRemovals).isEqualTo(MirrorEngine.MASS_REMOVALS + 1)

        engine.releaseRemovals(send = false)
        // The heart is a heart again; the Spotify-only likes never become one.
        assertThat(lib.likedTitles()).containsExactly("Own")
        run()
        assertThat(engine.status.value.heldRemovals).isEqualTo(0)
        assertThat(likeOps(me)).hasSize(sent) // nothing sent: the space keeps them as they are
        assertThat(record().keptLikes).hasSize(MirrorEngine.MASS_REMOVALS)

        // One back on the Spotify list: still nothing to send, and it is no longer only kept.
        lib.like(song("S0"), external = true)
        run()
        assertThat(likeOps(me)).hasSize(sent)
        assertThat(record().keptLikes).hasSize(MirrorEngine.MASS_REMOVALS - 1)
    }

    // ------------------------------------------------------------------------------------------------ first merge

    @Test fun `Combine - a heart there makes a heart of a song liked here on Spotify, an unknown one keeps this phone's own`() = runTest {
        link()
        only("spotify")
        lib.like(song("Heart there"), external = true)
        lib.like(song("Old"), external = true)
        web.configure(likes = Dir.BOTH)
        val since = web.head
        web.post(
            MirrorOp.Like(song("Heart there"), true, web.at(), listOf("stash")),
            MirrorOp.Like(song("Old"), true, web.at()), // an app before origins (this phone's own, sent before a reinstall, say)
            MirrorOp.Like(song("YouTube there"), true, web.at(), listOf("youtube")),
            MirrorOp.Like(song("New heart"), true, web.at(), listOf("stash")),
            MirrorOp.Joined(Kind.LIKES, since),
        )
        assertThat(run()).isEqualTo(MirrorRun.Done)
        assertThat(engine.status.value.question).isNull() // nothing here is missing there: Combine
        assertThat(lib.likedTitles()).containsExactly("Heart there", "Old", "New heart")
        assertThat(lib.originsOf("Heart there")).containsExactly("stash", "spotify").inOrder()
        assertThat(lib.originsOf("Old")).containsExactly("spotify")
        // It says where its own are liked: both for the heart, Spotify alone for the unknown one.
        assertThat(likeOps(me).map { it.s.title to it.likedOn }).containsExactly(
            "Heart there" to listOf("stash", "spotify"),
            "Old" to listOf("spotify"),
        )
    }

    @Test fun `Use theirs - a heart the space doesn't have is cleared, the song stays on its Spotify list and isn't sent back`() = runTest {
        link()
        only("spotify")
        lib.likeOn(song("Mine on Spotify"), "stash", "spotify")
        lib.like(song("Mine"))
        lib.like(song("Shared"))
        web.configure(likes = Dir.BOTH)
        val since = web.head
        web.post(
            MirrorOp.Like(song("Shared"), true, web.at(), listOf("youtube")), // liked there on YouTube Music only
            MirrorOp.Like(song("Theirs"), true, web.at(), listOf("stash")),
            MirrorOp.Joined(Kind.LIKES, since),
        )
        run()
        assertThat(engine.answer(FirstMergeChoice.THEIRS, engine.status.value.question)).isEqualTo(MirrorRun.Done)
        assertThat(lib.likedTitles()).containsExactly("Mine on Spotify", "Theirs")
        assertThat(lib.originsOf("Mine on Spotify")).containsExactly("spotify")
        assertThat(likeOps(me)).isEmpty()
        run()
        assertThat(likeOps(me)).isEmpty()
    }

    // -- A like there that is only on a service, of a song nothing here holds: this phone never unliked it

    /** The browser turns likes on (again, when they were) and shares [likes], each with where it is liked: a first merge here. */
    private suspend fun webShares(likes: Map<String, List<String>>, dir: Dir = Dir.BOTH) {
        web.configure(likes = Dir.OFF)
        web.configure(likes = dir)
        val since = web.head
        web.post(*likes.map { (title, on) -> MirrorOp.Like(song(title), true, web.at(), on) }.toTypedArray(), MirrorOp.Joined(Kind.LIKES, since))
    }

    private fun unliked() = likeOps(me).filter { !it.on }.map { it.s.title }

    private fun kept() = record().keptLikes.map { it.title }

    @Test fun `the first merge unlikes nothing there that isn't here, also once the service is connected here later`() = runTest {
        link()
        only("spotify")
        lib.like(song("Both"), external = true)
        webShares(mapOf("Both" to listOf("spotify"), "New on Spotify" to listOf("spotify"), "On YouTube" to listOf("youtube"), "Elsewhere" to emptyList()))
        assertThat(run()).isEqualTo(MirrorRun.Done)
        assertThat(engine.status.value.question).isNull()
        // A like on a service makes nothing here, and its missing here isn't an unlike.
        assertThat(lib.likedTitles()).containsExactly("Both")
        assertThat(run()).isEqualTo(MirrorRun.Done)
        assertThat(likeOps(me)).isEmpty()

        // YouTube Music connected here afterwards: its Liked Songs come in without the one another phone has there.
        only("spotify", "youtube")
        lib.like(song("Mine on YouTube"), external = true, service = "youtube")
        run()
        assertThat(likeOps(me).map { it.s.title to it.on }).containsExactly("Mine on YouTube" to true)
        assertThat(record().baseLikes.filter { it.on }.map { it.s.title }).containsExactly("Both", "New on Spotify", "On YouTube", "Elsewhere", "Mine on YouTube")
    }

    @Test fun `a like the first merge left there goes its usual way once the song is here, or is unliked there`() = runTest {
        link()
        only("spotify")
        webShares(listOf("Comes with a sync", "Hearted here", "Unliked there", "Never here").associateWith { listOf("spotify") })
        run()
        assertThat(likeOps(me)).isEmpty()

        lib.like(song("Comes with a sync"), external = true)
        lib.like(song("Hearted here"))
        webAhead()
        web.post(MirrorOp.Like(song("Unliked there"), false, web.at()))
        run()
        // The heart goes, beside the Spotify like there; the song the Spotify sync brought agrees with the space.
        assertThat(likeOps(me).map { Triple(it.s.title, it.on, it.likedOn) }).containsExactly(Triple("Hearted here", true, listOf("stash", "spotify")))
        assertThat(kept()).containsExactly("Never here")

        // Taken off Spotify, and the heart off, after that. The first was on the list here, so its like goes. Of the other one only
        // the heart was made here: that goes, and the Spotify like there stays.
        lib.unlike(song("Comes with a sync"))
        lib.unlike(song("Hearted here"))
        run()
        run()
        assertThat(likeOps(me).drop(1).map { Triple(it.s.title, it.on, it.likedOn) })
            .containsExactly(Triple("Comes with a sync", false, null), Triple("Hearted here", true, listOf("spotify")))
    }

    @Test fun `Use theirs leaves every like there, also one whose heart it clears here, and Use mine takes the extras out`() = runTest {
        link()
        only("spotify")
        lib.like(song("Mine"))
        lib.like(song("Heart here"))
        lib.likeOn(song("Heart and Spotify here"), "stash", "spotify")
        val theirs = listOf("Heart here", "Heart and Spotify here", "Only there").associateWith { listOf("spotify") }
        webShares(theirs)
        run()
        assertThat(engine.answer(FirstMergeChoice.THEIRS, engine.status.value.question)).isEqualTo(MirrorRun.Done)
        assertThat(lib.likedTitles()).containsExactly("Heart and Spotify here") // still on its Spotify list
        run()
        assertThat(likeOps(me)).isEmpty()
        assertThat(kept()).containsExactly("Heart here", "Only there")

        // Likes off and on again, answered the other way: that choice is to take them out.
        lib.like(song("Mine"))
        webShares(theirs)
        run()
        assertThat(engine.answer(FirstMergeChoice.MINE, engine.status.value.question)).isEqualTo(MirrorRun.Done)
        assertThat(unliked()).containsExactly("Heart here", "Only there")
        assertThat(kept()).isEmpty()
    }

    @Test fun `likes that only came from the web, then go both ways - what isn't here stays liked there`() = runTest {
        link()
        only("spotify")
        lib.like(song("Mine"))
        webShares(mapOf("Theirs" to listOf("stash"), "Only there" to listOf("spotify")), Dir.TO_PHONE)
        run()
        engine.answer(FirstMergeChoice.COMBINE, engine.status.value.question)
        assertThat(lib.likedTitles()).containsExactly("Mine", "Theirs")
        assertThat(likeOps(me)).isEmpty()
        webAhead()
        web.configure(likes = Dir.BOTH)
        run()
        assertThat(likeOps(me).map { it.s.title to it.on }).containsExactly("Mine" to true)
    }

    @Test fun `likes that aren't here are never among the held unlikes, whether those are kept or sent`() = runTest {
        link()
        only("spotify")
        val mine = List(MirrorEngine.MASS_REMOVALS) { "S$it" }
        val onlyThere = List(5) { "There $it" }
        fun listHere(on: Boolean) = mine.forEach { if (on) lib.like(song(it), external = true) else lib.unlike(song(it)) }
        listHere(true)
        webShares((mine + onlyThere).associateWith { listOf("spotify") })
        run()
        assertThat(likeOps(me)).isEmpty()

        // The whole list goes here (another Spotify account, say): its songs are held, and those that never were here aren't.
        listHere(false)
        run()
        assertThat(engine.status.value.heldRemovals).isEqualTo(mine.size)
        engine.releaseRemovals(send = false)
        run()
        assertThat(engine.status.value.heldRemovals).isEqualTo(0)
        assertThat(likeOps(me)).isEmpty()
        assertThat(kept()).containsExactlyElementsIn(mine + onlyThere)

        listHere(true)
        run()
        listHere(false)
        run()
        assertThat(engine.status.value.heldRemovals).isEqualTo(mine.size)
        engine.releaseRemovals(send = true)
        assertThat(unliked()).containsExactlyElementsIn(mine)
    }

    private companion object {
        /** As [MirrorEngineTest]'s: a tenth of the app's part, filled by a tenth of the songs. */
        const val SMALL_PART = SyncCrypto.PART_BYTES / 10
        const val SMALL_PART_SONGS = 2_000
    }
}
