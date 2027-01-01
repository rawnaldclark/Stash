package com.stash.core.data.weblink.account

import com.google.common.truth.Truth.assertThat
import com.stash.core.data.weblink.FakeSyncServer
import com.stash.core.data.weblink.InMemoryWebLinkStore
import com.stash.core.data.weblink.SyncCrypto
import com.stash.core.data.weblink.WebLinkRepository
import com.stash.core.data.weblink.mirror.FakeMirrorLibrary
import com.stash.core.data.weblink.mirror.FirstMergeChoice
import com.stash.core.data.weblink.mirror.InMemoryMirrorStore
import com.stash.core.data.weblink.mirror.MirrorEngine
import com.stash.core.data.weblink.mirror.MirrorOp
import com.stash.core.data.weblink.mirror.MirrorRun
import com.stash.core.data.weblink.mirror.MirrorWire
import com.stash.core.data.weblink.mirror.song
import kotlinx.coroutines.test.runTest
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * "Include likes from Spotify and YouTube" (on by default): on, an account carries the likes that come only from a service's
 * Liked Songs list; off, only the songs liked in Stash. Turning it off takes back only what this phone put there (never a like
 * another device wrote), a big batch is held, and turning it on again sends them again. Nothing of the phone's own library moves.
 */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [33])
class AccountLikesOwnOnlyTest {
    private val server = FakeSyncServer()
    private var clock = 3_000_000L
    private val quick = Argon2id { pw, salt, m, t, p, n -> SyncCrypto.sha256(pw + salt + "$m|$t|$p".toByteArray()).copyOf(n) }

    private class MemoryAccountStore : AccountStore {
        var saved: LocalAccount? = null
        override suspend fun load(): LocalAccount? = saved
        override suspend fun save(account: LocalAccount) { saved = account }
        override suspend fun clear() { saved = null }
    }

    private inner class Phone(val model: String) {
        val store = InMemoryWebLinkStore()
        val keeper = AccountKeeper(MemoryAccountStore(), store)
        val repo = WebLinkRepository(server, store, keeper)
        val lib = FakeMirrorLibrary()
        val records = InMemoryMirrorStore()
        /** The switch on this phone. */
        var include = true

        /** The switch cannot be read (a failing preference file). */
        var readFails = false

        /** The switch flips to this right after the engine's first read of it. */
        var flipAfterRead: Boolean? = null
        private var minted = 0
        val engine = MirrorEngine(
            server, store, repo, records, lib, { clock }, { "m_${model.filter { it.isLetterOrDigit() }}%05d".format(++minted).padEnd(18, '0').take(18) },
            includeExternalLikes = {
                if (readFails) {
                    null
                } else {
                    include.also { flipAfterRead?.let { f -> include = f; flipAfterRead = null } }
                }
            },
        )
        val accounts = AccountRepository(server, store, repo, keeper, quick, engine, { model })
        val me: String get() = store.id!!.deviceId

        suspend fun sync(): MirrorRun = engine.sync().also { clock += 1_000 }

        /** Every like op this phone wrote that is still in the log, in order: title to on. */
        suspend fun sentLikes(): List<Pair<String, Boolean>> = sentOps().map { it.s.title to it.on }

        /** Every like op this phone wrote that is still in the log, in order. */
        suspend fun sentOps(): List<MirrorOp.Like> {
            val sp = store.space()!!
            return server.spaces.getValue(sp.spaceId).log.filter { it.device == me }.flatMap {
                val k = SyncCrypto.dataKey(sp.keyFor(it.env.e)!!, sp.spaceId)
                MirrorWire.readOps(SyncCrypto.open(k, sp.spaceId, SyncCrypto.Place.LOG, it.env)).ops
            }.filterIsInstance<MirrorOp.Like>()
        }
    }

    private val a = Phone("Pixel 5")
    private val b = Phone("Pixel 6")

    private suspend fun aCreates() = assertThat(a.accounts.create(NAME, PASSWORD, false)).isEqualTo(AccountResult.Ok)

