package com.stash.core.data.weblink.mirror

import com.google.common.truth.Truth.assertThat
import com.stash.core.data.weblink.Base64Url
import com.stash.core.data.weblink.DeviceAuth
import com.stash.core.data.weblink.FakeBrowser
import com.stash.core.data.weblink.FakeSyncServer
import com.stash.core.data.weblink.InMemoryWebLinkStore
import com.stash.core.data.weblink.PairingSession
import com.stash.core.data.weblink.PairingState
import com.stash.core.data.weblink.SyncApi
import com.stash.core.data.weblink.SyncCrypto
import com.stash.core.data.weblink.SyncErrorCode
import com.stash.core.data.weblink.SyncResult
import com.stash.core.data.weblink.WebLinkRepository
import kotlinx.coroutines.test.runTest
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The phone's playlist covers against a scripted browser (sync-v1 §12): a cover from the space taken, a cover made here uploaded
 * first and then named in an op, the first-sync rule (the space's cover wins; the phone's goes only when the space has none),
 * a change and a removal either way, refused uploads that wait an hour, the hold after a snapshot without `covers`, the echo, a
 * record saved before covers catching up, and above all that no cover problem ever fails or stalls the rest of a run.
 */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [33])
class MirrorCoversEngineTest {
    private val server = FakeSyncServer()
    private val store = InMemoryWebLinkStore()
    private val repo = WebLinkRepository(server, store)
    private var clock = 3_000_000L
    private val session = PairingSession(server, store, repo, phoneName = { "Pixel 5" }, now = { clock }, sleep = { clock += it })
    private val lib = FakeMirrorLibrary()
    private val records = InMemoryMirrorStore()
    private var minted = 0
    private val engine by lazy { MirrorEngine(server, store, repo, records, lib, { clock }, { "m_Phone%011d".format(++minted) }) }
    private lateinit var web: WebSide
    private lateinit var browser: FakeBrowser
    private val me: String get() = store.id!!.deviceId
    private val mid = "m_WebPlaylist00001"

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

    /** A JPEG the mirror accepts (a frame header, then [tag]-filled bytes): different tags are different pictures. */
    private fun jpeg(tag: Int, extra: Int = 40): ByteArray =
        byteArrayOf(0xff.toByte(), 0xd8.toByte(), 0xff.toByte(), 0xc0.toByte(), 0, 8, 8, 2, 0, 2, 0, 0) + ByteArray(extra) { tag.toByte() }

    private fun shaOf(b: ByteArray) = Base64Url.encode(SyncCrypto.sha256(b))

    /** The browser uploads [bytes] as a cover and returns what its `plCover` op names. */
    private fun webCover(bytes: ByteArray): CoverRef {
        val cid = SyncCrypto.mintCoverId()
        val k = SyncCrypto.randomBytes(32)
        val put = kotlinx.coroutines.runBlocking { server.putCover(browser.auth, web.spaceId, cid, SyncCrypto.sealCover(k, web.spaceId, cid, bytes)) }
        check(put is SyncResult.Ok) { "upload: $put" }
        webPuts++
        val size = MirrorCovers.jpegSize(bytes)!!
        return CoverRef(cid, Base64Url.encode(k), shaOf(bytes), size.w, size.h)
    }

    /** The browser shares playlist [mid] ("Mix", one song) and, when given, its cover; the phone's first run takes it in. */
    private suspend fun webPlaylist(cover: CoverRef? = null, name: String = "Mix") {
        web.configure(playlists = Dir.BOTH, ids = listOf(mid))
        val since = web.head
        web.wall = server.serverNow + 60_000
        val ops = mutableListOf<MirrorOp>(MirrorOp.Pl(mid, web.at(), null, name, listOf(song("One"))), MirrorOp.Joined(Kind.PLAYLISTS, since))
        if (cover != null) ops += MirrorOp.PlCover(mid, web.at(), cover)
        web.post(*ops.toTypedArray())
    }

