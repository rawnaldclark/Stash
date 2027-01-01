package com.stash.core.data.weblink.account

import com.google.common.truth.Truth.assertThat
import com.stash.core.data.weblink.DeviceAuth
import com.stash.core.data.weblink.FakeSyncServer
import com.stash.core.data.weblink.InMemoryWebLinkStore
import com.stash.core.data.weblink.SyncCrypto
import com.stash.core.data.weblink.SyncResult
import com.stash.core.data.weblink.WebLinkRepository
import com.stash.core.data.weblink.mirror.FakeMirrorLibrary
import com.stash.core.data.weblink.mirror.MirrorEngine
import com.stash.core.data.weblink.mirror.MirrorLibrary
import com.stash.core.data.weblink.mirror.MirrorOp
import com.stash.core.data.weblink.mirror.MirrorRun
import com.stash.core.data.weblink.mirror.MirrorStore
import com.stash.core.data.weblink.mirror.MirrorWire
import com.stash.core.model.weblink.Hlc

/** Phones of one account on one [FakeSyncServer] (tests), for what a restored backup does: each can start again as its app does. */
class AccountPhones {
    val server = FakeSyncServer()
    private var clock = 3_000_000L
    private val quick = Argon2id { pw, salt, m, t, p, n -> SyncCrypto.sha256(pw + salt + "$m|$t|$p".toByteArray()).copyOf(n) }

    private class MemoryAccountStore : AccountStore {
        var saved: LocalAccount? = null
        override suspend fun load(): LocalAccount? = saved
        override suspend fun save(account: LocalAccount) { saved = account }
        override suspend fun clear() { saved = null }
    }

    /** One phone: its sign-in lasts, and its app reads [lib] and [records] afresh at each [start]. */
    inner class Phone<L : MirrorLibrary, R : MirrorStore>(private val model: String, var lib: L, var records: R) {
        private val store = InMemoryWebLinkStore()
        private val keeper = AccountKeeper(MemoryAccountStore(), store)
        private val repo = WebLinkRepository(server, store, keeper)
        private var minted = 0

        /** "Include likes from Spotify and YouTube" on this phone. */
        var include = true
        lateinit var engine: MirrorEngine
            private set
        lateinit var accounts: AccountRepository
            private set
        val spaceId: String get() = store.sp!!.spaceId

        init { start() }

        fun start() {
            engine = MirrorEngine(
                server, store, repo, records, lib, { clock }, { "m_${model.filter { it.isLetterOrDigit() }}%05d".format(++minted).padEnd(18, '0').take(18) },
                includeExternalLikes = { include },
            )
            accounts = AccountRepository(server, store, repo, keeper, quick, engine, { model })
        }

        suspend fun sync(): MirrorRun = engine.sync().also { clock += 1_000 }

        suspend fun creates() {
            assertThat(accounts.create(NAME, PASSWORD, false)).isEqualTo(AccountResult.Ok)
            sync()
        }

        suspend fun signsIn() {
            assertThat(accounts.signIn(NAME, PASSWORD, byCode = false)).isEqualTo(AccountResult.Ok)
            accounts.firstSync()
        }

        /** This one is a computer: the account's settings say from now on which list each of its copies was taken from. */
        suspend fun namesCopies(from: Map<String, String>) {
            val sp = store.sp!!
            val id = store.id!!
            val slot = server.spaces.getValue(sp.spaceId).config!!
            val key = SyncCrypto.dataKey(sp.keyFor(slot.env.e)!!, sp.spaceId)
            val was = MirrorWire.readConfig(SyncCrypto.open(key, sp.spaceId, SyncCrypto.Place.CONFIG, slot.env))
            val now = MirrorWire.configJson(was.copy(at = Hlc(was.at.wall + 1, 0, id.deviceId), from = from))
            val env = SyncCrypto.seal(key, sp.spaceId, slot.env.e, SyncCrypto.Place.CONFIG, now)
            assertThat(server.putConfig(DeviceAuth(id.deviceId, id.token), sp.spaceId, env, slot.serverAt)).isInstanceOf(SyncResult.Ok::class.java)
        }

        /** Every op this phone wrote that is still in the log, in order. */
        suspend fun sent(): List<MirrorOp> {
            val sp = store.space()!!
            return server.spaces.getValue(sp.spaceId).log.filter { it.device == store.identity()!!.deviceId }.flatMap {
                MirrorWire.readOps(SyncCrypto.open(SyncCrypto.dataKey(sp.keyFor(it.env.e)!!, sp.spaceId), sp.spaceId, SyncCrypto.Place.LOG, it.env)).ops
            }
        }
    }

    /** Each syncs [n] times, in turn. */
    suspend fun rounds(vararg phones: Phone<*, *>, n: Int = 2) = repeat(n) { for (p in phones) p.sync() }

    companion object {
        const val NAME = "listener_one"
        const val PASSWORD = "correct horse battery staple"
    }
}

/** The playlists here, short: each its name and its songs' titles. */
internal fun FakeMirrorLibrary.shown(): List<String> = playlists.values.map { p -> "${p.name} ${p.items.map { it.title }}" }