    private suspend fun bSignsIn() {
        assertThat(b.accounts.signIn(NAME, PASSWORD, byCode = false)).isEqualTo(AccountResult.Ok)
        b.accounts.firstSync()
    }

    @Test fun `on - Stash likes and imported likes both go to the account, as always`() = runTest {
        a.lib.like(song("Own"))
        a.lib.like(song("Imported"), external = true)
        aCreates()
        a.sync()
        assertThat(a.sentLikes()).containsExactly("Own" to true, "Imported" to true)
    }

    @Test fun `off from the start - only the songs liked in Stash are sent`() = runTest {
        a.include = false
        a.lib.like(song("Own"))
        a.lib.like(song("Imported"), external = true)
        aCreates()
        a.sync()
        assertThat(a.sentLikes()).containsExactly("Own" to true)
    }

    @Test fun `off after they were sent - this phone's imported likes are unliked in the account, its library is untouched`() = runTest {
        a.lib.like(song("Own"))
        a.lib.like(song("Imported"), external = true)
        aCreates()
        a.sync()
        a.include = false
        a.sync()
        assertThat(a.sentLikes()).containsExactly("Imported" to true, "Own" to true, "Imported" to false).inOrder()
        // Nothing here changed: the heart state and the service's list stay.
        assertThat(a.lib.liked.map { it.s.title to it.external }).containsExactly("Imported" to true, "Own" to false)
        assertThat(a.lib.sentOn).isEmpty()
        // Another device of the account sees only the Stash like.
        bSignsIn()
        assertThat(b.lib.likedTitles()).containsExactly("Own")
        // And nothing is sent again by later runs.
        a.sync()
        assertThat(a.sentLikes().count { it.first == "Imported" }).isEqualTo(2)
    }

    @Test fun `off leaves alone a like another device wrote`() = runTest {
        b.lib.like(song("Shared"))
        b.lib.like(song("Mine B"))
        assertThat(b.accounts.create(NAME, PASSWORD, false)).isEqualTo(AccountResult.Ok)
        b.sync()
        // This phone also holds Shared through Spotify, and one more only there.
        a.lib.like(song("Shared"), external = true)
        a.lib.like(song("Only A"), external = true)
        assertThat(a.accounts.signIn(NAME, PASSWORD, byCode = false)).isEqualTo(AccountResult.Ok)
        a.accounts.firstSync()
        a.engine.answer(FirstMergeChoice.COMBINE, a.engine.status.value.question)
        a.sync()
        // Shared is a heart in the account (sync-v1 §7.1): it is one here too, and this phone adds that it is also on Spotify here.
        assertThat(a.lib.originsOf("Shared")).containsExactly("stash", "spotify").inOrder()
        assertThat(a.sentOps().map { Triple(it.s.title, it.on, it.likedOn) })
            .containsExactly(Triple("Only A", true, listOf("spotify")), Triple("Shared", true, listOf("stash", "spotify")))

        a.include = false
        a.sync()
        a.sync()
        // Only the Spotify-only like is taken back; Shared stays liked, only no longer saying Spotify.
        assertThat(a.sentOps().drop(2).map { Triple(it.s.title, it.on, it.likedOn) })
            .containsExactly(Triple("Shared", true, listOf("stash")), Triple("Only A", false, null))
        assertThat(a.sentLikes()).doesNotContain("Shared" to false)
        b.sync()
        assertThat(b.lib.likedTitles()).containsExactly("Shared", "Mine B")
    }

    @Test fun `back on - the imported likes this phone took back are sent again, others stay as they were`() = runTest {
        a.lib.like(song("Own"))
        a.lib.like(song("Imported"), external = true)
        aCreates()
        a.sync()
        a.include = false
        a.sync()
        a.include = true
        a.sync()
        assertThat(a.sentLikes()).containsExactly("Imported" to true, "Own" to true, "Imported" to false, "Imported" to true).inOrder()
        a.sync()
        assertThat(a.sentLikes()).hasSize(4)
    }