    private fun localMix() = lib.playlists.entries.single { it.value.name == "Mix" }

    private fun covers() = server.spaces.getValue(web.spaceId).covers

    private fun coverOps() = web.ops(me).filterIsInstance<MirrorOp.PlCover>()

    /** Uploads by the browser side of a test (not the phone's). */
    private var webPuts = 0

    private fun puts() = server.calls.count { it.startsWith("putCover") } - webPuts

    private fun gets() = server.calls.count { it.startsWith("getCover") }

    /** The picture [ref] names, read back from the service as a browser would. */
    private fun opened(ref: CoverRef): ByteArray =
        SyncCrypto.openCover(Base64Url.decode(ref.k), web.spaceId, ref.cid, covers().getValue(ref.cid).first)

    // ------------------------------------------------------------------------------------------------ taking

    @Test fun `a cover from the space is written here on the first sync, once, and nothing goes back`() = runTest {
        link()
        val a = jpeg(1)
        webPlaylist(webCover(a))
        assertThat(run()).isEqualTo(MirrorRun.Done)
        assertThat(localMix().value.cover).isEqualTo(a)
        assertThat(coverOps()).isEmpty()
        assertThat(puts()).isEqualTo(0)
        val before = gets()
        assertThat(run()).isEqualTo(MirrorRun.Done)
        assertThat(gets()).isEqualTo(before) // agreed: not fetched again
        assertThat(lib.coverWrites).hasSize(1)
        assertThat(records.record!!.covers.base).containsKey(mid)
    }

    @Test fun `a newer cover from elsewhere replaces the one here, and a removal from elsewhere removes it`() = runTest {
        link()
        val a = jpeg(1)
        val b = jpeg(2)
        webPlaylist(webCover(a))
        run()
        web.wall = server.serverNow + 120_000
        web.post(MirrorOp.PlCover(mid, web.at(), webCover(b)))
        run()
        assertThat(localMix().value.cover).isEqualTo(b)
        web.wall = server.serverNow + 180_000
        web.post(MirrorOp.PlCover(mid, web.at(), null))
        run()
        assertThat(localMix().value.cover).isNull()
        assertThat(coverOps()).isEmpty() // taking is never an edit: nothing was sent back
    }

    @Test fun `a restore landing while a cover downloads - no restored playlist gets it, and the next start brings it to its own`() = runTest {
        link()
        webPlaylist()
        run()
        val mix = localMix().key
        web.wall = server.serverNow + 120_000
        web.post(MirrorOp.PlCover(mid, web.at(), webCover(jpeg(1))))
        val busy = object : SyncApi by server {
            override suspend fun getCover(auth: DeviceAuth, spaceId: String, cid: String) = server.getCover(auth, spaceId, cid).also {
                lib.restore(mapOf(mix to FakeMirrorLibrary.Pl("Wedding", listOf(song("First dance")))))
                records.swapped = true
            }
        }
        val underWay = MirrorEngine(busy, store, repo, records, lib, { clock }, { "m_underway00000000" })
        assertThat(underWay.sync()).isInstanceOf(MirrorRun.Retry::class.java) // stops there, as covers alone never make a run do
        assertThat(lib.coverWrites).isEmpty()
        records.startedAgain()
        assertThat(run()).isEqualTo(MirrorRun.Done)
        assertThat(localMix().value.cover).isEqualTo(jpeg(1))
        assertThat(lib.playlists.getValue(mix).cover).isNull()
    }

    @Test fun `the first-sync rule - the phone's own cover goes only when the space has none`() = runTest {
        link()
        val own = jpeg(7)
        val theirs = jpeg(8)
        // The space has a cover for "Mix", the phone has another on the same playlist (same songs: one playlist).
        val p = lib.addPlaylist("Mix", listOf(song("One")))
        lib.playlists.getValue(p).cover = own
        webPlaylist(webCover(theirs))
        assertThat(engine.configure(MirrorChange(add = listOf(p)))).isEqualTo(MirrorRun.Done)
        run()
        assertThat(lib.playlists.getValue(p).cover).isEqualTo(theirs) // the space's wins
        assertThat(puts()).isEqualTo(0)
        assertThat(coverOps()).isEmpty()
    }

