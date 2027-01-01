package com.stash.core.data.weblink.account

import com.google.common.truth.Truth.assertThat
import com.stash.core.data.weblink.Base64Url
import com.stash.core.data.weblink.DeviceAuth
import com.stash.core.data.weblink.DeviceTrust
import com.stash.core.data.weblink.FakeBrowser
import com.stash.core.data.weblink.FakeSyncServer
import com.stash.core.data.weblink.InMemoryWebLinkStore
import com.stash.core.data.weblink.PairingSession
import com.stash.core.data.weblink.PairingState
import com.stash.core.data.weblink.SyncApi
import com.stash.core.data.weblink.SyncCrypto
import com.stash.core.data.weblink.SyncErrorCode
import com.stash.core.data.weblink.SyncResult
import com.stash.core.data.weblink.WebLinkCopy
import com.stash.core.data.weblink.WebLinkRepository
import com.stash.core.data.weblink.WebLinkResult
import com.stash.core.data.weblink.WebLinkStatus
import com.stash.core.data.weblink.mirror.Dir
import com.stash.core.data.weblink.mirror.FakeMirrorLibrary
import com.stash.core.data.weblink.mirror.FirstMergeChoice
import com.stash.core.data.weblink.mirror.InMemoryMirrorStore
import com.stash.core.data.weblink.mirror.Kind
import com.stash.core.data.weblink.mirror.MirrorChange
import com.stash.core.data.weblink.mirror.MirrorEngine
import com.stash.core.data.weblink.mirror.MirrorOp
import com.stash.core.data.weblink.mirror.MirrorRun
import com.stash.core.data.weblink.mirror.MirrorWire
import com.stash.core.data.weblink.mirror.song
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Stash accounts on the phone against [FakeSyncServer] (which keeps the Worker's account rules): several phones, each with
 * only what a real one holds, sharing one server. Create (a new space, or the linked one), sign in with the password and
 * with the recovery code, the join, the first merge, a new password, a new recovery code, sign out everywhere, sign out of
 * this phone, delete, and the account's key in every rotation.
 */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [33])
class AccountRepositoryTest {
    private val server = FakeSyncServer()
    private var clock = 3_000_000L

    /** Argon2id's stand-in: quick, and still another answer for another password, salt or parameter. The real one is [AccountCryptoTest]'s. */
    private val quick = Argon2id { pw, salt, m, t, p, n -> SyncCrypto.sha256(pw + salt + "$m|$t|$p".toByteArray()).copyOf(n) }

    private class MemoryAccountStore : AccountStore {
        var saved: LocalAccount? = null

        /** That many more reads fail as a Keystore hiccup does ([AccountStoreUnavailable]). */
        var failLoads = 0

        /** A write suspends (as a real file's does): a cancelled caller is stopped right there unless the write can't be cut. */
        var yieldOnSave = false
        override suspend fun load(): LocalAccount? {
            if (failLoads > 0) {
                failLoads--
                throw AccountStoreUnavailable(java.security.KeyStoreException("busy"))
            }
            return saved
        }
        override suspend fun save(account: LocalAccount) {
            if (yieldOnSave) kotlinx.coroutines.yield()
            saved = account
        }
        override suspend fun clear() { saved = null }
    }

    /** One phone: its own link state, account state, library and mirror; the server is shared. */
    private inner class Phone(val model: String) {
        val store = InMemoryWebLinkStore()
        val file = MemoryAccountStore()
        val keeper = AccountKeeper(file, store)
        val repo = WebLinkRepository(server, store, keeper)
        val lib = FakeMirrorLibrary()
        val records = InMemoryMirrorStore()
        private var minted = 0
        val engine = MirrorEngine(server, store, repo, records, lib, { clock }, { "m_${model.filter { it.isLetterOrDigit() }}%05d".format(++minted).padEnd(18, '0').take(18) })
        val accounts = AccountRepository(server, store, repo, keeper, quick, engine, { model })
        val session = PairingSession(server, store, repo, phoneName = { model }, now = { clock }, sleep = { clock += it })

        val me: String get() = store.id!!.deviceId
        val state get() = accounts.state.value
        val signedIn get() = state as AccountState.SignedIn
        fun linked() = repo.status.value as WebLinkStatus.Linked

        /** The app started again: the same files, nothing held in memory. */
        fun restarted(): AccountRepository {
            val k = AccountKeeper(file, store)
            return AccountRepository(server, store, WebLinkRepository(server, store, k), k, quick, null, { model })
        }
        suspend fun sync(): MirrorRun = engine.sync().also { clock += 1_000 }

        /** The ops this phone wrote that are still in the log (after the last snapshot), opened with its keys. */
        suspend fun sentOps(): List<MirrorOp> {
            val sp = store.space()!!
            return server.spaces.getValue(sp.spaceId).log.filter { it.device == me }.flatMap {
                val k = SyncCrypto.dataKey(sp.keyFor(it.env.e)!!, sp.spaceId)
                MirrorWire.readOps(SyncCrypto.open(k, sp.spaceId, SyncCrypto.Place.LOG, it.env)).ops
            }
        }

        suspend fun link(name: String = "Chrome on Windows"): FakeBrowser {
            val b = FakeBrowser(server, name = name)
            val link = b.openCode()
            server.onAnswered = { slot ->
                b.readAnswer(slot)
                b.reply()
            }
            session.open(link)
            assertThat(session.confirm()).isEqualTo(PairingState.Linked(name, b.deviceId))
            repo.refresh()
            return b
        }
    }

    private val a = Phone("Pixel 5")
    private val b = Phone("Pixel 6")

    private val ok = AccountResult.Ok
    private fun failed(p: AccountProblem) = AccountResult.Failed(p)

    private suspend fun aCreates(name: String = NAME, password: String = PASSWORD, sharing: Boolean = false) {
        assertThat(a.accounts.create(name, password, sharing)).isEqualTo(ok)
    }

    // ------------------------------------------------------------------------------------------------ create

    @Test fun `a phone alone makes an account - a new space with itself in it, the key sealed to the account`() = runTest {
        a.accounts.load()
        assertThat(a.state).isEqualTo(AccountState.SignedOut(linked = false))
        aCreates()

        val sp = a.store.space()!!
        val space = server.spaces.getValue(sp.spaceId)
        assertThat(space.account).isEqualTo(NAME)
        assertThat(space.devices.keys).containsExactly(a.me)
        assertThat(space.devices.getValue(a.me).type).isEqualTo("phone")
        assertThat(sp.epoch).isEqualTo(1)
        // The account's envelope opens with the account's key to this phone's space key, and its proof verifies.
        val key = a.file.saved!!.key()
        val opened = AccountCrypto.openSpaceKey(space.envelopes.getValue(FakeSyncServer.ACCT to 1), sp.spaceId, key)
        assertThat(opened.k).isEqualTo(sp.k)
        assertThat(opened.members).containsExactly(a.me)
        // What the server got is a proof and sealed keys, never the password or the private key.
        val body = server.lastCreate!!
        assertThat(body.pub).isEqualTo(Base64Url.encode(key.pub))
        // The listening choice travels with the sign-up, with the wording's version; no recovery code yet.
        assertThat(body.record).isEqualTo(RecordChoice(false, AccountRepository.RECORD_WORDING))
        assertThat(body.recAuth).isNull()
        assertThat(body.kdf.m to body.kdf.t).isEqualTo(65536 to 3)
        assertThat(body.toString()).doesNotContain(PASSWORD)
        // Signed in, with the recovery code's step still owed; the device list shows this phone.
        assertThat(a.state).isEqualTo(AccountState.SignedIn(NAME, false, false, a.signedIn.expiresAt, false, false, LocalAccount.SETUP_RECOVERY))
        assertThat(a.signedIn.expiresAt).isGreaterThan(0L)
        assertThat(a.linked().account).isEqualTo(NAME)
        assertThat(a.linked().devices.map { it.name }).containsExactly("Pixel 5")
    }

    @Test fun `the listening choice is made with the account, the recovery code is the sign-up's next step`() = runTest {
        aCreates()
        val record = server.accounts.getValue(NAME).record!!
        assertThat(record.on).isFalse()
        assertThat(record.wording).isEqualTo(AccountRepository.RECORD_WORDING)
        assertThat(a.signedIn.sharing).isFalse()
        assertThat(a.signedIn.setup).isEqualTo(LocalAccount.SETUP_RECOVERY)

        val code = AccountCrypto.newRecoveryCode()
        assertThat(a.accounts.saveRecoveryCode(code)).isEqualTo(ok)
        assertThat(a.signedIn.hasRecoveryCode).isTrue()
        assertThat(a.signedIn.setup).isNull()
        // The recovery vault opens with the code and the account's salt, to the same key.
        val acc = server.accounts.getValue(NAME)
        val rec = AccountCrypto.deriveRecovery(AccountCrypto.recoveryText(code).lowercase(), acc.kdf.salt)
        assertThat(AccountCrypto.proofHash(rec.recAuth)).isEqualTo(acc.recHash)
        val pkcs8 = AccountCrypto.openVault(rec.recWrap, acc.vaultRc!!, NAME, AccountCrypto.VAULT_RECOVERY)
        assertThat(Base64Url.encode(AccountCrypto.accountKeyFromPkcs8(pkcs8).pub)).isEqualTo(acc.pub)

        // The switch on the account page is the same call.
        assertThat(a.accounts.setSharing(true)).isEqualTo(ok)
        assertThat(a.signedIn.sharing).isTrue()
        assertThat(a.signedIn.setup).isNull()
    }

    @Test fun `skipping the recovery code ends the sign-up with none`() = runTest {
        aCreates()
        a.accounts.setSharing(true)
        a.accounts.skipRecoveryCode()
        assertThat(a.signedIn.setup).isNull()
        assertThat(a.signedIn.hasRecoveryCode).isFalse()
        assertThat(server.accounts.getValue(NAME).recHash).isNull()
    }

    @Test fun `a taken name - nothing is left behind on the phone`() = runTest {
        aCreates()
        assertThat(b.accounts.create(NAME, "another long password", false)).isEqualTo(failed(AccountProblem.Taken))
        assertThat(b.state).isEqualTo(AccountState.SignedOut(linked = false))
        assertThat(b.store.id).isNull()
        assertThat(server.spaces).hasSize(1)
        // A reserved name answers the same.
        assertThat(b.accounts.create("admin", "another long password", false)).isEqualTo(failed(AccountProblem.Taken))
        // And b can go on with another name.
        assertThat(b.accounts.create("listener_two", "another long password", false)).isEqualTo(ok)
    }

    @Test fun `a name or a password the rules refuse never reaches the server`() = runTest {
        for ((name, pw) in listOf("ab" to PASSWORD, "Listener" to PASSWORD, NAME to "short", NAME to NAME, NAME to "1234567890")) {
            assertThat(a.accounts.create(name, pw, true)).isEqualTo(failed(AccountProblem.NotAllowed))
        }
        assertThat(server.calls).isEmpty()
    }

    @Test fun `a sign-up whose answer was lost is sent again as it was, and answered as the first time`() = runTest {
        server.failAfterNext("account-create", SyncResult.Error(503, SyncErrorCode.UNAVAILABLE))
        assertThat(a.accounts.create(NAME, PASSWORD, false)).isEqualTo(failed(AccountProblem.Offline))
        assertThat(server.accounts).containsKey(NAME) // it was made; the phone doesn't know
        assertThat(a.state).isEqualTo(AccountState.SignedOut(linked = false))
        val first = server.lastCreate
        aCreates()
        assertThat(server.lastCreate).isEqualTo(first)
        assertThat(server.spaces).hasSize(1)
        assertThat(a.signedIn.name).isEqualTo(NAME)
        assertThat(a.store.space()!!.spaceId).isEqualTo(server.accounts.getValue(NAME).spaceId)
    }