    @Test fun `an unlike made elsewhere before it goes back on is not undone by this phone`() = runTest {
        // The guard that stops a mirrored unlike from being sent back stays for every like this phone did not take back itself.
        a.lib.like(song("Own"))
        a.lib.like(song("Imported"), external = true)
        aCreates()
        a.sync()
        assertThat(bSignsInThenUnlikes("Imported")).isTrue()
        a.sync()
        a.include = false
        a.sync()
        a.include = true
        a.sync()
        assertThat(a.sentLikes().count { it.first == "Imported" && it.second }).isEqualTo(1)
    }

    /**
     * The other phone, which holds [title] on its own Spotify Liked Songs list too, signs in, then the song leaves that list there:
     * it unlikes it in the account (a like only on Spotify there is never a heart, so a list is the only place it can go from).
     */
    private suspend fun bSignsInThenUnlikes(title: String): Boolean {
        b.lib.like(song(title), external = true)
        bSignsIn()
        b.lib.unlike(song(title))
        b.sync()
        return !b.lib.likedTitles().contains(title) && b.sentLikes().contains(title to false)
    }

    @Test fun `a big batch is held at the existing threshold, with its own count, and goes only when confirmed`() = runTest {
        repeat(MirrorEngine.MASS_REMOVALS) { a.lib.like(song("S$it"), external = true) }
        a.lib.like(song("Own"))
        aCreates()
        a.sync()
        a.include = false
        a.sync()
        val s = a.engine.status.value
        assertThat(s.heldRemovals).isEqualTo(MirrorEngine.MASS_REMOVALS)
        assertThat(s.heldExternalRemovals).isEqualTo(MirrorEngine.MASS_REMOVALS)
        assertThat(a.sentLikes().none { !it.second }).isTrue()
        a.engine.releaseRemovals(send = true)
        assertThat(a.sentLikes().count { !it.second }).isEqualTo(MirrorEngine.MASS_REMOVALS)
        assertThat(a.engine.status.value.heldRemovals).isEqualTo(0)
        assertThat(a.lib.liked).hasSize(MirrorEngine.MASS_REMOVALS + 1) // the library never changed
    }

    @Test fun `just under the threshold is sent without a hold`() = runTest {
        repeat(MirrorEngine.MASS_REMOVALS - 1) { a.lib.like(song("S$it"), external = true) }
        repeat(900) { a.lib.like(song("Own $it")) }
        aCreates()
        a.sync()
        a.include = false
        a.sync()
        assertThat(a.engine.status.value.heldRemovals).isEqualTo(0)
        assertThat(a.sentLikes().count { !it.second }).isEqualTo(MirrorEngine.MASS_REMOVALS - 1)
    }

    @Test fun `keeping the held likes leaves them in the account and in the library, and the hold does not come back`() = runTest {
        repeat(MirrorEngine.MASS_REMOVALS) { a.lib.like(song("S$it"), external = true) }
        aCreates()
        a.sync()
        a.include = false
        a.sync()
        assertThat(a.engine.status.value.heldRemovals).isEqualTo(MirrorEngine.MASS_REMOVALS)
        a.engine.releaseRemovals(send = false)
        a.sync()
        assertThat(a.engine.status.value.heldRemovals).isEqualTo(0)
        assertThat(a.sentLikes().none { !it.second }).isTrue()
        // They are still external here: keeping never made a heart of them.
        assertThat(a.lib.liked.all { it.external }).isTrue()
    }

    @Test fun `the sign-in question does not count imported likes while it is off`() = runTest {
        b.lib.like(song("Z"))
        assertThat(b.accounts.create(NAME, PASSWORD, false)).isEqualTo(AccountResult.Ok)
        b.sync()
        a.include = false
        a.lib.like(song("Own"))
        a.lib.like(song("I1"), external = true)
        a.lib.like(song("I2"), external = true)
        assertThat(a.accounts.signIn(NAME, PASSWORD, byCode = false)).isEqualTo(AccountResult.Ok)
        a.accounts.firstSync()
        assertThat(a.engine.status.value.question!!.here).isEqualTo(1)
    }