    @Test fun `a cover here goes up when the space has none - uploaded first, then named in an op that opens to the same picture`() = runTest {
        link()
        val own = jpeg(3)
        val p = lib.addPlaylist("Run", listOf(song("R1")))
        lib.playlists.getValue(p).cover = own
        assertThat(engine.configure(MirrorChange(dirs = mapOf(Kind.PLAYLISTS to Dir.BOTH), add = listOf(p)))).isEqualTo(MirrorRun.Done)
        val op = coverOps().single()
        val ref = op.cover!!
        assertThat(op.id).isEqualTo(web.config()!!.ids.single())
        assertThat(ref.sha).isEqualTo(shaOf(own))
        assertThat(ref.cid).matches(MirrorWire.COVER_ID.pattern)
        assertThat(opened(ref)).isEqualTo(own)
        assertThat(server.calls.indexOf("putCover:${ref.cid}")).isLessThan(server.calls.indexOf("postLog"))
        assertThat(puts()).isEqualTo(1)
        // Agreed: another run sends nothing more.
        run()
        assertThat(coverOps()).hasSize(1)
        assertThat(puts()).isEqualTo(1)
    }

    @Test fun `a cover changed here is a new cover, the old one is deleted from the service, a removal says null and is sent once`() = runTest {
        link()
        val p = lib.addPlaylist("Run", listOf(song("R1")))
        lib.playlists.getValue(p).cover = jpeg(1)
        engine.configure(MirrorChange(dirs = mapOf(Kind.PLAYLISTS to Dir.BOTH), add = listOf(p)))
        val first = coverOps().single().cover!!
        lib.playlists.getValue(p).cover = jpeg(2)
        run()
        val second = coverOps().last().cover!!
        assertThat(second.cid).isNotEqualTo(first.cid)
        assertThat(opened(second)).isEqualTo(jpeg(2))
        assertThat(covers().keys).containsExactly(second.cid) // the first is nobody's now
        lib.playlists.getValue(p).cover = null
        run()
        assertThat(coverOps().last().cover).isNull()
        assertThat(covers()).isEmpty()
        run()
        assertThat(coverOps()).hasSize(3)
    }

    @Test fun `a picture the mirror doesn't carry never goes and never counts as a change`() = runTest {
        link()
        val p = lib.addPlaylist("Run", listOf(song("R1")))
        lib.playlists.getValue(p).otherArt = true // a service's picture
        engine.configure(MirrorChange(dirs = mapOf(Kind.PLAYLISTS to Dir.BOTH), add = listOf(p)))
        run()
        assertThat(coverOps()).isEmpty()
        assertThat(puts()).isEqualTo(0)
    }

    @Test fun `a cover only goes in the directions playlists mirror - web to phone sends none, phone to web takes none`() = runTest {
        link()
        val p = lib.addPlaylist("Run", listOf(song("R1")))
        lib.playlists.getValue(p).cover = jpeg(4)
        engine.configure(MirrorChange(dirs = mapOf(Kind.PLAYLISTS to Dir.TO_PHONE), add = listOf(p)))
        run()
        assertThat(coverOps()).isEmpty()
        engine.configure(MirrorChange(dirs = mapOf(Kind.PLAYLISTS to Dir.TO_WEB)))
        run()
        assertThat(coverOps()).hasSize(1)
    }

    // ------------------------------------------------------------------------------------------------ refusals and back-off

    /** 300 covers in the space: the most it holds (sync-v1 §12.7). */
    private fun fillSpace() = repeat(MirrorCovers.MAX_SPACE_COVERS) { webCover(jpeg(1)) }