    @Test fun `a linked phone turns its space into the account's - nothing moves, the browser stays`() = runTest {
        val chrome = a.link()
        val before = a.store.space()!!
        aCreates()
        val after = a.store.space()!!
        assertThat(after.spaceId).isEqualTo(before.spaceId)
        assertThat(after.epoch).isEqualTo(before.epoch)
        assertThat(server.spaces).hasSize(1)
        val space = server.spaces.getValue(before.spaceId)
        assertThat(space.account).isEqualTo(NAME)
        assertThat(space.devices.keys).containsExactly(a.me, chrome.deviceId)
        assertThat(server.lastCreate!!.space.id).isEqualTo(before.spaceId)
        assertThat(server.lastCreate!!.space.create).isNull()
        // The account's envelope names both devices that hold the key.
        val opened = AccountCrypto.openSpaceKey(space.envelopes.getValue(FakeSyncServer.ACCT to after.epoch), after.spaceId, a.file.saved!!.key())
        assertThat(opened.members).containsExactly(a.me, chrome.deviceId)
        assertThat(a.linked().devices.map { it.name }).containsExactly("Pixel 5", "Chrome on Windows").inOrder()
        // A second account on the same space is refused before any call that could make one.
        a.keeper.forget()
        assertThat(a.accounts.create("listener_two", PASSWORD, false)).isEqualTo(failed(AccountProblem.HasAccount))
    }

    // ------------------------------------------------------------------------------------------------ sign in

    @Test fun `another phone signs in with the name and the password - it joins with its ticket and its own label`() = runTest {
        aCreates()
        assertThat(b.accounts.signIn(NAME, PASSWORD, byCode = false)).isEqualTo(ok)

        val sp = a.store.space()!!
        assertThat(b.store.space()!!.spaceId).isEqualTo(sp.spaceId)
        assertThat(b.store.space()!!.k).isEqualTo(sp.k)
        assertThat(server.spaces.getValue(sp.spaceId).devices.keys).containsExactly(a.me, b.me)
        assertThat(b.state).isEqualTo(AccountState.SignedIn(NAME, false, false, b.signedIn.expiresAt, false, false, null))
        assertThat(b.file.saved!!.keyEpoch).isEqualTo(1)
        // Each sees the other, verified from the label the other sealed itself.
        a.repo.refresh()
        assertThat(a.linked().devices.map { it.name to it.trust }).containsExactly("Pixel 5" to DeviceTrust.VERIFIED, "Pixel 6" to DeviceTrust.VERIFIED)
        assertThat(b.linked().devices.map { it.name }).containsExactly("Pixel 6", "Pixel 5")
        // The ticket worked once.
        val again = server.joinByTicket(com.stash.core.data.weblink.DeviceAuth(b.me, b.store.id!!.token), sp.spaceId, TicketJoinBody(server.lastTicket!!, server.spaces.getValue(sp.spaceId).devices.getValue(b.me).labelCt!!))
        assertThat((again as SyncResult.Error).code).isEqualTo(SyncErrorCode.DENIED)
    }

    @Test fun `a wrong password and a name nobody has are refused alike, and five wrong tries mean a wait`() = runTest {
        aCreates()
        assertThat(b.accounts.signIn(NAME, "not the password!", byCode = false)).isEqualTo(failed(AccountProblem.Denied))
        assertThat(b.accounts.signIn("nobody_here", PASSWORD, byCode = false)).isEqualTo(failed(AccountProblem.Denied))
        assertThat(b.state).isEqualTo(AccountState.SignedOut(linked = false))
        assertThat(b.store.id).isNull() // the identity made for the try is gone
        repeat(4) { b.accounts.signIn(NAME, "not the password!", byCode = false) }
        // Being right doesn't skip the wait.
        assertThat(b.accounts.signIn(NAME, PASSWORD, byCode = false)).isEqualTo(failed(AccountProblem.Wait(60)))
        assertThat(server.spaces.getValue(a.store.space()!!.spaceId).devices.keys).containsExactly(a.me)
    }

    @Test fun `signing in with the recovery code requires a new password, and the old one stops working`() = runTest {
        aCreates()
        val code = AccountCrypto.newRecoveryCode()
        a.accounts.saveRecoveryCode(code)
        assertThat(b.accounts.signIn(NAME, "not-a-code", byCode = true)).isEqualTo(failed(AccountProblem.NotACode))
        assertThat(b.accounts.signIn(NAME, AccountCrypto.recoveryText(AccountCrypto.newRecoveryCode()), byCode = true)).isEqualTo(failed(AccountProblem.Denied))
        // As its owner wrote it down: lower case, with dashes.
        assertThat(b.accounts.signIn(NAME, AccountCrypto.recoveryText(code).lowercase(), byCode = true)).isEqualTo(ok)
        assertThat(b.signedIn.mustSetPassword).isTrue()
        assertThat(b.signedIn.hasRecoveryCode).isTrue()

        val saltBefore = server.accounts.getValue(NAME).kdf.salt
        assertThat(b.accounts.setPassword(NEW_PASSWORD)).isEqualTo(ok)
        assertThat(b.signedIn.mustSetPassword).isFalse()
        assertThat(b.signedIn.passwordChangedElsewhere).isFalse()
        // The salt stays (the recovery code is derived with it), so the code still opens the account.
        assertThat(server.accounts.getValue(NAME).kdf.salt).isEqualTo(saltBefore)
        val c = Phone("Pixel 7")
        assertThat(c.accounts.signIn(NAME, PASSWORD, byCode = false)).isEqualTo(failed(AccountProblem.Denied))
        assertThat(c.accounts.signIn(NAME, NEW_PASSWORD, byCode = false)).isEqualTo(ok)
        // The code still works after the password changed (a third phone makes room first: three is the limit).
        assertThat(c.accounts.signOut()).isEqualTo(ok)
        assertThat(Phone("Pixel 8").accounts.signIn(NAME, code, byCode = true)).isEqualTo(ok)
        // The phone that didn't change it is told once.
        assertThat(a.signedIn.passwordChangedElsewhere).isFalse()
        a.accounts.refresh()
        assertThat(a.signedIn.passwordChangedElsewhere).isTrue()
        a.accounts.passwordNoticeShown()
        a.accounts.refresh()
        assertThat(a.signedIn.passwordChangedElsewhere).isFalse()
    }

    @Test fun `a full account says so and gives the ticket back`() = runTest {
        aCreates()
        assertThat(b.accounts.signIn(NAME, PASSWORD, byCode = false)).isEqualTo(ok)
        assertThat(Phone("Pixel 7").accounts.signIn(NAME, PASSWORD, byCode = false)).isEqualTo(ok)
        val fourth = Phone("Pixel 8")
        assertThat(fourth.accounts.signIn(NAME, PASSWORD, byCode = false)).isEqualTo(failed(AccountProblem.Full))
        assertThat(fourth.state).isEqualTo(AccountState.SignedOut(linked = false))
        assertThat(fourth.store.id).isNull()
    }

    @Test fun `a phone linked the old way leaves that link when it signs in, once it is in`() = runTest {
        aCreates()
        val chrome = b.link()
        val old = b.store.space()!!.spaceId
        // A failed sign-in changes nothing.
        assertThat(b.accounts.signIn(NAME, "not the password!", byCode = false)).isEqualTo(failed(AccountProblem.Denied))
        assertThat(b.store.space()!!.spaceId).isEqualTo(old)
        assertThat(b.state).isEqualTo(AccountState.SignedOut(linked = true))

        assertThat(b.accounts.signIn(NAME, PASSWORD, byCode = false)).isEqualTo(ok)
        assertThat(b.store.space()!!.spaceId).isEqualTo(a.store.space()!!.spaceId)
        assertThat(server.spaces.getValue(old).devices.keys).containsExactly(chrome.deviceId)
        assertThat(server.spaces.getValue(old).rotationDue).isTrue()
        assertThat(b.linked().devices.map { it.name }).containsExactly("Pixel 6", "Pixel 5")
    }

    @Test fun `parameters outside the server's limits are refused - update Stash`() = runTest {
        aCreates()
        server.accounts.getValue(NAME).kdf = server.accounts.getValue(NAME).kdf.copy(m = 4 * 1024 * 1024)
        assertThat(b.accounts.signIn(NAME, PASSWORD, byCode = false)).isEqualTo(failed(AccountProblem.UpdateApp))
        assertThat(server.calls).doesNotContain("account-login")
    }

    @Test fun `the phone that can't give Argon2id its memory says so`() = runTest {
        aCreates()
        val starved = AccountRepository(server, b.store, b.repo, b.keeper, { _, _, _, _, _, _ -> throw OutOfMemoryError() }, null, { "Pixel 6" })
        assertThat(starved.signIn(NAME, PASSWORD, byCode = false)).isEqualTo(failed(AccountProblem.NoMemory))
    }

    @Test fun `a server that hands over another key than the vault's is refused, and nothing is joined`() = runTest {
        aCreates()
        server.accounts.getValue(NAME).pub = Base64Url.encode(AccountCrypto.newAccountKey().pub)
        assertThat(b.accounts.signIn(NAME, PASSWORD, byCode = false)).isEqualTo(failed(AccountProblem.CantOpen))
        // An envelope sealed by someone who knows only the account's public key (the server) has no valid proof.
        server.accounts.getValue(NAME).pub = a.file.saved!!.pub
        val sp = a.store.space()!!
        val space = server.spaces.getValue(sp.spaceId)
        val impostor = AccountCrypto.newAccountKey()
        space.envelopes[FakeSyncServer.ACCT to 1] = AccountCrypto.sealSpaceKey(SyncCrypto.randomBytes(32), sp.spaceId, 1, listOf(a.me), impostor)
        assertThat(b.accounts.signIn(NAME, PASSWORD, byCode = false)).isEqualTo(failed(AccountProblem.CantOpen))
        assertThat(space.devices.keys).containsExactly(a.me)
        assertThat(b.store.id).isNull()
    }

    // ------------------------------------------------------------------------------------------------ the first merge and mirroring

    @Test fun `everything mirrors by default - a like and a playlist made on one phone show on the other, no switch touched`() = runTest {
        a.lib.like(song("Teardrop"))
        a.lib.addPlaylist("Late night", listOf(song("Gooey"), song("Angel")))
        aCreates()
        assertThat(a.sync()).isEqualTo(MirrorRun.Done)
        // The account's space has every kind on, both ways, and the playlist chosen, without anyone choosing.
        val cfg = a.engine.status.value.config!!
        assertThat(Kind.entries.map { cfg.of(it).dir }.toSet()).containsExactly(Dir.BOTH)
        assertThat(cfg.newOnes).isTrue()
        assertThat(cfg.ids).hasSize(1)
        // Nothing ever mirrored in this space: `since` is 0 for every kind, and this phone is who turned them on.
        assertThat(Kind.entries.map { cfg.of(it).since }.toSet()).containsExactly(0L)
        assertThat(Kind.entries.map { cfg.of(it).by }.toSet()).containsExactly(a.me)

        assertThat(b.accounts.signIn(NAME, PASSWORD, byCode = false)).isEqualTo(ok)
        b.accounts.firstSync()
        // Nothing on this phone to compare with: the account's likes and playlists arrive without a question.
        assertThat(b.engine.status.value.question).isNull()
        assertThat(b.lib.likedTitles()).containsExactly("Teardrop")
        assertThat(b.lib.playlists.values.map { it.name to it.items.map { s -> s.title } }).containsExactly("Late night" to listOf("Gooey", "Angel"))

        // And on from there, both ways.
        b.lib.like(song("Unfinished Sympathy"))
        b.lib.addPlaylist("Morning", listOf(song("Roads")))
        assertThat(b.sync()).isEqualTo(MirrorRun.Done)
        assertThat(a.sync()).isEqualTo(MirrorRun.Done)
        assertThat(a.lib.likedTitles()).containsExactly("Teardrop", "Unfinished Sympathy")
        assertThat(a.lib.playlists.values.map { it.name }).containsExactly("Late night", "Morning")
        a.lib.unlike(song("Teardrop"))
        a.sync()
        b.sync()
        assertThat(b.lib.likedTitles()).containsExactly("Unfinished Sympathy")
    }

    @Test fun `likes on both sides that differ ask once, Combine keeps every like`() = runTest {
        a.lib.like(song("A"))
        a.lib.like(song("B"))
        aCreates()
        a.sync()
        b.lib.like(song("B"))
        b.lib.like(song("C"))
        b.accounts.signIn(NAME, PASSWORD, byCode = false)
        b.accounts.firstSync()
        val q = b.engine.status.value.question!!
        assertThat(listOf(q.here, q.there, q.both, q.combined)).containsExactly(2, 2, 1, 3).inOrder()
        assertThat(q.oneWay).isFalse()
        assertThat(b.lib.likedTitles()).containsExactly("B", "C") // nothing changes before the answer
        assertThat(b.engine.answer(FirstMergeChoice.COMBINE, q)).isEqualTo(MirrorRun.Done)
        assertThat(b.lib.likedTitles()).containsExactly("A", "B", "C")
        a.sync()
        assertThat(a.lib.likedTitles()).containsExactly("A", "B", "C")
        // Asked once: the next runs have nothing to ask.
        b.sync()
        assertThat(b.engine.status.value.question).isNull()
    }