    @Test fun `a song liked then unliked elsewhere after it was taken back is never sent again, off or after back on`() = runTest {
        a.lib.like(song("Own"))
        a.lib.like(song("Imported"), external = true)
        a.lib.like(song("Second"), external = true)
        aCreates()
        a.sync()
        a.include = false
        a.sync()
        bSignsIn()
        // The other phone likes Imported, then unlikes it; Second is liked and unliked there while this phone is still off.
        b.lib.like(song("Imported"))
        b.lib.like(song("Second"))
        b.sync()
        a.sync()
        b.lib.unlike(song("Second"))
        b.sync()
        a.sync()
        a.include = true
        a.sync()
        b.lib.unlike(song("Imported"))
        b.sync()
        a.sync()
        a.sync()
        // Imported goes again once, back on, only to say it is now a heart here and on Spotify (the other phone's heart taken
        // here); never as the Spotify-only like this phone took back.
        assertThat(a.sentOps().filter { it.s.title == "Imported" }.map { it.on to it.likedOn })
            .containsExactly(true to listOf("spotify"), false to null, true to listOf("stash", "spotify")).inOrder()
        assertThat(a.sentLikes().count { it.first == "Second" && it.second }).isEqualTo(1)
        b.sync()
        assertThat(b.lib.likedTitles()).containsExactly("Own")
    }

    @Test fun `signing in with it off never turns a Spotify-only like into a Stash heart on the strength of an unknown record`() = runTest {
        // The other phone is on an app from before origins: its record of Imported says nothing about where it was made.
        b.lib.unknownOrigins = true
        b.lib.like(song("Imported"))
        b.lib.like(song("Z"))
        assertThat(b.accounts.create(NAME, PASSWORD, false)).isEqualTo(AccountResult.Ok)
        b.sync()
        a.include = false
        a.lib.like(song("Own"))
        a.lib.like(song("Imported"), external = true)
        assertThat(a.accounts.signIn(NAME, PASSWORD, byCode = false)).isEqualTo(AccountResult.Ok)
        a.accounts.firstSync()
        a.engine.answer(FirstMergeChoice.COMBINE, a.engine.status.value.question)
        a.sync()
        assertThat(a.lib.liked.single { it.s.title == "Imported" }.external).isTrue()
        assertThat(a.lib.likedTitles()).containsExactly("Own", "Imported", "Z")
        // Its record is the other phone's: this phone sends nothing about it.
        assertThat(a.sentLikes().map { it.first }).doesNotContain("Imported")
    }

    @Test fun `signing in with it off, a heart made on another phone is a heart here too, and nothing is sent about it`() = runTest {
        b.lib.like(song("Imported")) // a Stash like there, saying so (sync-v1 §7.1)
        assertThat(b.accounts.create(NAME, PASSWORD, false)).isEqualTo(AccountResult.Ok)
        b.sync()
        a.include = false
        a.lib.like(song("Own"))
        a.lib.like(song("Imported"), external = true)
        assertThat(a.accounts.signIn(NAME, PASSWORD, byCode = false)).isEqualTo(AccountResult.Ok)
        a.accounts.firstSync()
        a.engine.status.value.question?.let { a.engine.answer(FirstMergeChoice.COMBINE, it) }
        a.sync()
        assertThat(a.lib.originsOf("Imported")).containsExactly("stash", "spotify").inOrder()
        // With the switch off the services are left out: the heart is already the account's, so nothing goes about it.
        assertThat(a.sentLikes().map { it.first }).doesNotContain("Imported")
    }