    @Test fun `a full space refuses the upload - nothing goes, the rest of the run does, and the picture waits an hour and for room`() = runTest {
        link()
        fillSpace()
        val p = lib.addPlaylist("Run", listOf(song("R1")))
        lib.playlists.getValue(p).cover = jpeg(5)
        assertThat(engine.configure(MirrorChange(dirs = mapOf(Kind.PLAYLISTS to Dir.BOTH), add = listOf(p)))).isEqualTo(MirrorRun.Done)
        assertThat(coverOps()).isEmpty()
        assertThat(web.ops(me).filterIsInstance<MirrorOp.Pl>()).hasSize(1) // the playlist itself went
        assertThat(puts()).isEqualTo(1)
        assertThat(records.record!!.covers.pending).isEmpty() // checked after its id: nothing is stored under it
        run()
        run()
        assertThat(puts()).isEqualTo(1) // not again within the hour
        // An hour later, with room: the totals are looked at, and it goes.
        clock += 61 * 60_000
        server.serverNow += 61 * 60_000 // the engine reads time from the service
        covers().clear()
        run()
        assertThat(server.calls).contains("coverList")
        assertThat(coverOps()).hasSize(1)
        assertThat(puts()).isEqualTo(2)
    }

    @Test fun `an hour later with no room the picture keeps waiting, and only the totals are asked`() = runTest {
        link()
        fillSpace()
        val p = lib.addPlaylist("Run", listOf(song("R1")))
        lib.playlists.getValue(p).cover = jpeg(5)
        engine.configure(MirrorChange(dirs = mapOf(Kind.PLAYLISTS to Dir.BOTH), add = listOf(p)))
        clock += 61 * 60_000
        server.serverNow += 61 * 60_000 // the engine reads time from the service
        run()
        assertThat(puts()).isEqualTo(1)
        assertThat(server.calls.count { it == "coverList" }).isEqualTo(1)
        assertThat(coverOps()).isEmpty()
    }

    @Test fun `a service without the cover routes refuses with a 404 - the run is Done and the cover stays here only`() = runTest {
        link()
        server.noCoverRoutes = true
        val p = lib.addPlaylist("Run", listOf(song("R1")))
        lib.playlists.getValue(p).cover = jpeg(6)
        assertThat(engine.configure(MirrorChange(dirs = mapOf(Kind.PLAYLISTS to Dir.BOTH), add = listOf(p)))).isEqualTo(MirrorRun.Done)
        assertThat(web.ops(me).filterIsInstance<MirrorOp.Pl>()).hasSize(1)
        assertThat(coverOps()).isEmpty()
        assertThat(lib.playlists.getValue(p).cover).isEqualTo(jpeg(6))
        assertThat(records.record!!.covers.pending).hasSize(1) // an earlier try may have landed: kept
    }

    @Test fun `no cover route failing ever fails the run - a 5xx on fetch, upload, totals and delete`() = runTest {
        link()
        val a = jpeg(1)
        webPlaylist(webCover(a))
        server.failNext("getCover", SyncResult.Error(500, SyncErrorCode.HTTP))
        assertThat(run()).isEqualTo(MirrorRun.Done)
        assertThat(localMix().value.cover).isNull() // couldn't be had: nothing written, the base stays
        assertThat(run()).isEqualTo(MirrorRun.Done)
        assertThat(localMix().value.cover).isEqualTo(a) // the next run asked again

        lib.playlists.getValue(localMix().key).cover = jpeg(2)
        server.failNext("putCover", SyncResult.Error(500, SyncErrorCode.HTTP))
        assertThat(run()).isEqualTo(MirrorRun.Done)
        assertThat(coverOps()).isEmpty() // waits for the next run
        assertThat(run()).isEqualTo(MirrorRun.Done)
        assertThat(coverOps()).hasSize(1)

        lib.playlists.getValue(localMix().key).cover = jpeg(3)
        server.failNext("deleteCover", SyncResult.Error(500, SyncErrorCode.HTTP))
        assertThat(run()).isEqualTo(MirrorRun.Done)
        assertThat(coverOps()).hasSize(2)
        assertThat(records.record!!.covers.dead).isNotEmpty() // kept for the next run
        assertThat(run()).isEqualTo(MirrorRun.Done)
        assertThat(records.record!!.covers.dead).isEmpty()
    }