    @Test fun `none of this phone's likes missing from the account - no question, the account's extras come here`() = runTest {
        for (t in listOf("Song 1", "Song 2", "Song 3")) a.lib.like(song(t))
        aCreates()
        a.sync()
        // "This phone has 0 that aren't in it yet": Combine would only add the account's, so nothing is asked.
        b.lib.like(song("Song 2"))
        assertThat(b.accounts.signIn(NAME, PASSWORD, byCode = false)).isEqualTo(ok)
        b.accounts.firstSync()
        assertThat(b.engine.status.value.question).isNull()
        assertThat(b.lib.likedTitles()).containsExactly("Song 1", "Song 2", "Song 3")
        a.sync()
        assertThat(a.lib.likedTitles()).containsExactly("Song 1", "Song 2", "Song 3")
    }

    @Test fun `a phone waits for the likes of whoever turned them on, whatever kind of device that is`() = runTest {
        a.lib.like(song("A"))
        aCreates()
        // The first phone's settings land, its likes and its mark don't (the run is cut short).
        server.failPostsAfter = 0
        a.sync()
        server.failPostsAfter = null
        b.lib.like(song("B"))
        b.accounts.signIn(NAME, PASSWORD, byCode = false)
        b.accounts.firstSync()
        assertThat(b.engine.status.value.waiting).isTrue()
        assertThat(b.engine.status.value.question).isNull()
        assertThat(b.lib.likedTitles()).containsExactly("B")
        // Once they are in, the second phone compares and asks.
        assertThat(a.sync()).isEqualTo(MirrorRun.Done)
        b.sync()
        assertThat(b.engine.status.value.waiting).isFalse()
        assertThat(b.engine.status.value.question).isNotNull()
    }

    @Test fun `a playlist deleted on one phone is deleted on every device, whatever the dialog was told`() = runTest {
        val id = a.lib.addPlaylist("Late night", listOf(song("Gooey")))
        aCreates()
        a.sync()
        b.accounts.signIn(NAME, PASSWORD, byCode = false)
        b.accounts.firstSync()
        assertThat(b.lib.playlists.values.map { it.name }).containsExactly("Late night")
        a.sync()
        // What the Library's dialogs ask before a delete or a Remove: here, nothing (it goes everywhere), as a phone that
        // starts again reads it from what it saved, before any run.
        assertThat(a.engine.deleteGoesEverywhere(id)).isTrue()
        val restarted = MirrorEngine(server, a.store, a.repo, a.records, a.lib, { clock }, { "m_restarted0000000" })
        assertThat(restarted.deleteGoesEverywhere(id)).isFalse()
        restarted.load()
        assertThat(restarted.deleteGoesEverywhere(id)).isTrue()
        a.engine.beforeDelete(id, everywhere = false)
        a.lib.playlists.remove(id)
        assertThat(a.sync()).isEqualTo(MirrorRun.Done)
        b.sync()
        assertThat(b.lib.playlists).isEmpty()
        // And it does not come back.
        a.sync()
        b.sync()
        assertThat(a.lib.playlists).isEmpty()
        assertThat(b.lib.playlists).isEmpty()
    }

    @Test fun `I1 - a delete from another device the library here couldn't finish is finished by the next run, never sent back as new`() = runTest {
        val id = a.lib.addPlaylist("Late night", listOf(song("Gooey")))
        aCreates()
        a.sync()
        b.accounts.signIn(NAME, PASSWORD, byCode = false)
        b.accounts.firstSync()
        assertThat(b.lib.playlists.values.map { it.name }).containsExactly("Late night")
        a.sync()
        a.engine.beforeDelete(id, everywhere = true)
        a.lib.playlists.remove(id)
        assertThat(a.sync()).isEqualTo(MirrorRun.Done)

        // On b the copy can't go this time (a full disk): the run stops between "no longer held" and the copy going.
        b.lib.failDeletes = 1
        assertThat(b.sync()).isNotEqualTo(MirrorRun.Done)
        assertThat(b.lib.playlists).hasSize(1)
        // The next run deletes it, and sends nothing for it: no new playlist from the copy that was left.
        assertThat(b.sync()).isEqualTo(MirrorRun.Done)
        assertThat(b.lib.playlists).isEmpty()
        assertThat(b.sentOps().filterIsInstance<MirrorOp.Pl>().filter { it.items != null && it.name == "Late night" }).isEmpty()
        a.sync()
        assertThat(a.lib.playlists).isEmpty()
    }

    private fun FakeMirrorLibrary.shown() = playlists.values.map { it.name to it.items.map { s -> s.title } }

    @Test fun `signing out of this phone and back in keeps one copy of each playlist, and sends nothing for it (same songs = one)`() = runTest {
        a.lib.addPlaylist("Late night", listOf(song("Gooey"), song("Angel"), song("Roads")))
        aCreates()
        assertThat(a.sync()).isEqualTo(MirrorRun.Done)
        val ids = a.engine.status.value.config!!.ids
        assertThat(a.accounts.signOut()).isEqualTo(ok)
        // Signed out, the mirror forgot which playlist here is the account's; meanwhile a song went here and the order changed.
        a.lib.playlists.values.single().items = listOf(song("Roads"), song("Gooey"))
        assertThat(a.accounts.signIn(NAME, PASSWORD, byCode = false)).isEqualTo(ok)
        assertThat(a.sync()).isEqualTo(MirrorRun.Done)
        // Every song here is one of the account's: it is the account's playlist again, with its songs in its order, under its id.
        assertThat(a.lib.shown()).containsExactly("Late night" to listOf("Gooey", "Angel", "Roads"))
        assertThat(a.engine.status.value.config!!.ids).isEqualTo(ids)
        assertThat(a.engine.status.value.mirrored.keys).containsExactly(ids.single())
        assertThat(a.sentOps().filterIsInstance<MirrorOp.Pl>()).isEmpty()
        // Nor on the next run: its base is the account's version.
        assertThat(a.sync()).isEqualTo(MirrorRun.Done)
        assertThat(a.sentOps().filterIsInstance<MirrorOp.Pl>()).isEmpty()
        // Another phone signing in finds one "Late night".
        assertThat(b.accounts.signIn(NAME, PASSWORD, byCode = false)).isEqualTo(ok)
        b.accounts.firstSync()
        assertThat(b.lib.shown()).containsExactly("Late night" to listOf("Gooey", "Angel", "Roads"))
    }

    @Test fun `a phone signing in that holds the account's playlist keeps one, a song more keeps two (same songs = one)`() = runTest {
        a.lib.addPlaylist("Late night", listOf(song("Gooey"), song("Angel")))
        a.lib.addPlaylist("Morning", listOf(song("Roads")))
        aCreates()
        assertThat(a.sync()).isEqualTo(MirrorRun.Done)
        // The other phone held both before it signed in: "Late night" in another order, "Morning" with a song more.
        b.lib.addPlaylist("Late night", listOf(song("Angel"), song("Gooey")))
        b.lib.addPlaylist("Morning", listOf(song("Roads"), song("Sun")))
        assertThat(b.accounts.signIn(NAME, PASSWORD, byCode = false)).isEqualTo(ok)
        b.accounts.firstSync()
        assertThat(b.sync()).isEqualTo(MirrorRun.Done)
        assertThat(b.lib.shown()).containsExactly("Late night" to listOf("Gooey", "Angel"), "Morning" to listOf("Roads", "Sun"), "Morning" to listOf("Roads"))
        // Only the playlist that differs went out.
        assertThat(b.sentOps().filterIsInstance<MirrorOp.Pl>().map { it.name to it.items?.map { s -> s.title } }).containsExactly("Morning" to listOf("Roads", "Sun"))
        assertThat(a.sync()).isEqualTo(MirrorRun.Done)
        assertThat(a.lib.shown()).containsExactly("Late night" to listOf("Gooey", "Angel"), "Morning" to listOf("Roads"), "Morning" to listOf("Roads", "Sun"))
    }

    // -- A backup restored with Replace while signed in: its library gives the numbers of this one out again, to other playlists

    /** Two phones with the account's "Late night" and "Morning", and "Evening", made on the other one. */
    private suspend fun threeOnBoth(): Triple<Long, Long, Long> {
        val late = a.lib.addPlaylist("Late night", listOf(song("Gooey"), song("Angel")))
        val morning = a.lib.addPlaylist("Morning", listOf(song("Roads"), song("Sun")))
        aCreates()
        a.sync()
        b.accounts.signIn(NAME, PASSWORD, byCode = false)
        b.accounts.firstSync()
        b.lib.addPlaylist("Evening", listOf(song("Teardrop")))
        b.sync()
        a.sync()
        assertThat(a.lib.shown()).isEqualTo(b.lib.shown())
        return Triple(late, morning, a.lib.playlists.keys.last())
    }

    private val threeAsTheyWere = arrayOf("Late night" to listOf("Gooey", "Angel"), "Morning" to listOf("Roads", "Sun"), "Evening" to listOf("Teardrop"))

    @Test fun `a backup restored while signed in overwrites no playlist of the account, on any device`() = runTest {
        val (late, morning, evening) = threeOnBoth()
        val copyOf = a.lib.playlists.getValue(evening).copyOf
        a.lib.restore(
            mapOf(
                late to FakeMirrorLibrary.Pl("Gym", listOf(song("Harder"))),
                morning to FakeMirrorLibrary.Pl("Late night", listOf(song("Gooey"))), // as it was before a song came
                evening to FakeMirrorLibrary.Pl("Evening", listOf(song("Teardrop"), song("Safe")), copyOf = copyOf), // and before one went
            ),
        )
        a.records.startedAgain()
        assertThat(a.sync()).isEqualTo(MirrorRun.Done)
        assertThat(b.sync()).isEqualTo(MirrorRun.Done)
        // The account's three are what they were; what only the backup has comes beside them.
        val now = threeAsTheyWere.toList() + ("Gym" to listOf("Harder")) + ("Evening" to listOf("Teardrop", "Safe"))
        assertThat(b.lib.shown()).containsExactlyElementsIn(now)
        assertThat(a.lib.shown()).containsExactlyElementsIn(now)
        // And no more after another round.
        a.sync()
        b.sync()
        assertThat(b.lib.shown()).containsExactlyElementsIn(now)
        assertThat(a.lib.shown()).containsExactlyElementsIn(now)
    }

    @Test fun `a run under way when a restore swaps the library sends nothing of the other library`() = runTest {
        val (late) = threeOnBoth()
        a.lib.addPlaylist("New", listOf(song("Fresh")))
        // The restore lands while the run waits for the log.
        val busy = object : SyncApi by server {
            override suspend fun logAfter(auth: DeviceAuth, spaceId: String, after: Long) = server.logAfter(auth, spaceId, after).also {
                a.lib.restore(mapOf(late to FakeMirrorLibrary.Pl("Gym", listOf(song("Harder")))))
                a.records.swapped = true
            }
        }
        val before = server.spaces.getValue(a.store.space()!!.spaceId).let { it.head to it.config }
        val engine = MirrorEngine(busy, a.store, a.repo, a.records, a.lib, { clock }, { "m_underway00000000" })
        assertThat(engine.sync()).isInstanceOf(MirrorRun.Retry::class.java)
        assertThat(engine.sync()).isInstanceOf(MirrorRun.Retry::class.java) // nor does another run before the app starts again
        assertThat(server.spaces.getValue(a.store.space()!!.spaceId).let { it.head to it.config }).isEqualTo(before)

        a.records.startedAgain()
        assertThat(a.sync()).isEqualTo(MirrorRun.Done)
        b.sync()
        assertThat(b.lib.shown()).containsExactlyElementsIn(threeAsTheyWere.toList() + ("Gym" to listOf("Harder")))
    }

    /** A restore with Replace on this phone, whose app goes on running: [backup]'s playlists, by the numbers they have there. */
    private fun Phone.restored(vararg backup: Pair<Long, FakeMirrorLibrary.Pl>) {
        lib.restore(backup.toMap())
        records.swapped = true
    }

    /** This phone's engine with [api] for the server. */
    private fun Phone.engineOn(api: SyncApi) = MirrorEngine(api, store, repo, records, lib, { clock }, { "m_underway00000000" })

    private fun gym() = FakeMirrorLibrary.Pl("Gym", listOf(song("Harder")))