    @Test fun `off, or not readable, at the sign-in - what another phone likes on Spotify stays in the account, here or not`() = runTest {
        a.lib.like(song("Here too"), external = true)
        a.lib.like(song("Not here"), external = true)
        aCreates()
        a.sync()
        for (readable in listOf(true, false)) {
            val phone = Phone(if (readable) "Pixel 7" else "Pixel 8")
            phone.include = false
            phone.readFails = !readable
            phone.lib.like(song("Here too"), external = true)
            assertThat(phone.accounts.signIn(NAME, PASSWORD, byCode = false)).isEqualTo(AccountResult.Ok)
            phone.accounts.firstSync()
            assertThat(phone.sentLikes()).isEmpty()
            // Read again, then switched on: neither makes an unlike of the song that never was here.
            phone.readFails = false
            phone.sync()
            phone.include = true
            phone.sync()
            assertThat(phone.sentLikes()).isEmpty()
        }
        a.sync()
        assertThat(a.records.record!!.view.likes.filter { it.on }.map { it.s.title }).containsExactly("Here too", "Not here")
    }

    @Test fun `origins - off sends a Stash like also on Spotify as stash alone, and on again names Spotify again`() = runTest {
        a.lib.likeOn(song("Both"), "stash", "spotify")
        a.lib.like(song("Imported"), external = true)
        aCreates()
        a.sync()
        a.include = false
        a.sync()
        a.include = true
        a.sync()
        a.sync()
        assertThat(a.sentOps().map { Triple(it.s.title, it.on, it.likedOn) }).containsExactly(
            Triple("Imported", true, listOf("spotify")),
            Triple("Both", true, listOf("stash", "spotify")),
            Triple("Both", true, listOf("stash")),
            Triple("Imported", false, null),
            Triple("Imported", true, listOf("spotify")),
            Triple("Both", true, listOf("stash", "spotify")),
        ).inOrder()
        // The other phone of the account sees the heart and where else it is liked; never the withdrawn one as a heart.
        bSignsIn()
        assertThat(b.lib.likedTitles()).containsExactly("Both")
    }

    @Test fun `a second phone with it on does not send back what the first took out`() = runTest {
        a.lib.like(song("Own"))
        a.lib.like(song("Imported"), external = true)
        aCreates()
        a.sync()
        a.include = false
        a.sync()
        b.lib.like(song("Imported"), external = true)
        assertThat(b.accounts.signIn(NAME, PASSWORD, byCode = false)).isEqualTo(AccountResult.Ok)
        b.accounts.firstSync()
        b.engine.status.value.question?.let { b.engine.answer(FirstMergeChoice.COMBINE, it) }
        repeat(3) { b.sync(); a.sync() }
        assertThat(b.sentLikes().filter { it.first == "Imported" }).isEmpty()
        assertThat(a.sentLikes().count { it.first == "Imported" }).isEqualTo(2)
        val before = a.sentLikes().size to b.sentLikes().size
        repeat(2) { b.sync(); a.sync() }
        assertThat(a.sentLikes().size to b.sentLikes().size).isEqualTo(before)
    }

    @Test fun `a switch that cannot be read sends no like that run, and nothing is lost`() = runTest {
        a.lib.like(song("Own"))
        a.lib.like(song("Imported"), external = true)
        aCreates()
        a.sync()
        a.include = false
        a.sync()
        a.readFails = true
        a.lib.like(song("New"))
        a.sync()
        assertThat(a.sentLikes().map { it.first }).doesNotContain("New")
        a.readFails = false
        a.include = true
        a.sync()
        // Read again: New goes, and the like taken back earlier is sent again.
        assertThat(a.sentLikes().map { it.first to it.second }).containsAtLeast("New" to true, "Imported" to true)
    }

    @Test fun `a switch flipped during a run is read once, so the unlike is recorded and back on sends it again`() = runTest {
        a.lib.like(song("Own"))
        a.lib.like(song("Imported"), external = true)
        aCreates()
        a.sync()
        a.include = false
        a.flipAfterRead = true // the run reads off, then the switch is turned on
        a.sync()
        a.sync()
        assertThat(a.sentLikes()).containsExactly("Imported" to true, "Own" to true, "Imported" to false, "Imported" to true).inOrder()
    }

    private companion object {
        const val NAME = "listener_one"
        const val PASSWORD = "correct horse battery staple"
    }
}