    @Test fun `a cover that won't write here is the cover's problem - the run is Done, the playlist still arrives, the next run tries again`() = runTest {
        link()
        val a = jpeg(1)
        lib.failCoverWrites = 1
        webPlaylist(webCover(a))
        assertThat(run()).isEqualTo(MirrorRun.Done)
        assertThat(localMix().value.items.map { it.title }).containsExactly("One")
        assertThat(localMix().value.cover).isNull()
        assertThat(run()).isEqualTo(MirrorRun.Done)
        assertThat(localMix().value.cover).isEqualTo(a)
    }

    @Test fun `a cover that isn't the picture its record names is refused and not asked for again`() = runTest {
        link()
        val a = jpeg(1)
        val ref = webCover(a)
        webPlaylist(ref.copy(sha = shaOf(jpeg(9)))) // the record's hash is another picture's
        assertThat(run()).isEqualTo(MirrorRun.Done)
        assertThat(localMix().value.cover).isNull()
        val before = gets()
        run()
        assertThat(gets()).isEqualTo(before)
    }

    @Test fun `a cover gone from the service can't be had - the playlist keeps what it shows`() = runTest {
        link()
        val ref = webCover(jpeg(1))
        covers().remove(ref.cid)
        webPlaylist(ref)
        assertThat(run()).isEqualTo(MirrorRun.Done)
        assertThat(localMix().value.items.map { it.title }).containsExactly("One")
        assertThat(localMix().value.cover).isNull()
        assertThat(coverOps()).isEmpty()
    }

    // ------------------------------------------------------------------------------------------------ snapshots, the hold, the echo

    /** The browser writes a snapshot at the log's head: [covers] null is one from before covers. */
    private suspend fun webSnapshot(covers: List<CoverIn>?) {
        val uptoSeq = web.head
        val st = MirrorState(uptoSeq = uptoSeq, covers = covers)
        val space = server.spaces.getValue(web.spaceId)
        val key = SyncCrypto.dataKey(store.space()!!.keyFor(space.epoch)!!, web.spaceId)
        val envs = SyncCrypto.sealParts(key, web.spaceId, space.epoch, { p, n -> SyncCrypto.Place.snapshot(uptoSeq, p, n) }, MirrorWire.stateJson(st))
        for ((i, e) in envs.withIndex()) check(server.putSnapshot(browser.auth, web.spaceId, uptoSeq, i, envs.size, e) is SyncResult.Ok)
    }

    @Test fun `a snapshot without covers holds the phone's cover back for the run that read it, and no longer`() = runTest {
        link()
        web.post(MirrorOp.Joined(Kind.LIKES, 0)) // something in the log for the snapshot to stand for
        webSnapshot(null)
        val p = lib.addPlaylist("Run", listOf(song("R1")))
        lib.playlists.getValue(p).cover = jpeg(5)
        assertThat(engine.configure(MirrorChange(dirs = mapOf(Kind.PLAYLISTS to Dir.BOTH), add = listOf(p)))).isEqualTo(MirrorRun.Done)
        assertThat(coverOps()).isEmpty()
        assertThat(puts()).isEqualTo(0)
        assertThat(web.ops(me).filterIsInstance<MirrorOp.Pl>()).hasSize(1) // everything else went
        run()
        assertThat(coverOps()).hasSize(1) // the hold ended with the run
    }