    @Test fun `a run under way when a restore swaps the library writes nothing into the restored one`() = runTest {
        val (late, morning) = threeOnBoth()
        // On the other phone a song came to "Late night", and "Morning" was deleted on every device.
        val there = b.lib.playlists.entries.associate { (id, p) -> p.name to id }
        b.lib.playlists.getValue(there.getValue("Late night")).items += song("Safe")
        b.engine.beforeDelete(there.getValue("Morning"), everywhere = true)
        b.lib.playlists.remove(there.getValue("Morning"))
        assertThat(b.sync()).isEqualTo(MirrorRun.Done)
        val busy = object : SyncApi by server {
            override suspend fun logAfter(auth: DeviceAuth, spaceId: String, seq: Long) = server.logAfter(auth, spaceId, seq).also {
                a.restored(late to gym(), morning to FakeMirrorLibrary.Pl("Wedding", listOf(song("First dance"))))
            }
        }
        assertThat(a.engineOn(busy).sync()).isInstanceOf(MirrorRun.Retry::class.java)
        val restored = listOf("Gym" to listOf("Harder"), "Wedding" to listOf("First dance"))
        assertThat(a.lib.shown()).containsExactlyElementsIn(restored)

        // The app starts again: the account's come beside the backup's, with what changed meanwhile.
        a.records.startedAgain()
        assertThat(a.sync()).isEqualTo(MirrorRun.Done)
        b.sync()
        val now = restored + ("Late night" to listOf("Gooey", "Angel", "Safe")) + ("Evening" to listOf("Teardrop"))
        assertThat(a.lib.shown()).containsExactlyElementsIn(now)
        assertThat(b.lib.shown()).containsExactlyElementsIn(now)
    }

    @Test fun `a restore landing before a playlist deleted elsewhere is gone here loses none of its own`() = runTest {
        val id = a.lib.addPlaylist("Late night", listOf(song("Gooey")))
        aCreates()
        a.sync()
        val c = Phone("Pixel 7")
        for (p in listOf(b, c)) {
            p.accounts.signIn(NAME, PASSWORD, byCode = false)
            p.accounts.firstSync()
        }
        a.engine.beforeDelete(id, everywhere = true)
        a.lib.playlists.remove(id)
        a.sync()

        // In the run that reads the delete, once the record is saved and before the playlist goes.
        b.records.beforeDelete = { b.restored(b.lib.playlists.keys.single() to gym()) }
        assertThat(b.sync()).isInstanceOf(MirrorRun.Retry::class.java)
        assertThat(b.lib.shown()).containsExactly("Gym" to listOf("Harder"))

        // One that couldn't go then (a full disk) is deleted at the start of the next run, which stops there.
        c.lib.failDeletes = 1
        assertThat(c.sync()).isNotEqualTo(MirrorRun.Done)
        val busy = object : SyncApi by server {
            override suspend fun space(auth: DeviceAuth, spaceId: String) = server.space(auth, spaceId).also {
                c.restored(c.lib.playlists.keys.single() to gym())
            }
        }
        val asked = server.calls.size
        assertThat(c.engineOn(busy).sync()).isInstanceOf(MirrorRun.Retry::class.java)
        assertThat(server.calls.drop(asked)).containsExactly("space")
        assertThat(c.lib.shown()).containsExactly("Gym" to listOf("Harder"))
    }

    @Test fun `what the screens ask for between a restore and the app's next start never fails, and changes nothing here`() = runTest {
        val (late) = threeOnBoth()
        a.restored(late to FakeMirrorLibrary.Pl("Gym", listOf(song("Harder")), copyOf = "m_ofTheBackup00000"))
        a.lib.like(song("Restored"))
        a.engine.load()
        a.engine.summary()
        a.engine.beforeDelete(late, everywhere = true)
        val runs = listOf(
            a.engine.sync(),
            a.engine.configure(MirrorChange(add = listOf(late), newOnes = false)),
            a.engine.answer(FirstMergeChoice.THEIRS),
            a.engine.releaseRemovals(send = true),
            a.engine.releaseRemovals(send = false),
        )
        for (r in runs) assertThat(r).isInstanceOf(MirrorRun.Retry::class.java)
        assertThat(a.accounts.signOut()).isEqualTo(ok)
        assertThat(a.lib.shown()).containsExactly("Gym" to listOf("Harder"))
        assertThat(a.lib.playlists.getValue(late).copyOf).isEqualTo("m_ofTheBackup00000")
        assertThat(a.lib.likedTitles()).containsExactly("Restored")
    }

    /** What the account likes and where, as this phone's last run read it. */
    private fun Phone.accountLikes() = records.record!!.view.likes.filter { it.on }.associate { it.s.title to it.likedOn }

    @Test fun `a backup from before some of the likes takes none of them out of the account`() = runTest {
        a.lib.like(song("Old heart"))
        a.lib.like(song("Old on Spotify"), external = true)
        aCreates()
        a.sync()
        b.lib.services.clear() // no service signed in to there
        b.accounts.signIn(NAME, PASSWORD, byCode = false)
        b.accounts.firstSync()
        a.lib.like(song("New heart"))
        a.lib.like(song("New on Spotify"), external = true)
        a.sync()
        b.sync()
        val all = mapOf("Old heart" to listOf("stash"), "Old on Spotify" to listOf("spotify"), "New heart" to listOf("stash"), "New on Spotify" to listOf("spotify"))
        assertThat(b.accountLikes()).isEqualTo(all)

        // The library of the backup, from before the new ones.
        a.lib.unlike(song("New heart"))
        a.lib.unlike(song("New on Spotify"))
        a.records.startedAgain()
        assertThat(a.sync()).isEqualTo(MirrorRun.Done)
        b.sync()
        assertThat(a.engine.status.value.question).isNull()
        assertThat(b.accountLikes()).isEqualTo(all)
        assertThat(a.lib.likedTitles()).containsExactly("Old heart", "Old on Spotify", "New heart")

        // The next Spotify sync brings the other one back here; gone from Spotify after that, it goes everywhere, as always.
        a.lib.like(song("New on Spotify"), external = true)
        a.sync()
        b.sync()
        assertThat(b.accountLikes()).isEqualTo(all)
        a.lib.unlike(song("New on Spotify"))
        a.sync()
        b.sync()
        assertThat(b.accountLikes()).isEqualTo(all - "New on Spotify")
    }

    @Test fun `a second phone whose Spotify list lacks some of the account's likes unlikes none of them by signing in`() = runTest {
        a.lib.like(song("On both lists"), external = true)
        a.lib.like(song("Not on the second's yet"), external = true)
        aCreates()
        a.sync()
        b.lib.like(song("On both lists"), external = true)
        b.accounts.signIn(NAME, PASSWORD, byCode = false)
        b.accounts.firstSync()
        b.sync()
        assertThat(b.sentOps().filterIsInstance<MirrorOp.Like>()).isEmpty()
        a.sync()
        assertThat(a.accountLikes().keys).containsExactly("On both lists", "Not on the second's yet")
        assertThat(a.lib.likedTitles()).containsExactly("On both lists", "Not on the second's yet")
    }

    @Test fun `the same likes on both sides ask nothing`() = runTest {
        a.lib.like(song("A"))
        aCreates()
        a.sync()
        b.lib.like(song("A"))
        b.accounts.signIn(NAME, PASSWORD, byCode = false)
        b.accounts.firstSync()
        assertThat(b.engine.status.value.question).isNull()
        assertThat(b.lib.likedTitles()).containsExactly("A")
    }

    @Test fun `a playlist that comes from a service stays out until it can be matched by the service's id`() = runTest {
        a.lib.addPlaylist("Discover Weekly", listOf(song("X")), ro = true)
        a.lib.addPlaylist("Mine", listOf(song("Y")))
        aCreates()
        a.sync()
        assertThat(a.engine.status.value.config!!.ids).hasSize(1)
        b.accounts.signIn(NAME, PASSWORD, byCode = false)
        b.accounts.firstSync()
        assertThat(b.lib.playlists.values.map { it.name }).containsExactly("Mine")
    }

    @Test fun `a space with no account keeps its switches - nothing mirrors until someone turns it on`() = runTest {
        a.lib.like(song("A"))
        val mine = a.lib.addPlaylist("Mine", listOf(song("Y")))
        assertThat(a.engine.deleteGoesEverywhere(mine)).isFalse() // no link: the dialog is as it always was
        a.link()
        assertThat(a.sync()).isEqualTo(MirrorRun.Done)
        assertThat(server.calls).doesNotContain("putConfig")
        assertThat(server.calls).doesNotContain("postLog")
        assertThat(a.engine.status.value.config?.anyOn ?: false).isFalse()
        assertThat(a.engine.status.value.account).isFalse()
    }

    @Test fun `a plain link mirroring playlists both ways still asks Everywhere or Only here`() = runTest {
        val mine = a.lib.addPlaylist("Mine", listOf(song("Y")))
        a.link()
        a.sync()
        assertThat(a.engine.configure(com.stash.core.data.weblink.mirror.MirrorChange(dirs = mapOf(Kind.PLAYLISTS to Dir.BOTH), add = listOf(mine)))).isEqualTo(MirrorRun.Done)
        a.sync()
        assertThat(a.engine.canDeleteEverywhere(mine)).isTrue()
        assertThat(a.engine.deleteGoesEverywhere(mine)).isFalse()
    }

    // ------------------------------------------------------------------------------------------------ rotations carry the account

    @Test fun `a rotation in an account's space seals the key to the account too, and a later sign-in opens it`() = runTest {
        aCreates()
        b.accounts.signIn(NAME, PASSWORD, byCode = false)
        val before = a.store.space()!!
        assertThat(a.repo.remove(b.me)).isEqualTo(WebLinkResult.Ok)

        val after = a.store.space()!!
        assertThat(after.epoch).isEqualTo(2)
        val rotate = server.lastRotate!!
        assertThat(rotate.accountEpoch).isEqualTo(1)
        assertThat(rotate.envelopes.keys).containsExactly(a.me, FakeSyncServer.ACCT)
        val opened = AccountCrypto.openSpaceKey(rotate.envelopes.getValue(FakeSyncServer.ACCT), before.spaceId, a.file.saved!!.key())
        assertThat(opened.k).isEqualTo(after.k)
        assertThat(opened.epoch).isEqualTo(2)
        // The removed phone is signed out here; a new sign-in gets the new key.
        b.accounts.refresh()
        assertThat(b.state).isEqualTo(AccountState.SignedOut(linked = false))
        assertThat(b.file.saved).isNull()
        val c = Phone("Pixel 7")
        assertThat(c.accounts.signIn(NAME, PASSWORD, byCode = false)).isEqualTo(ok)
        assertThat(c.store.space()!!.k).isEqualTo(after.k)
        assertThat(c.store.space()!!.epoch).isEqualTo(2)
    }

    @Test fun `a plain link's rotation is what it was - no account envelope, no account epoch`() = runTest {
        a.link("Chrome on Windows")
        val firefox = a.link("Firefox on Mac")
        assertThat(a.repo.remove(firefox.deviceId)).isEqualTo(WebLinkResult.Ok)
        assertThat(server.lastRotate!!.accountEpoch).isNull()
        assertThat(server.lastRotate!!.envelopes.keys).doesNotContain(FakeSyncServer.ACCT)
        assertThat(com.stash.core.data.weblink.SyncJson.encodeToString(com.stash.core.data.weblink.RotateBody.serializer(), server.lastRotate!!)).doesNotContain("accountEpoch")
    }

    @Test fun `a phone that can't seal to the account must not rotate`() = runTest {
        aCreates()
        b.accounts.signIn(NAME, PASSWORD, byCode = false)
        // This phone is in the account's space without the account's key (as one added by a code is).
        b.keeper.forget()
        b.accounts.load()
        assertThat(b.state).isEqualTo(AccountState.SignedOut(linked = true))
        b.repo.refresh()
        b.accounts.load()
        assertThat(b.state).isEqualTo(AccountState.Member(NAME))
        val result = b.repo.remove(a.me)
        assertThat(result).isEqualTo(WebLinkResult.Failed(WebLinkCopy.SIGN_IN_TO_SYNC))
        val space = server.spaces.getValue(b.store.space()!!.spaceId)
        assertThat(server.calls).doesNotContain("rotate")
        assertThat(space.epoch).isEqualTo(1)
        assertThat(space.rotationDue).isTrue()
        // Signing in gives it the key (it is already one of the devices): now it can, and does.
        assertThat(b.accounts.signIn(NAME, PASSWORD, byCode = false)).isEqualTo(ok)
        assertThat(b.signedIn.name).isEqualTo(NAME)
        assertThat(space.rotationDue).isFalse()
        assertThat(space.epoch).isEqualTo(2)
        assertThat(server.lastRotate!!.envelopes.keys).containsExactly(b.me, FakeSyncServer.ACCT)
    }

