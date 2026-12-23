package com.stash.data.download.lossless.tidal

import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Test

/**
 * The refresh policy of [TidalAccountStore], on an in-memory record and a fake exchange (nothing here waits in real
 * time, and no DataStore is involved): when an access token is replaced, what a refusal does, what an unreachable
 * add-on does, and that a rotated refresh token is the one kept.
 */
class TidalAccountStoreTest {

    private class Memory(initial: StoredTidalAccount? = null) : TidalAccountPersistence {
        val state = MutableStateFlow(initial)
        override val changes = state
        override suspend fun read() = state.value
        override suspend fun write(account: StoredTidalAccount?) { state.value = account }
    }

    private class FakeExchange(var next: TidalExchange) : TidalTokenExchange {
        val asked = mutableListOf<String>()
        override suspend fun exchange(refreshToken: String): TidalExchange { asked += refreshToken; return next }
    }

    private fun granted(access: String, exp: Long, refresh: String? = null) =
        TidalExchange.Granted(access, exp, refresh, userId = 7, country = "DE", quality = "LOSSLESS")

    private fun stored(access: String = "a1", exp: Long = 10_000, minted: Long = 1_000, paused: Long = 0) =
        StoredTidalAccount("r1", access, exp, minted, userId = 7, country = "DE", pausedUntil = paused)

    private var now = 5_000L
    private fun store(mem: Memory, ex: FakeExchange) = TidalAccountStore(mem, ex) { now }

    @Test fun `a good access token is used as it is, with no exchange`() = runBlocking<Unit> {
        val ex = FakeExchange(TidalExchange.Unavailable)
        val s = store(Memory(stored()), ex)
        assertThat(s.usable(now)!!.token).isEqualTo("a1")
        assertThat(ex.asked).isEmpty()
    }

    @Test fun `an access token about to expire is replaced, and a rotated refresh token is the one kept`() = runBlocking<Unit> {
        val mem = Memory(stored(exp = now + 60))
        val ex = FakeExchange(granted("a2", now + 14_400, refresh = "r2"))
        val s = store(mem, ex)
        assertThat(s.usable(now)!!.token).isEqualTo("a2")
        assertThat(ex.asked).containsExactly("r1")
        assertThat(mem.state.value!!.refresh).isEqualTo("r2")
        // Next call: the new one is good, nothing asked.
        assertThat(s.usable(now + 10)!!.token).isEqualTo("a2")
        assertThat(ex.asked).hasSize(1)
    }

    @Test fun `without a rotation the refresh token stays as it was`() = runBlocking<Unit> {
        val mem = Memory(stored(exp = now - 1))
        store(mem, FakeExchange(granted("a2", now + 14_400))).usable(now)
        assertThat(mem.state.value!!.refresh).isEqualTo("r1")
    }

    @Test fun `a refused refresh token pauses the account, then it is tried again`() = runBlocking<Unit> {
        val mem = Memory(stored(exp = now - 1))
        val ex = FakeExchange(TidalExchange.Refused)
        val s = store(mem, ex)
        assertThat(s.usable(now)).isNull()
        assertThat(mem.state.value!!.pausedUntil).isEqualTo(now + TidalAccountStore.PAUSE_SEC)
        // Paused: nothing is asked, the pool answers.
        assertThat(s.usable(now + 60)).isNull()
        assertThat(ex.asked).hasSize(1)
        // After the pause, one more try, and a token that works again is used.
        ex.next = granted("a2", now + 2_000 + 14_400)
        assertThat(s.usable(now + TidalAccountStore.PAUSE_SEC + 1)!!.token).isEqualTo("a2")
    }

    @Test fun `an unreachable add-on is not a refusal and is not asked again for a minute`() = runBlocking<Unit> {
        val mem = Memory(stored(exp = now - 1))
        val ex = FakeExchange(TidalExchange.Unavailable)
        val s = store(mem, ex)
        assertThat(s.usable(now)).isNull()
        assertThat(mem.state.value!!.pausedUntil).isEqualTo(0L)
        assertThat(s.usable(now + 30)).isNull()
        assertThat(ex.asked).hasSize(1)
        ex.next = granted("a2", now + 14_400)
        assertThat(s.usable(now + TidalAccountStore.UNREACHABLE_BACKOFF_SEC)!!.token).isEqualTo("a2")
    }

    @Test fun `a stale access token the add-on refused is replaced, not held against the account`() = runBlocking<Unit> {
        val mem = Memory(stored(minted = now - 3_600))
        val ex = FakeExchange(granted("a2", now + 14_400))
        val s = store(mem, ex)
        s.markRejected("a1")
        assertThat(mem.state.value!!.pausedUntil).isEqualTo(0L)
        assertThat(s.usable(now)!!.token).isEqualTo("a2")
    }

    @Test fun `an access token refused right after it was issued pauses the account`() = runBlocking<Unit> {
        val mem = Memory(stored(minted = now - 10))
        val s = store(mem, FakeExchange(Unexpected))
        s.markRejected("a1")
        assertThat(mem.state.value!!.pausedUntil).isEqualTo(now + TidalAccountStore.PAUSE_SEC)
    }

    @Test fun `a refusal of an access token that was already replaced changes nothing`() = runBlocking<Unit> {
        val mem = Memory(stored(access = "a2", minted = now - 10))
        store(mem, FakeExchange(Unexpected)).markRejected("a1")
        assertThat(mem.state.value).isEqualTo(stored(access = "a2", minted = now - 10))
    }

    @Test fun `connecting keeps the pasted refresh token unless Tidal rotated it, and disconnecting forgets everything`() = runBlocking<Unit> {
        val mem = Memory()
        val s = store(mem, FakeExchange(Unexpected))
        s.connect("pasted", granted("a1", now + 14_400))
        assertThat(mem.state.value!!.refresh).isEqualTo("pasted")
        s.connect("pasted", granted("a1", now + 14_400, refresh = "rotated"))
        assertThat(mem.state.value!!.refresh).isEqualTo("rotated")
        s.clear()
        assertThat(mem.state.value).isNull()
        assertThat(s.usable(now)).isNull()
    }

    @Test fun `a plan that lapsed since connecting pauses the account`() = runBlocking<Unit> {
        val mem = Memory(stored(exp = now - 1))
        assertThat(store(mem, FakeExchange(TidalExchange.NoLossless)).usable(now)).isNull()
        assertThat(mem.state.value!!.pausedUntil).isGreaterThan(now)
    }

    private companion object {
        /** An exchange that must not be asked. */
        val Unexpected: TidalExchange = TidalExchange.Unavailable
    }
}