    @Test fun `the phone's snapshot always carries the covers list - empty, or the records it holds`() = runTest {
        link()
        val p = lib.addPlaylist("Run", listOf(song("R1")))
        engine.configure(MirrorChange(dirs = mapOf(Kind.PLAYLISTS to Dir.BOTH), add = listOf(p)))
        server.spaces.getValue(web.spaceId).compactDue = true
        run()
        assertThat(web.snapshot()!!.covers).isEmpty()

        lib.playlists.getValue(p).cover = jpeg(2)
        run()
        server.spaces.getValue(web.spaceId).compactDue = true
        run()
        val list = web.snapshot()!!.covers!!
        assertThat(list.map { it.id }).containsExactly(web.config()!!.ids.single())
        assertThat(list.single().cover!!.sha).isEqualTo(shaOf(jpeg(2)))
    }

    @Test fun `a snapshot from before covers lacks the records the phone holds - it says them again, unchanged`() = runTest {
        link()
        val ref = webCover(jpeg(1))
        webPlaylist(ref)
        run()
        val rec = records.record!!.covers.recs.getValue(mid)
        webSnapshot(null) // a device from before covers compacted the log and dropped them
        run()
        val echo = coverOps().single()
        assertThat(echo.id).isEqualTo(mid)
        assertThat(echo.cover).isEqualTo(ref)
        assertThat(echo.at).isEqualTo(rec.at) // unchanged: an echo is a no-op for every device that holds the record
        run()
        assertThat(coverOps()).hasSize(1) // once
    }

    @Test fun `a record saved before covers catches up from the log - it reads the cover ops it passed over and sends nothing`() = runTest {
        link()
        val a = jpeg(1)
        webPlaylist(webCover(a))
        run()
        // The same record as an app from before covers saved it.
        records.record = records.record!!.also { it.covers = CoverState() }
        assertThat(run()).isEqualTo(MirrorRun.Done)
        val cv = records.record!!.covers
        assertThat(cv.recs).containsKey(mid)
        assertThat(cv.upto).isEqualTo(records.record!!.seen)
        assertThat(cv.base).containsKey(mid) // agreed: the picture here is the record's
        assertThat(coverOps()).isEmpty()
    }

    @Test fun `a catch-up cut short holds the phone's covers back and goes on with the run`() = runTest {
        link()
        webPlaylist(webCover(jpeg(1)))
        run()
        records.record = records.record!!.also { it.covers = CoverState() }
        lib.playlists.getValue(localMix().key).cover = jpeg(2) // changed here meanwhile
        server.failNext("logAfter", SyncResult.Error(500, SyncErrorCode.HTTP))
        // The pull's own read of the log is the first call that fails; the catch-up comes before it.
        assertThat(run()).isEqualTo(MirrorRun.Done)
        assertThat(coverOps()).isEmpty() // held: with no base, nothing is known of what the space holds, so the picture here stays here
        assertThat(run()).isEqualTo(MirrorRun.Done)
        // Caught up: the space's cover, which the first-sync rule prefers to the one here, is taken (it was never in the base).
        assertThat(localMix().value.cover).isEqualTo(jpeg(1))
        assertThat(coverOps()).isEmpty()
    }

    // ------------------------------------------------------------------------------------------------ what comes back from a delete

    @Test fun `a playlist the space holds a cover for keeps the record after a delete everywhere`() = runTest {
        link()
        val ref = webCover(jpeg(1))
        webPlaylist(ref)
        run()
        web.wall = server.serverNow + 120_000
        web.post(MirrorOp.Pl(mid, web.at(), null, "Mix", null))
        run()
        assertThat(lib.playlists.values.none { it.name == "Mix" }).isTrue()
        assertThat(records.record!!.covers.recs.getValue(mid).cover).isEqualTo(ref) // kept 30 days, picture and all
        assertThat(covers()).containsKey(ref.cid)
    }

    // ------------------------------------------------------------------------------------------------ review round