    @Test fun `unlink everything is refused on an account's space`() = runTest {
        aCreates()
        assertThat(a.repo.unlinkEverything()).isEqualTo(WebLinkResult.Failed(WebLinkCopy.ACCOUNT_SPACE))
        assertThat(a.signedIn.name).isEqualTo(NAME)
        assertThat(server.spaces).hasSize(1)
    }

    // ------------------------------------------------------------------------------------------------ password, sign out, delete

    @Test fun `a new password without the old one - the old proof stops, the same key opens the new vault`() = runTest {
        aCreates()
        b.accounts.signIn(NAME, PASSWORD, byCode = false)
        assertThat(a.accounts.setPassword("short")).isEqualTo(failed(AccountProblem.NotAllowed))
        assertThat(a.accounts.setPassword(NEW_PASSWORD)).isEqualTo(ok)
        assertThat(a.signedIn.passwordChangedElsewhere).isFalse() // it changed it itself
        val c = Phone("Pixel 7")
        assertThat(c.accounts.signIn(NAME, PASSWORD, byCode = false)).isEqualTo(failed(AccountProblem.Denied))
        assertThat(c.accounts.signIn(NAME, NEW_PASSWORD, byCode = false)).isEqualTo(ok)
        assertThat(c.file.saved!!.pub).isEqualTo(a.file.saved!!.pub)
        // The other phone stays signed in, and is told.
        b.accounts.refresh()
        assertThat(b.signedIn.passwordChangedElsewhere).isTrue()
        assertThat(b.linked().devices).hasSize(3)
    }

    @Test fun `sign out everywhere - a new account key, every other device out, the key rotated to the new account key`() = runTest {
        aCreates()
        a.accounts.saveRecoveryCode(AccountCrypto.newRecoveryCode())
        b.accounts.signIn(NAME, PASSWORD, byCode = false)
        val oldKey = a.file.saved!!.key()
        val before = a.store.space()!!
        val code = AccountCrypto.newRecoveryCode()

        assertThat(a.accounts.signOutEverywhere(NEW_PASSWORD)).isEqualTo(ok)
        // Sent with no recovery code: the old one is gone, and none stands in for it until the listener has saved the new one.
        assertThat(server.accounts.getValue(NAME).recHash).isNull()
        assertThat(a.signedIn.hasRecoveryCode).isFalse()
        assertThat(a.accounts.saveRecoveryCode(code)).isEqualTo(ok)

        val acc = server.accounts.getValue(NAME)
        val space = server.spaces.getValue(before.spaceId)
        assertThat(acc.keyEpoch).isEqualTo(2)
        assertThat(a.file.saved!!.keyEpoch).isEqualTo(2)
        assertThat(a.file.saved!!.pub).isEqualTo(acc.pub)
        assertThat(acc.pub).isNotEqualTo(Base64Url.encode(oldKey.pub))
        assertThat(space.devices.keys).containsExactly(a.me)
        // This phone rotated at once, sealing to the new account key and saying so.
        assertThat(space.rotationDue).isFalse()
        assertThat(space.epoch).isEqualTo(before.epoch + 1)
        assertThat(server.lastRotate!!.accountEpoch).isEqualTo(2)
        val env = space.envelopes.getValue(FakeSyncServer.ACCT to space.epoch)
        assertThat(AccountCrypto.openSpaceKey(env, before.spaceId, a.file.saved!!.key()).k).isEqualTo(a.store.space()!!.k)
        assertThat(runCatching { AccountCrypto.openSpaceKey(env, before.spaceId, oldKey) }.isFailure).isTrue()
        // No envelope sealed to the old account key is left: the one of the epoch before came with the sign-out, sealed to the new key.
        for ((at, sealed) in space.envelopes.filterKeys { it.first == FakeSyncServer.ACCT }) {
            assertThat(runCatching { AccountCrypto.openSpaceKey(sealed, before.spaceId, oldKey) }.isFailure).isTrue()
            assertThat(AccountCrypto.openSpaceKey(sealed, before.spaceId, a.file.saved!!.key()).epoch).isEqualTo(at.second)
        }
        assertThat(a.signedIn.hasRecoveryCode).isTrue()
        assertThat(a.signedIn.passwordChangedElsewhere).isFalse()
        assertThat(a.linked().devices.map { it.name }).containsExactly("Pixel 5")

        // The other phone is out; the old password opens nothing; the new one and the new code do.
        b.accounts.refresh()
        assertThat(b.state).isEqualTo(AccountState.SignedOut(linked = false))
        assertThat(b.accounts.signIn(NAME, PASSWORD, byCode = false)).isEqualTo(failed(AccountProblem.Denied))
        assertThat(b.accounts.signIn(NAME, NEW_PASSWORD, byCode = false)).isEqualTo(ok)
        assertThat(b.store.space()!!.k).isEqualTo(a.store.space()!!.k)
        assertThat(Phone("Pixel 7").accounts.signIn(NAME, code, byCode = true)).isEqualTo(ok)
    }

    @Test fun `a new password keeps the salt and never costs less than a new account's`() = runTest {
        aCreates()
        val acc = server.accounts.getValue(NAME)
        acc.kdf = acc.kdf.copy(m = 32768, t = 2)
        val salt = acc.kdf.salt
        assertThat(a.accounts.setPassword(NEW_PASSWORD)).isEqualTo(ok)
        assertThat(acc.kdf).isEqualTo(AccountKdf(m = 65536, t = 3, p = 1, salt = salt))
        assertThat(b.accounts.signIn(NAME, NEW_PASSWORD, byCode = false)).isEqualTo(ok)
        // Parameters already above the default stay where they are.
        acc.kdf = acc.kdf.copy(m = 131072, t = 4)
        assertThat(a.accounts.setPassword(PASSWORD)).isEqualTo(ok)
        assertThat(acc.kdf.m to acc.kdf.t).isEqualTo(131072 to 4)
    }