    @Test fun `a catch-up that keeps failing never stops a compaction or the playlist edit - covers don't hold the rest of the run`() = runTest {
        link()
        val p = lib.addPlaylist("Run", listOf(song("R1")))
        engine.configure(MirrorChange(dirs = mapOf(Kind.PLAYLISTS to Dir.BOTH), add = listOf(p)))
        val id = web.config()!!.ids.single()
        records.record = records.record!!.also { it.covers = CoverState() } // as saved before covers: nothing read yet
        server.spaces.getValue(web.spaceId).compactDue = true // a key change: only a snapshot lets a batch in
        lib.playlists.getValue(p).items = listOf(song("R1"), song("R2"))
        server.failNext("logAfter", SyncResult.Error(500, SyncErrorCode.HTTP)) // the catch-up's read fails
        assertThat(run()).isEqualTo(MirrorRun.Done)
        assertThat(server.spaces.getValue(web.spaceId).compactDue).isFalse()
        assertThat(web.snapshot()!!.covers).isNotNull() // the snapshot says covers, though it may be short: the echo repairs it
        assertThat(web.ops(me).filterIsInstance<MirrorOp.Pl>().last { it.id == id }.items!!.map { it.title }).containsExactly("R1", "R2").inOrder()
    }

    @Test fun `a photo picked while the space's cover downloads is not overwritten`() = runTest {
        link()
        webPlaylist(webCover(jpeg(1)))
        run() // agreed
        val b = jpeg(2)
        web.wall = server.serverNow + 120_000
        web.post(MirrorOp.PlCover(mid, web.at(), webCover(b)))
        val mine = jpeg(9)
        lib.beforeCoverWrite = { lib.playlists.getValue(localMix().key).cover = mine }
        assertThat(run()).isEqualTo(MirrorRun.Done)
        assertThat(localMix().value.cover).isEqualTo(mine)
        assertThat(lib.coverWrites).hasSize(1) // only the first take
        // The pick is the change here: it is what goes to the space (newer than the one it didn't overwrite).
        assertThat(coverOps().single().cover!!.sha).isEqualTo(shaOf(mine))
    }

    @Test fun `a cover answer with no picture in it is treated as gone and asked for once`() = runTest {
        link()
        val ref = webCover(jpeg(1))
        server.bareCovers += ref.cid
        webPlaylist(ref)
        assertThat(run()).isEqualTo(MirrorRun.Done)
        val before = gets()
        assertThat(run()).isEqualTo(MirrorRun.Done)
        assertThat(gets()).isEqualTo(before)
        assertThat(localMix().value.cover).isNull()
    }

    @Test fun `totals that say nothing of room are unknown - nothing is uploaded until they do`() = runTest {
        link()
        fillSpace()
        val p = lib.addPlaylist("Run", listOf(song("R1")))
        lib.playlists.getValue(p).cover = jpeg(5)
        engine.configure(MirrorChange(dirs = mapOf(Kind.PLAYLISTS to Dir.BOTH), add = listOf(p)))
        covers().clear()
        server.coverListBare = true
        clock += 61 * 60_000
        server.serverNow += 61 * 60_000
        run()
        assertThat(puts()).isEqualTo(1)
        assertThat(coverOps()).isEmpty()
        server.coverListBare = false
        clock += 61 * 60_000
        server.serverNow += 61 * 60_000
        run()
        assertThat(coverOps()).hasSize(1)
    }

    @Test fun `a deleted playlist's cover is deleted from the service once the 30 days are over, and not before`() = runTest {
        link()
        val ref = webCover(jpeg(1))
        webPlaylist(ref)
        run()
        web.wall = server.serverNow + 120_000
        web.post(MirrorOp.Pl(mid, web.at(), null, "Mix", null))
        run()
        clock += 29L * 24 * 3600_000
        server.serverNow += 29L * 24 * 3600_000
        run()
        assertThat(covers()).containsKey(ref.cid)
        clock += 2L * 24 * 3600_000
        server.serverNow += 2L * 24 * 3600_000
        run()
        assertThat(server.calls).contains("deleteCover:${ref.cid}")
        assertThat(covers()).doesNotContainKey(ref.cid)
        assertThat(records.record!!.covers.recs[mid]?.cover).isNull() // the picture is dropped from the record too
    }