    @Test fun `Argon2id has a time limit, and nothing was sent when it passes`() = runTest {
        aCreates()
        val stuck = AccountRepository(server, b.store, b.repo, b.keeper, { _, _, _, _, _, n -> Thread.sleep(3_000); ByteArray(n) }, null, { "Pixel 6" }, deriveLimitMs = 100)
        server.calls.clear()
        val r = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) { stuck.signIn(NAME, PASSWORD, byCode = false) }
        assertThat(r).isEqualTo(failed(AccountProblem.TooSlow))
        assertThat(server.calls).containsExactly("account-start")
    }

    @Test fun `a sign-in is stored whole, with its space, before the old link is left`() = runTest {
        aCreates()
        a.accounts.saveRecoveryCode(RECOVERY)
        val chrome = b.link()
        val old = b.store.space()!!.spaceId
        // Leaving the old link fails: the phone is the account's all the same, with everything a recovery sign-in owes.
        server.failNext("remove", SyncResult.Error(503, SyncErrorCode.UNAVAILABLE))
        assertThat(b.accounts.signIn(NAME, RECOVERY, byCode = true)).isEqualTo(ok)
        val saved = b.file.saved!!
        assertThat(saved.spaceId).isEqualTo(b.store.space()!!.spaceId)
        assertThat(saved.spaceId).isEqualTo(a.store.space()!!.spaceId)
        assertThat(saved.keyEpoch).isEqualTo(1)
        assertThat(saved.pwSeenAt).isEqualTo(server.accounts.getValue(NAME).pwChangedAt)
        assertThat(saved.mustSetPassword).isTrue()
        assertThat(b.signedIn.passwordChangedElsewhere).isFalse()
        assertThat(server.spaces.getValue(old).devices.keys).containsExactly(b.me, chrome.deviceId)
        // The key epoch and the password's time came with the sign-in: the space wasn't asked before the record was kept.
        val joined = server.calls.indexOf("join-ticket")
        assertThat(server.calls.subList(joined + 1, server.calls.size).first()).isEqualTo("remove:me")
    }

    @Test fun `an older server, whose sign-in doesn't say the key epoch - the space says it`() = runTest {
        aCreates()
        server.loginSaysKeyEpoch = false
        assertThat(b.accounts.signIn(NAME, PASSWORD, byCode = false)).isEqualTo(ok)
        assertThat(b.file.saved!!.keyEpoch).isEqualTo(1)
        assertThat(b.file.saved!!.pwSeenAt).isEqualTo(server.accounts.getValue(NAME).pwChangedAt)
    }

    @Test fun `a sign-up abandoned after a lost answer - the name is then taken, probably by itself`() = runTest {
        server.failAfterNext("account-create", SyncResult.Error(503, SyncErrorCode.UNAVAILABLE))
        assertThat(a.accounts.create(NAME, PASSWORD, false)).isEqualTo(failed(AccountProblem.Offline))
        a.accounts.forgetDraftNow() // the flow was left: the draft (proof, vault, key) is gone
        assertThat(a.accounts.create(NAME, PASSWORD, false)).isEqualTo(failed(AccountProblem.TakenMaybeYours))
        // Signing in finds it. (The device the lost sign-up registered stays listed until it is signed out or goes idle.)
        assertThat(a.accounts.signIn(NAME, PASSWORD, byCode = false)).isEqualTo(ok)
        assertThat(a.signedIn.name).isEqualTo(NAME)
        // A name that was simply someone else's says only that it is taken.
        assertThat(b.accounts.create(NAME, "another long password", false)).isEqualTo(failed(AccountProblem.Taken))
    }

    @Test fun `sign out everywhere with no new code leaves the account without one`() = runTest {
        aCreates()
        a.accounts.saveRecoveryCode(AccountCrypto.newRecoveryCode())
        assertThat(a.accounts.signOutEverywhere(NEW_PASSWORD)).isEqualTo(ok)
        assertThat(server.accounts.getValue(NAME).recHash).isNull()
        assertThat(a.signedIn.hasRecoveryCode).isFalse()
    }

    // ------------------------------------------------------------------------------------------------ a phone's own name

    /** The name [p]'s label carries, as phone [a] verifies it from the space. */
    private suspend fun nameSeenByA(p: Phone): String {
        a.repo.refresh()
        return a.linked().devices.single { it.id == p.me }.name
    }

    @Test fun `a renamed phone signs out of this phone and back in - it joins under the name it was given`() = runTest {
        aCreates()
        assertThat(b.accounts.signIn(NAME, PASSWORD, byCode = false)).isEqualTo(ok)
        assertThat(b.repo.rename(b.me, "Kitchen phone")).isEqualTo(WebLinkResult.Ok)
        assertThat(nameSeenByA(b)).isEqualTo("Kitchen phone")

        assertThat(b.accounts.signOut()).isEqualTo(ok)
        assertThat(b.store.id).isNull() // the identity went with the link
        assertThat(b.accounts.signIn(NAME, PASSWORD, byCode = false)).isEqualTo(ok)

        assertThat(b.store.id!!.name).isEqualTo("Kitchen phone")
        assertThat(nameSeenByA(b)).isEqualTo("Kitchen phone")
    }

    @Test fun `a renamed phone put out by sign out everywhere signs in again under the name it was given`() = runTest {
        aCreates()
        b.accounts.signIn(NAME, PASSWORD, byCode = false)
        assertThat(b.repo.rename(b.me, "Kitchen phone")).isEqualTo(WebLinkResult.Ok)

        assertThat(a.accounts.signOutEverywhere(NEW_PASSWORD)).isEqualTo(ok)
        b.accounts.refresh()
        assertThat(b.state).isEqualTo(AccountState.SignedOut(linked = false))
        assertThat(b.accounts.signIn(NAME, NEW_PASSWORD, byCode = false)).isEqualTo(ok)

        assertThat(nameSeenByA(b)).isEqualTo("Kitchen phone")
    }

    @Test fun `a renamed phone keeps its name for a new account and for a code`() = runTest {
        aCreates()
        b.accounts.signIn(NAME, PASSWORD, byCode = false)
        assertThat(b.repo.rename(b.me, "Kitchen phone")).isEqualTo(WebLinkResult.Ok)
        assertThat(b.accounts.signOut()).isEqualTo(ok)

        // A new account of its own: a new space with itself in it, under the name it was given.
        assertThat(b.accounts.create("listener_two", PASSWORD, false)).isEqualTo(ok)
        b.repo.refresh()
        assertThat(b.linked().devices.map { it.name }).containsExactly("Kitchen phone")
        assertThat(b.accounts.deleteAccount(PASSWORD)).isEqualTo(ok)
        assertThat(b.store.id).isNull()

        // A code from a browser: the label it hands over names it so too.
        val browser = FakeBrowser(server)
        val link = browser.openCode()
        server.onAnswered = { slot ->
            browser.readAnswer(slot)
            browser.reply()
        }
        b.session.open(link)
        assertThat(b.session.confirm()).isEqualTo(PairingState.Linked(browser.name, browser.deviceId))
        assertThat(browser.answer!!.label.name).isEqualTo("Kitchen phone")
    }

    @Test fun `a phone never renamed keeps joining under its model`() = runTest {
        aCreates()
        b.accounts.signIn(NAME, PASSWORD, byCode = false)
        assertThat(b.accounts.signOut()).isEqualTo(ok)
        assertThat(b.accounts.signIn(NAME, PASSWORD, byCode = false)).isEqualTo(ok)
        assertThat(nameSeenByA(b)).isEqualTo("Pixel 6")
    }

    @Test fun `sign out of this phone - it leaves the account's devices, the account and the other phone stay`() = runTest {
        a.lib.like(song("A"))
        aCreates()
        b.accounts.signIn(NAME, PASSWORD, byCode = false)
        val spaceId = a.store.space()!!.spaceId
        assertThat(b.accounts.signOut()).isEqualTo(ok)
        assertThat(b.state).isEqualTo(AccountState.SignedOut(linked = false))
        assertThat(b.store.id).isNull()
        assertThat(b.file.saved).isNull()
        assertThat(server.spaces.getValue(spaceId).devices.keys).containsExactly(a.me)
        // The phone that stays rotates, with the account's envelope.
        assertThat(a.repo.refresh()).isEqualTo(WebLinkResult.Ok)
        assertThat(server.spaces.getValue(spaceId).epoch).isEqualTo(2)
        assertThat(a.lib.likedTitles()).containsExactly("A")
        // The last phone out leaves the account, and its space, in place: signing in again finds it.
        assertThat(a.accounts.signOut()).isEqualTo(ok)
        assertThat(server.spaces).containsKey(spaceId)
        assertThat(server.spaces.getValue(spaceId).devices).isEmpty()
        assertThat(a.accounts.signIn(NAME, PASSWORD, byCode = false)).isEqualTo(ok)
        assertThat(a.store.space()!!.spaceId).isEqualTo(spaceId)
        // The first device back rotates the key (the removal left it due).
        assertThat(server.spaces.getValue(spaceId).rotationDue).isFalse()
        assertThat(server.spaces.getValue(spaceId).epoch).isEqualTo(3)
    }

    @Test fun `signing out offline does nothing, so the phone never stays listed without knowing`() = runTest {
        aCreates()
        server.failNext("remove", SyncResult.Error(503, SyncErrorCode.UNAVAILABLE))
        assertThat(a.accounts.signOut()).isInstanceOf(AccountResult.Failed::class.java)
        assertThat(a.signedIn.name).isEqualTo(NAME)
    }

    @Test fun `delete account needs the password - then the name is held and every phone is signed out`() = runTest {
        a.lib.like(song("A"))
        aCreates()
        b.accounts.signIn(NAME, PASSWORD, byCode = false)
        assertThat(a.accounts.deleteAccount("not the password!")).isEqualTo(failed(AccountProblem.Denied))
        assertThat(server.accounts).containsKey(NAME)
        assertThat(a.signedIn.name).isEqualTo(NAME)

        assertThat(a.accounts.deleteAccount(PASSWORD)).isEqualTo(ok)
        assertThat(server.accounts).isEmpty()
        assertThat(server.spaces).isEmpty()
        assertThat(a.state).isEqualTo(AccountState.SignedOut(linked = false))
        assertThat(a.repo.status.value).isEqualTo(WebLinkStatus.NotLinked)
        assertThat(a.lib.likedTitles()).containsExactly("A") // the library stays
        b.accounts.refresh()
        assertThat(b.state).isEqualTo(AccountState.SignedOut(linked = false))
        assertThat(b.accounts.signIn(NAME, PASSWORD, byCode = false)).isEqualTo(failed(AccountProblem.Denied))
        assertThat(b.accounts.create(NAME, PASSWORD, false)).isEqualTo(failed(AccountProblem.Taken))
    }

    @Test fun `deleting the account never says unlinked from a browser, even when a sync meets the deleted space first`() = runTest {
        a.link() // a browser in the space: an unlink would name it
        aCreates()
        // This phone's own sync reaches the link right after the deletion: it waits for the link's lock, which the deletion
        // holds through its wipe, and finds nothing left to unlink.
        val racing = object : SyncApi by server {
            override suspend fun accountDelete(auth: DeviceAuth, spaceId: String, body: AccountDeleteBody): SyncResult<Unit> =
                server.accountDelete(auth, spaceId, body).also { this@runTest.launch { a.repo.refresh() } }
        }
        val accounts = AccountRepository(racing, a.store, a.repo, a.keeper, quick, a.engine, { a.model })
        accounts.load()
        assertThat(accounts.deleteAccount(PASSWORD)).isEqualTo(ok)
        testScheduler.advanceUntilIdle()
        assertThat(a.repo.status.value).isEqualTo(WebLinkStatus.NotLinked)
        assertThat(a.repo.notice.value).isNull()
        assertThat(accounts.state.value).isEqualTo(AccountState.SignedOut(linked = false))

        // The quiet ends with the deletion: a plain link that another device removes later still says so.
        a.link("Firefox on Linux")
        server.spaces.getValue(a.store.space()!!.spaceId).devices.remove(a.me)
        assertThat(a.repo.refresh()).isInstanceOf(WebLinkResult.Unlinked::class.java)
        assertThat(a.repo.notice.value).isEqualTo(WebLinkCopy.unlinkedFrom("Firefox on Linux"))
    }

    // -- This phone's own ending whose answer was lost (review C5): said as its own, never as another device's -----------------

    /** [a]'s link and account over [api] (the same files and library): a phone whose requests meet that network. */
    private fun aOver(api: SyncApi): Pair<WebLinkRepository, AccountRepository> {
        val repo = WebLinkRepository(api, a.store, a.keeper)
        return repo to AccountRepository(api, a.store, repo, a.keeper, quick, null, { a.model })
    }

    @Test fun `C5 - a sign-out whose answer was lost is said as this phone's own when the link ends`() = runTest {
        a.link() // a browser in the space: an unlink would name it
        aCreates()
        val (repo, accounts) = aOver(object : SyncApi by server {
            override suspend fun removeDevice(auth: DeviceAuth, spaceId: String, deviceId: String): SyncResult<Unit> {
                server.removeDevice(auth, spaceId, deviceId) // it lands...
                return SyncResult.Unreachable("answer lost") // ...and the answer never comes back
            }
        })
        accounts.load()
        assertThat(accounts.signOut()).isEqualTo(failed(AccountProblem.Offline))

        // The next read of the space finds this phone out: that is its own sign-out.
        assertThat(repo.refresh()).isInstanceOf(WebLinkResult.Unlinked::class.java)
        assertThat(repo.notice.value).isEqualTo(WebLinkCopy.SIGNED_OUT_HERE)
        assertThat(a.store.space()).isNull()
    }

    /** [a]'s account repository over [api], with [a]'s own link, files and mirror. */
    private suspend fun aAccountsOver(api: SyncApi) = AccountRepository(api, a.store, a.repo, a.keeper, quick, a.engine, { a.model }).also { it.load() }

    /** A Delete whose answer was lost: what the server did is [landed] (the whole deletion, or nothing at all). */
    private fun deleteAnswerLost(landed: Boolean) = object : SyncApi by server {
        override suspend fun accountDelete(auth: DeviceAuth, spaceId: String, body: AccountDeleteBody): SyncResult<Unit> {
            if (landed) server.accountDelete(auth, spaceId, body)
            return SyncResult.Unreachable("answer lost")
        }
    }

    /** The Worker deletes the account, then the space: a 5xx between the two leaves the space answering as a member. */
    private val deleteStopsHalfWay = object : SyncApi by server {
        override suspend fun accountDelete(auth: DeviceAuth, spaceId: String, body: AccountDeleteBody): SyncResult<Unit> {
            val name = server.spaces.getValue(spaceId).account!!
            server.accounts.remove(name)
            return SyncResult.Error(503, SyncErrorCode.UNAVAILABLE)
        }
    }

    @Test fun `M3 - a deletion whose answer was lost and whose space is gone says only what is sure`() = runTest {
        a.link()
        aCreates()
        val accounts = aAccountsOver(deleteAnswerLost(landed = true))
        assertThat(accounts.deleteAccount(PASSWORD)).isEqualTo(failed(AccountProblem.Offline))
        assertThat(server.accounts).isEmpty()

        // `401 revoked` is the same for a space that went with its account and a phone another device signed out.
        assertThat(a.repo.refresh()).isInstanceOf(WebLinkResult.Unlinked::class.java)
        assertThat(a.repo.notice.value).isEqualTo(WebLinkCopy.DELETE_UNSURE)
    }

    @Test fun `M3 - a deletion that never landed, then a sign-out by another device, is never said as done`() = runTest {
        a.link()
        aCreates()
        val accounts = aAccountsOver(deleteAnswerLost(landed = false))
        assertThat(accounts.deleteAccount(PASSWORD)).isEqualTo(failed(AccountProblem.Offline))
        assertThat(server.accounts).containsKey(NAME)

        // Another device signs this phone out before it read the space again.
        server.spaces.getValue(a.store.space()!!.spaceId).devices.remove(a.me)
        assertThat(a.repo.refresh()).isInstanceOf(WebLinkResult.Unlinked::class.java)
        assertThat(a.repo.notice.value).isEqualTo(WebLinkCopy.DELETE_UNSURE)
    }

    @Test fun `M3 - a deletion an account route showed never landed leaves no mark - a later sign-out is another device's`() = runTest {
        a.link()
        aCreates()
        val accounts = aAccountsOver(deleteAnswerLost(landed = false))
        assertThat(accounts.deleteAccount(PASSWORD)).isEqualTo(failed(AccountProblem.Offline))
        assertThat(a.repo.refresh()).isEqualTo(WebLinkResult.Ok) // the space, then GET /account: the account is there
        assertThat(a.file.saved!!.ending).isNull()

        server.spaces.getValue(a.store.space()!!.spaceId).devices.remove(a.me)
        assertThat(a.repo.refresh()).isInstanceOf(WebLinkResult.Unlinked::class.java)
        assertThat(a.repo.notice.value).isEqualTo(WebLinkCopy.SIGNED_OUT_ELSEWHERE)
    }

    @Test fun `M3 - a deletion that stopped half way is confirmed by the next mirror run - this phone leaves and says so`() = runTest {
        a.link()
        aCreates()
        a.sync()
        val sid = a.store.space()!!.spaceId
        val me = a.me
        val accounts = aAccountsOver(deleteStopsHalfWay)
        assertThat(accounts.deleteAccount(PASSWORD)).isNotEqualTo(ok)
        assertThat(server.accounts).isEmpty()
        assertThat(server.spaces).containsKey(sid) // the space still answers this phone as a member

        a.sync()
        assertThat(a.store.space()).isNull()
        assertThat(server.spaces.getValue(sid).devices).doesNotContainKey(me)
        assertThat(a.repo.notice.value).isEqualTo(WebLinkCopy.ACCOUNT_DELETED)
        accounts.load()
        assertThat(accounts.state.value).isEqualTo(AccountState.SignedOut(linked = false))
    }

    @Test fun `M3 - Delete again after one that stopped half way finishes it`() = runTest {
        a.link()
        aCreates()
        val sid = a.store.space()!!.spaceId
        val me = a.me
        assertThat(aAccountsOver(deleteStopsHalfWay).deleteAccount(PASSWORD)).isNotEqualTo(ok)

        // The account is gone, the space answers 404 no_account: the deletion is done, and this phone leaves the space.
        assertThat(a.accounts.deleteAccount(PASSWORD)).isEqualTo(ok)
        assertThat(a.store.space()).isNull()
        assertThat(server.spaces.getValue(sid).devices).doesNotContainKey(me)
        assertThat(a.state).isEqualTo(AccountState.SignedOut(linked = false))
    }

    @Test fun `M4 - a phone in an account's space by a code says it was signed out, even when the app started again`() = runTest {
        a.link()
        // Another device made the space an account's; this phone was never signed in (it is in by the code).
        val sid = a.store.space()!!.spaceId
        server.spaces.getValue(sid).account = "someone_else"
        assertThat(a.repo.refresh()).isEqualTo(WebLinkResult.Ok)
        assertThat(a.file.saved).isNull()

        // A fresh process (a background run): nothing held in memory.
        val keeper = AccountKeeper(a.file, a.store)
        val repo = WebLinkRepository(server, a.store, keeper)
        server.spaces.getValue(sid).devices.remove(a.me)
        assertThat(repo.refresh()).isInstanceOf(WebLinkResult.Unlinked::class.java)
        assertThat(repo.notice.value).isEqualTo(WebLinkCopy.SIGNED_OUT_ELSEWHERE)
    }

    @Test fun `C5 - a sign-out that never landed leaves no mark, and a later removal is not said as this phone's own`() = runTest {
        a.link()
        aCreates()
        val (repo, accounts) = aOver(object : SyncApi by server {
            override suspend fun removeDevice(auth: DeviceAuth, spaceId: String, deviceId: String): SyncResult<Unit> =
                SyncResult.Unreachable("offline") // never reached the server
        })
        accounts.load()
        assertThat(accounts.signOut()).isEqualTo(failed(AccountProblem.Offline))
        // A read of the space as its member: the sign-out never landed.
        assertThat(repo.refresh()).isEqualTo(WebLinkResult.Ok)

        // Later another device signs this phone out.
        server.spaces.getValue(a.store.space()!!.spaceId).devices.remove(a.me)
        assertThat(repo.refresh()).isInstanceOf(WebLinkResult.Unlinked::class.java)
        assertThat(repo.notice.value).isEqualTo(WebLinkCopy.SIGNED_OUT_ELSEWHERE)
    }

    // -- Your Stash after "Sign out of this phone" ---------------------------------------------------------------------------

    @Test fun `signing out of this phone shows signed out at once, while a mirror run still holds the mirror`() = runTest {
        a.link()
        aCreates()
        // A mirror run (Your Stash starts one each time it opens) waits on the network, holding the mirror.
        val entered = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        val slow = object : SyncApi by server {
            override suspend fun space(auth: DeviceAuth, spaceId: String): SyncResult<com.stash.core.data.weblink.SpaceInfo> {
                entered.complete(Unit)
                gate.await()
                return server.space(auth, spaceId)
            }
        }
        val engine = MirrorEngine(slow, a.store, a.repo, a.records, a.lib, { clock }, { "m_slowrun000000000" })
        val accounts = AccountRepository(server, a.store, a.repo, a.keeper, quick, engine, { a.model })
        accounts.load()
        assertThat(accounts.state.value).isInstanceOf(AccountState.SignedIn::class.java)
        val run = launch { engine.sync() }
        withContext(Dispatchers.Default) { withTimeout(5_000) { entered.await() } }

        val out = launch { accounts.signOut() }
        // The page shows the signed-out layout as soon as this phone is out, not once the run lets go of the mirror.
        val shown = withContext(Dispatchers.Default) { withTimeoutOrNull(5_000) { accounts.state.first { it is AccountState.SignedOut } } }
        gate.complete(Unit)
        out.join()
        run.join()
        assertThat(shown).isEqualTo(AccountState.SignedOut(linked = false))
        assertThat(accounts.state.value).isEqualTo(AccountState.SignedOut(linked = false))
        assertThat(engine.status.value.linked).isFalse()
    }

    // -- The account ended on another device: said as what happened, naming no device that did nothing ----------------------

    @Test fun `signed out everywhere on another device - this phone says it was signed out of its Stash`() = runTest {
        a.link() // a browser in the space: the old notice named it
        aCreates()
        assertThat(b.accounts.signIn(NAME, PASSWORD, byCode = false)).isEqualTo(ok)
        assertThat(a.accounts.signOutEverywhere(NEW_PASSWORD)).isEqualTo(ok)

        b.accounts.refresh()
        assertThat(b.state).isEqualTo(AccountState.SignedOut(linked = false))
        assertThat(b.repo.notice.value).isEqualTo(WebLinkCopy.SIGNED_OUT_ELSEWHERE)
    }

    @Test fun `the account deleted on another device - this phone says it was signed out of its Stash`() = runTest {
        a.link()
        aCreates()
        assertThat(b.accounts.signIn(NAME, PASSWORD, byCode = false)).isEqualTo(ok)
        assertThat(a.accounts.deleteAccount(PASSWORD)).isEqualTo(ok)

        b.accounts.refresh()
        assertThat(b.state).isEqualTo(AccountState.SignedOut(linked = false))
        assertThat(b.repo.notice.value).isEqualTo(WebLinkCopy.SIGNED_OUT_ELSEWHERE)
    }

    @Test fun `C5 - a wrong password leaves no mark of a deletion`() = runTest {
        aCreates()
        assertThat(a.accounts.deleteAccount("not the password!")).isEqualTo(failed(AccountProblem.Denied))
        assertThat(a.file.saved!!.ending).isNull()
    }

    @Test fun `the account page's facts come from the server - the choice, the code, the expiry`() = runTest {
        aCreates()
        b.accounts.signIn(NAME, PASSWORD, byCode = false)
        a.accounts.setSharing(true)
        a.accounts.saveRecoveryCode(AccountCrypto.newRecoveryCode())
        assertThat(b.signedIn.sharing).isFalse()
        assertThat(b.accounts.refresh()).isEqualTo(ok)
        assertThat(b.signedIn.sharing).isTrue()
        assertThat(b.signedIn.hasRecoveryCode).isTrue()
        assertThat(b.signedIn.expiresAt).isGreaterThan(0L)
        server.failNext("account", SyncResult.Error(503, SyncErrorCode.UNAVAILABLE))
        assertThat(b.accounts.refresh()).isEqualTo(failed(AccountProblem.Offline))
        assertThat(b.signedIn.sharing).isTrue() // what it knew stays
    }

    @Test fun `the stored account never prints its key`() {
        val key = AccountCrypto.newAccountKey()
        val next = AccountCrypto.newAccountKey()
        val pending = PendingKey(Base64Url.encode(next.pub), Base64Url.encode(next.pkcs8()), 1)
        val local = LocalAccount("listener_one", "s_AAECAwQFBgcICQoLDA0ODw", 1, Base64Url.encode(key.pub), Base64Url.encode(key.pkcs8()), pendingKey = pending)
        assertThat(local.toString()).doesNotContain(local.pkcs8)
        assertThat(local.toString()).doesNotContain(pending.pkcs8)
        assertThat(local.toString()).doesNotContain("listener_one")
        assertThat(pending.toString()).doesNotContain(pending.pkcs8)
    }

    // ------------------------------------------------------------------------------------------------ lost answers and old keys

    @Test fun `sign out everywhere whose answer was lost - the new key waits in the sealed record, and the space's next epoch makes it this phone's`() = runTest {
        aCreates()
        b.accounts.signIn(NAME, PASSWORD, byCode = false)
        server.failAfterNext("account-reset", SyncResult.Unreachable("lost"))
        assertThat(a.accounts.signOutEverywhere(NEW_PASSWORD)).isEqualTo(failed(AccountProblem.Offline))
        // The server took it; the phone never heard. The key it sent was stored before it went.
        val acc = server.accounts.getValue(NAME)
        assertThat(acc.keyEpoch).isEqualTo(2)
        val saved = a.file.saved!!
        assertThat(saved.keyEpoch).isEqualTo(1)
        assertThat(saved.pendingKey!!.pub).isEqualTo(acc.pub)
        assertThat(saved.pendingKey!!.forEpoch).isEqualTo(1)
        assertThat(saved.pendingKey!!.unanswered).isTrue()
        assertThat(a.signedIn.everywhereUnfinished).isTrue()

        // The next read of the space names key epoch 2: the waiting key is this phone's now, and it rotates with it.
        assertThat(a.repo.refresh()).isEqualTo(WebLinkResult.Ok)
        val now = a.file.saved!!
        assertThat(now.keyEpoch).isEqualTo(2)
        assertThat(now.pub).isEqualTo(acc.pub)
        assertThat(now.pendingKey).isNull()
        assertThat(now.recovery).isFalse()
        assertThat(server.lastRotate!!.accountEpoch).isEqualTo(2)
        val space = server.spaces.getValue(a.store.space()!!.spaceId)
        assertThat(AccountCrypto.openSpaceKey(space.envelopes.getValue(FakeSyncServer.ACCT to space.epoch), space.id, now.key()).k).isEqualTo(a.store.space()!!.k)
        a.accounts.load()
        assertThat(a.signedIn.everywhereUnfinished).isFalse()
        // And the account opens with the new password, to that same key.
        val c = Phone("Pixel 7")
        assertThat(c.accounts.signIn(NAME, NEW_PASSWORD, byCode = false)).isEqualTo(ok)
        assertThat(c.file.saved!!.pub).isEqualTo(now.pub)
    }

    @Test fun `after a lost sign-out answer, a new password and a new code seal the new key - never the old one`() = runTest {
        aCreates()
        server.failAfterNext("account-reset", SyncResult.Unreachable("lost"))
        assertThat(a.accounts.signOutEverywhere(NEW_PASSWORD)).isEqualTo(failed(AccountProblem.Offline))
        val newPub = server.accounts.getValue(NAME).pub
        // Before anything is sealed, the space is read: the waiting key is taken up, so it is the one sealed.
        assertThat(a.accounts.setPassword(THIRD_PASSWORD)).isEqualTo(ok)
        assertThat(a.file.saved!!.pub).isEqualTo(newPub)
        assertThat(a.accounts.saveRecoveryCode(RECOVERY)).isEqualTo(ok)
        val c = Phone("Pixel 7")
        assertThat(c.accounts.signIn(NAME, THIRD_PASSWORD, byCode = false)).isEqualTo(ok)
        assertThat(c.file.saved!!.pub).isEqualTo(newPub)
        assertThat(c.accounts.signOut()).isEqualTo(ok)
        assertThat(Phone("Pixel 8").accounts.signIn(NAME, RECOVERY, byCode = true)).isEqualTo(ok)
    }

    @Test fun `a second try after a lost answer sends the key that waits, never a second new one`() = runTest {
        aCreates()
        server.failAfterNext("account-reset", SyncResult.Unreachable("lost"))
        a.accounts.signOutEverywhere(NEW_PASSWORD)
        val first = a.file.saved!!.pendingKey!!.pub
        assertThat(a.accounts.signOutEverywhere(NEW_PASSWORD)).isEqualTo(ok)
        assertThat(server.lastReset!!.pub).isEqualTo(first)
        assertThat(server.accounts.getValue(NAME).pub).isEqualTo(first)
        assertThat(a.file.saved!!.pub).isEqualTo(first)
        assertThat(a.file.saved!!.keyEpoch).isEqualTo(server.accounts.getValue(NAME).keyEpoch)
        assertThat(a.file.saved!!.pendingKey).isNull()
        assertThat(Phone("Pixel 7").accounts.signIn(NAME, NEW_PASSWORD, byCode = false)).isEqualTo(ok)
    }

    @Test fun `half a sign-out (the account has the new key, the space not yet) - no device seals a key into a vault until it is finished`() = runTest {
        aCreates()
        b.accounts.signIn(NAME, PASSWORD, byCode = false)
        // The Worker fails after the account took the key (5xx): the phone keeps the key waiting.
        server.failNext("account-reset", SyncResult.Error(503, SyncErrorCode.UNAVAILABLE))
        assertThat(a.accounts.signOutEverywhere(NEW_PASSWORD)).isEqualTo(failed(AccountProblem.Offline))
        val waiting = a.file.saved!!.pendingKey!!
        server.resetAccountHalfOnly(NAME, pub = waiting.pub)
        val vault = server.accounts.getValue(NAME).vaultPw
        a.repo.refresh()
        assertThat(a.file.saved!!.pendingKey).isEqualTo(waiting) // the space still names epoch 1: it keeps waiting
        // The phone that sent it is told to finish; the other phone is told it is under way. Nothing is sealed.
        assertThat(a.accounts.setPassword(THIRD_PASSWORD)).isEqualTo(failed(AccountProblem.EverywhereUnfinished))
        assertThat(b.accounts.setPassword(THIRD_PASSWORD)).isEqualTo(failed(AccountProblem.HalfSignedOut))
        assertThat(b.accounts.saveRecoveryCode(RECOVERY)).isEqualTo(failed(AccountProblem.HalfSignedOut))
        assertThat(server.accounts.getValue(NAME).vaultPw).isEqualTo(vault)
        assertThat(server.calls).doesNotContain("account-password")
        assertThat(server.calls).doesNotContain("account-recovery")
        // Run again, it finishes with the same key.
        assertThat(a.accounts.signOutEverywhere(NEW_PASSWORD)).isEqualTo(ok)
        assertThat(server.accounts.getValue(NAME).pub).isEqualTo(waiting.pub)
        assertThat(a.file.saved!!.pub).isEqualTo(waiting.pub)
        assertThat(server.spaces.getValue(a.store.space()!!.spaceId).devices.keys).containsExactly(a.me)
        assertThat(Phone("Pixel 7").accounts.signIn(NAME, NEW_PASSWORD, byCode = false)).isEqualTo(ok)
    }

    @Test fun `a definite refusal drops the waiting key, a busy server keeps it`() = runTest {
        aCreates()
        server.failNext("account-reset", SyncResult.Error(429, SyncErrorCode.WAIT, body = kotlinx.serialization.json.buildJsonObject { put("retryAfter", kotlinx.serialization.json.JsonPrimitive(30)) }))
        assertThat(a.accounts.signOutEverywhere(NEW_PASSWORD)).isEqualTo(failed(AccountProblem.Wait(30)))
        val waiting = a.file.saved!!.pendingKey
        assertThat(waiting).isNotNull()
        server.failNext("account-reset", SyncResult.Error(400, SyncErrorCode.BAD_REQUEST))
        assertThat(a.accounts.signOutEverywhere(NEW_PASSWORD)).isEqualTo(failed(AccountProblem.Unfinished))
        assertThat(server.lastReset!!.pub).isEqualTo(waiting!!.pub) // the second try sent the same key
        assertThat(a.file.saved!!.pendingKey).isNull()
        assertThat(a.signedIn.everywhereUnfinished).isFalse()
        assertThat(a.file.saved!!.keyEpoch).isEqualTo(1)
        // Nothing changed on the server, and the old key still works for everything.
        assertThat(a.accounts.setPassword(THIRD_PASSWORD)).isEqualTo(ok)
        assertThat(b.accounts.signIn(NAME, THIRD_PASSWORD, byCode = false)).isEqualTo(ok)
    }

    @Test fun `a refusal after an unanswered try keeps the waiting key - the try that went unanswered may have landed`() = runTest {
        aCreates()
        // A 5xx: the server may have done its work. The key waits, marked.
        server.failNext("account-reset", SyncResult.Error(503, SyncErrorCode.UNAVAILABLE))
        assertThat(a.accounts.signOutEverywhere(NEW_PASSWORD)).isEqualTo(failed(AccountProblem.Offline))
        val waiting = a.file.saved!!.pendingKey!!
        assertThat(waiting.unanswered).isTrue()
        // A refusal now does not drop it: the unanswered try may be the one the account holds.
        server.failNext("account-reset", SyncResult.Error(400, SyncErrorCode.BAD_REQUEST))
        assertThat(a.accounts.signOutEverywhere(NEW_PASSWORD)).isEqualTo(failed(AccountProblem.Unfinished))
        assertThat(a.file.saved!!.pendingKey!!.pub).isEqualTo(waiting.pub)
        // And the next try that gets through finishes with that same key.
        assertThat(a.accounts.signOutEverywhere(NEW_PASSWORD)).isEqualTo(ok)
        assertThat(server.accounts.getValue(NAME).pub).isEqualTo(waiting.pub)
        assertThat(a.file.saved!!.pub).isEqualTo(waiting.pub)
        assertThat(a.file.saved!!.pendingKey).isNull()
    }

    @Test fun `an old key with nothing waiting - this phone shows as a member with Sign in, seals nothing, and signing in takes the new key`() = runTest {
        aCreates()
        server.failAfterNext("account-reset", SyncResult.Unreachable("lost"))
        a.accounts.signOutEverywhere(NEW_PASSWORD)
        // As a build from before the waiting key would have it: the key sent is nowhere on this phone.
        a.keeper.update { it.copy(pendingKey = null) }
        val vault = server.accounts.getValue(NAME).vaultPw
        assertThat(a.repo.refresh()).isEqualTo(WebLinkResult.Failed(WebLinkCopy.SIGN_IN_TO_SYNC))
        assertThat(a.file.saved!!.stale).isTrue()
        assertThat(server.calls).doesNotContain("rotate")
        a.accounts.load()
        assertThat(a.state).isEqualTo(AccountState.Member(NAME, oldKey = true))
        assertThat(a.accounts.setPassword(THIRD_PASSWORD)).isEqualTo(failed(AccountProblem.OldKey))
        assertThat(a.accounts.saveRecoveryCode(RECOVERY)).isEqualTo(failed(AccountProblem.OldKey))
        assertThat(a.accounts.signOutEverywhere(THIRD_PASSWORD)).isEqualTo(failed(AccountProblem.OldKey))
        assertThat(server.accounts.getValue(NAME).vaultPw).isEqualTo(vault)
        // Signing in on it (it is one of the devices already) takes the account's key, and then it rotates.
        assertThat(a.accounts.signIn(NAME, NEW_PASSWORD, byCode = false)).isEqualTo(ok)
        val now = a.file.saved!!
        assertThat(now.stale).isFalse()
        assertThat(now.keyEpoch).isEqualTo(2)
        assertThat(now.pub).isEqualTo(server.accounts.getValue(NAME).pub)
        assertThat(a.signedIn.name).isEqualTo(NAME)
        assertThat(server.lastRotate!!.accountEpoch).isEqualTo(2)
        assertThat(server.spaces.getValue(now.spaceId).rotationDue).isFalse()
    }

    @Test fun `an account file that can't be read just now is not signed out, and is read again next time`() = runTest {
        aCreates()
        a.file.failLoads = 1
        val again = a.restarted()
        again.load()
        assertThat(again.state.value).isEqualTo(AccountState.Unreadable)
        again.load()
        assertThat(again.state.value).isInstanceOf(AccountState.SignedIn::class.java)
        // A link refresh doesn't fail over it either (the account's part is looked at on the next read).
        a.file.failLoads = 1
        assertThat(WebLinkRepository(server, a.store, AccountKeeper(a.file, a.store)).refresh()).isEqualTo(WebLinkResult.Ok)
        // An action on it says it didn't finish (never a crash), and the next read finds the account.
        a.file.failLoads = 1
        val third = a.restarted()
        assertThat(third.passwordNoticeShown()).isEqualTo(failed(AccountProblem.Unfinished))
        assertThat(third.state.value).isInstanceOf(AccountState.SignedIn::class.java)
        assertThat(a.file.saved).isNotNull()
    }

    // ------------------------------------------------------------------------------------------------ the server said yes

    @Test fun `a join whose answer was lost keeps this device, and the next try is answered member and adopted - no second device`() = runTest {
        aCreates()
        val spaceId = a.store.space()!!.spaceId
        server.failAfterNext("join-ticket", SyncResult.Unreachable("lost"))
        assertThat(b.accounts.signIn(NAME, PASSWORD, byCode = false)).isEqualTo(failed(AccountProblem.Offline))
        val kept = b.store.id!!.deviceId
        assertThat(server.spaces.getValue(spaceId).devices.keys).containsExactly(a.me, kept)
        assertThat(b.state).isEqualTo(AccountState.SignedOut(linked = false))
        assertThat(b.accounts.signIn(NAME, PASSWORD, byCode = false)).isEqualTo(ok)
        assertThat(b.me).isEqualTo(kept)
        assertThat(server.spaces.getValue(spaceId).devices.keys).containsExactly(a.me, kept)
        assertThat(b.store.space()!!.spaceId).isEqualTo(spaceId)
        assertThat(b.signedIn.name).isEqualTo(NAME)

        // A server error after the join (5xx) is the same: the device stays and is adopted.
        val c = Phone("Pixel 7")
        server.failAfterNext("join-ticket", SyncResult.Error(503, SyncErrorCode.UNAVAILABLE))
        assertThat(c.accounts.signIn(NAME, PASSWORD, byCode = false)).isEqualTo(failed(AccountProblem.Offline))
        val third = c.store.id!!.deviceId
        assertThat(c.accounts.signIn(NAME, PASSWORD, byCode = false)).isEqualTo(ok)
        assertThat(c.me).isEqualTo(third)
        assertThat(server.spaces.getValue(spaceId).devices.keys).containsExactly(a.me, kept, third)
    }

    @Test fun `a join the server took is stored even when the caller is cancelled right then`() = runTest {
        aCreates()
        b.file.yieldOnSave = true
        lateinit var job: kotlinx.coroutines.Job
        server.afterOk = { route -> if (route == "join-ticket") job.cancel() }
        job = launch { b.accounts.signIn(NAME, PASSWORD, byCode = false) }
        job.join()
        assertThat(job.isCancelled).isTrue()
        assertThat(b.store.space()!!.spaceId).isEqualTo(a.store.space()!!.spaceId)
        assertThat(b.file.saved!!.spaceId).isEqualTo(a.store.space()!!.spaceId)
    }

    @Test fun `a sign-up the server took is stored even when the caller is cancelled right then`() = runTest {
        a.file.yieldOnSave = true
        lateinit var job: kotlinx.coroutines.Job
        server.afterOk = { route -> if (route == "account-create") job.cancel() }
        job = launch { a.accounts.create(NAME, PASSWORD, false) }
        job.join()
        assertThat(job.isCancelled).isTrue()
        assertThat(a.file.saved!!.name).isEqualTo(NAME)
        assertThat(a.store.space()!!.spaceId).isEqualTo(server.accounts.getValue(NAME).spaceId)
    }

    @Test fun `a sign out everywhere the server took is stored even when the caller is cancelled right then`() = runTest {
        aCreates()
        a.file.yieldOnSave = true
        lateinit var job: kotlinx.coroutines.Job
        server.afterOk = { route -> if (route == "account-reset") job.cancel() }
        job = launch { a.accounts.signOutEverywhere(NEW_PASSWORD) }
        job.join()
        assertThat(job.isCancelled).isTrue()
        val saved = a.file.saved!!
        assertThat(saved.keyEpoch).isEqualTo(2)
        assertThat(saved.pub).isEqualTo(server.accounts.getValue(NAME).pub)
        assertThat(saved.pendingKey).isNull()
    }

    @Test fun `no new Argon2id run starts while one left behind is still finishing`() = runTest {
        aCreates()
        val gate = java.util.concurrent.CountDownLatch(1)
        val runs = java.util.concurrent.atomic.AtomicInteger()
        val held = Argon2id { pw, salt, m, t, p, n ->
            runs.incrementAndGet()
            gate.await()
            quick.hash(pw, salt, m, t, p, n)
        }
        val repo = AccountRepository(server, b.store, b.repo, b.keeper, held, null, { "Pixel 6" }, deriveLimitMs = 200)
        val onDefault: suspend (suspend () -> AccountResult) -> AccountResult = { block -> kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) { block() } }
        assertThat(onDefault { repo.signIn(NAME, PASSWORD, byCode = false) }).isEqualTo(failed(AccountProblem.TooSlow))
        assertThat(repo.deriveRunning).isTrue()
        server.calls.clear()
        assertThat(onDefault { repo.signIn(NAME, PASSWORD, byCode = false) }).isEqualTo(failed(AccountProblem.StillWorking))
        assertThat(runs.get()).isEqualTo(1) // no second 64 MiB on top of the first
        assertThat(server.calls).containsExactly("account-start")
        // Once the first has ended, a new try runs.
        gate.countDown()
        val until = System.currentTimeMillis() + 5_000
        while (repo.deriveRunning && System.currentTimeMillis() < until) Thread.sleep(10)
        assertThat(repo.deriveRunning).isFalse()
        assertThat(onDefault { repo.signIn(NAME, PASSWORD, byCode = false) }).isEqualTo(ok)
        assertThat(runs.get()).isEqualTo(2)
    }

    private companion object {
        const val NAME = "listener_one"
        const val PASSWORD = "correct horse battery staple"
        const val NEW_PASSWORD = "a longer passphrase, with a comma"
        const val THIRD_PASSWORD = "yet another sentence to remember"
        const val RECOVERY = "K7QF-3M2X-TZ2H-AWJD-4RNC-6VPA"
    }
}