    @Test fun `a playlist that comes back after a delete takes the cover the space kept`() = runTest {
        link()
        val a = jpeg(1)
        webPlaylist(webCover(a))
        run()
        web.wall = server.serverNow + 120_000
        web.post(MirrorOp.Pl(mid, web.at(), null, "Mix", null))
        run()
        assertThat(lib.playlists.values.none { it.name == "Mix" }).isTrue()
        web.wall = server.serverNow + 240_000
        web.post(MirrorOp.Pl(mid, web.at(), null, "Mix", listOf(song("One"))))
        run()
        run()
        assertThat(localMix().value.cover).isEqualTo(a)
        assertThat(coverOps()).isEmpty()
    }

    @Test fun `a lost answer - the cover that landed is read back, not uploaded again`() = runTest {
        link()
        val p = lib.addPlaylist("Run", listOf(song("R1")))
        lib.playlists.getValue(p).cover = jpeg(3)
        server.loseNextPostAnswer = true
        assertThat(engine.configure(MirrorChange(dirs = mapOf(Kind.PLAYLISTS to Dir.BOTH), add = listOf(p)))).isNotEqualTo(MirrorRun.Done)
        assertThat(coverOps()).hasSize(1) // it landed
        assertThat(run()).isEqualTo(MirrorRun.Done)
        assertThat(coverOps()).hasSize(1)
        assertThat(puts()).isEqualTo(1)
        val cv = records.record!!.covers
        assertThat(cv.pending).isEmpty()
        assertThat(cv.base).containsKey(web.config()!!.ids.single())
    }

    @Test fun `an upload that landed before its answer was lost resumes on 409 exists with the same id`() = runTest {
        link()
        val p = lib.addPlaylist("Run", listOf(song("R1")))
        engine.configure(MirrorChange(dirs = mapOf(Kind.PLAYLISTS to Dir.BOTH), add = listOf(p)))
        val id = web.config()!!.ids.single()
        val own = jpeg(3)
        lib.playlists.getValue(p).cover = own
        val cid = SyncCrypto.mintCoverId()
        val k = SyncCrypto.randomBytes(32)
        val size = MirrorCovers.jpegSize(own)!!
        val ref = CoverRef(cid, Base64Url.encode(k), shaOf(own), size.w, size.h)
        covers()[cid] = SyncCrypto.sealCover(k, web.spaceId, cid, own) to ++server.serverNow // the earlier try, under another nonce
        records.record = records.record!!.also { it.covers.pending = mapOf(id to ref) }
        assertThat(run()).isEqualTo(MirrorRun.Done)
        assertThat(coverOps().single().cover).isEqualTo(ref)
        assertThat(covers().keys).containsExactly(cid)
        assertThat(puts()).isEqualTo(1) // the one answered 409
        assertThat(records.record!!.covers.pending).isEmpty()
    }

    @Test fun `two covers written at the same moment - the greater id wins here, and the other is deleted from the service`() = runTest {
        link()
        webPlaylist()
        run()
        val a = webCover(jpeg(1))
        val b = webCover(jpeg(2))
        web.wall = server.serverNow + 120_000
        val at = web.at()
        web.post(MirrorOp.PlCover(mid, at, a), MirrorOp.PlCover(mid, at, b))
        run()
        val (win, loser) = if (a.cid > b.cid) a to b else b to a
        assertThat(records.record!!.covers.recs.getValue(mid).cover!!.cid).isEqualTo(win.cid)
        assertThat(localMix().value.cover).isEqualTo(if (win == a) jpeg(1) else jpeg(2))
        assertThat(covers().keys).containsExactly(win.cid)
        assertThat(loser.cid).isNotEqualTo(win.cid)
    }
}
