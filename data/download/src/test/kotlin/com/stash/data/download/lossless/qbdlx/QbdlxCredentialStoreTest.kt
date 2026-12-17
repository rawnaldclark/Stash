package com.stash.data.download.lossless.qbdlx

import android.content.Context
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import com.stash.core.auth.crypto.LoginSeal
import com.stash.data.download.lossless.FakeKeystore
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * DataStore-backed unit tests for [QbdlxCredentialStore] — now a store for ONE
 * credential: the user's own connected Qobuz account.
 *
 * Robolectric + ApplicationProvider + a real temp DataStore. The
 * preferencesDataStore delegate is a single per-process instance, so persisted
 * login/pasted state leaks between tests unless wiped — clear it in @Before so
 * each test starts from a clean store. The live Qobuz web scrape is injected via
 * the [QobuzWebCredentials] seam, so nothing here touches the network.
 */
@RunWith(RobolectricTestRunner::class)
class QbdlxCredentialStoreTest {

    private val ctx = ApplicationProvider.getApplicationContext<Context>()

    private val phone = FakeKeystore()

    private fun store(creds: QobuzWebCreds? = QobuzWebCreds("712109809", "web-secret")) =
        QbdlxCredentialStore(ctx, { creds }, phone.seal)

    @Before
    fun setUp() {
        runBlocking { store().clearPersistedForTest() }
    }

    @Test
    fun `hasLogin reflects the connected account`() = runTest {
        val s = store()
        assertThat(s.hasLogin.first()).isFalse()
        s.setUserCredential("tok", "798273057", "sec", email = "me@x")
        assertThat(s.hasLogin.first()).isTrue()
        assertThat(s.loginLive()).isTrue()
        assertThat(s.connectedEmail()).isEqualTo("me@x")
        s.markDead("tok")
        assertThat(s.loginLive()).isFalse()
        s.clearUserCredential()
        assertThat(s.hasLogin.first()).isFalse()
        assertThat(s.connectedEmail()).isNull()
    }

    @Test
    fun `hasLogin is true for a pasted token awaiting migration`() = runTest {
        val s = store()
        assertThat(s.hasLogin.first()).isFalse()
        s.setPastedToken("legacy")
        assertThat(s.hasLogin.first()).isTrue()
    }

    @Test
    fun `recordAlive clears the dead flag`() = runTest {
        val s = store()
        s.setUserCredential("tok", "798273057", "sec", email = "me@x")
        s.markDead("tok")
        assertThat(s.loginLive()).isFalse()
        s.recordAlive("tok")
        assertThat(s.loginLive()).isTrue()
    }

    @Test
    fun `a cooled login is retried once DEAD_COOLDOWN_MS has elapsed`() = runTest {
        var now = 1_000L
        val s = store().also { it.clock = { now } }
        s.setUserCredential("tok", "798273057", "sec", email = "me@x")
        s.markDead("tok")
        assertThat(s.loginLive()).isFalse()
        now += QbdlxCredentialStore.DEAD_COOLDOWN_MS + 1
        assertThat(s.loginLive()).isTrue()   // transient 401 must not disconnect anyone
    }

    /**
     * The whole point of [QbdlxCredentialStore.signingFor]: a Qobuz token only
     * returns full FLAC when signed with the app_id/secret it was minted under,
     * so the connected account's OWN stored pair is what signs its requests.
     */
    @Test
    fun `a connected account signs with its own stored pair`() = runTest {
        val s = store()
        s.setUserCredential("myAccount", "712109809", "589be88e4538daea11f509d29e4a23b1", email = "me@x")
        val signing = s.signingFor("myAccount")
        assertThat(signing.appId).isEqualTo("712109809")
        assertThat(signing.appSecret).isEqualTo("589be88e4538daea11f509d29e4a23b1")
    }

    /**
     * Reachable when the account is disconnected or swapped mid-resolve: the router
     * captured one token and the client re-reads another. Throwing beats returning an
     * empty pair, which would spend a doomed round-trip and log a misleading auth 401.
     */
    @Test
    fun `signing a token that is not the connected account throws instead of signing blank`() = runTest {
        val s = store()
        s.setUserCredential("myAccount", "712109809", "589be88e4538daea11f509d29e4a23b1", email = "me@x")
        val thrown = runCatching { s.signingFor("some-other-token") }.exceptionOrNull()
        assertThat(thrown).isInstanceOf(QbdlxAuthException::class.java)
        assertThat((thrown as QbdlxAuthException).status).isEqualTo(401)
    }

    /**
     * The shipped pool cached its raw `token:country,…` string — plaintext
     * third-party Qobuz tokens — under `cached_pool`, and pinned one of them under
     * `pinned_token`. Deleting the pool's CODE left both on every upgrading
     * device, written by nothing, read by nothing and removed by nothing. The
     * first load has to take them off the disk. Keys are spelled out literally
     * here on purpose: this asserts against what is actually in the file.
     */
    @Test
    fun `the removed pool's cached tokens are purged from disk on the first load`() = runTest {
        val poolKey = stringPreferencesKey("cached_pool")
        val pinnedKey = stringPreferencesKey("pinned_token")
        val s = store()
        s.dataStoreForTest.edit { it[poolKey] = "tok-a:FR,tok-b:US"; it[pinnedKey] = "tok-a" }

        assertThat(s.loginCredential()).isNull()

        val raw = s.dataStoreForTest.data.first()
        assertThat(raw.contains(poolKey)).isFalse()
        assertThat(raw.contains(pinnedKey)).isFalse()
    }

    @Test
    fun `a pasted token is migrated using the scraped web pair`() = runTest {
        store().setPastedToken("pasted-tok")
        val s = store()
        assertThat(s.loginCredential())
            .isEqualTo(QbdlxLoginCredential("pasted-tok", "712109809", "web-secret"))
        assertThat(s.connectedEmail()).isNull()
        s.clearUserCredential()
        assertThat(store().loginCredential()).isNull()   // the pasted key was consumed
    }

    @Test
    fun `migration is skipped and the pasted token kept when the scrape fails`() = runTest {
        store().setPastedToken("pasted-tok")
        assertThat(store(creds = null).loginCredential()).isNull()
        assertThat(store().hasLogin.first()).isTrue()    // key survives for the next attempt
    }

    @Test
    fun `a token pasted after the store has loaded is migrated on the next read`() = runTest {
        val s = store()
        assertThat(s.loginCredential()).isNull()          // loginLoaded = true, nothing to migrate
        s.setPastedToken("late-paste")
        assertThat(s.loginCredential()?.token).isEqualTo("late-paste")
        assertThat(s.loginLive()).isTrue()
    }

    /**
     * The first [QbdlxCredentialStore.loginCredential] of a process often runs in a
     * cancellable coroutine (a search-row prefetch, a stream resolve a skip cuts
     * short). Its load is cached for the life of the process, so a read that failed
     * must not be cached as "no account": that hid a paid account until restart.
     */
    @Test
    fun `a failed first read is not cached as no account`() = runTest {
        store().setUserCredential("tok", "798273057", "sec", email = "me@x")
        val s = store()
        val realRead = s.readCredentials
        s.readCredentials = { throw IOException("transient DataStore read failure") }

        assertThat(s.loginCredential()).isNull()

        s.readCredentials = realRead
        assertThat(s.loginCredential()).isEqualTo(QbdlxLoginCredential("tok", "798273057", "sec"))
        assertThat(s.loginLive()).isTrue()
    }

    @Test
    fun `a cancelled first read propagates and is not cached as no account`() = runTest {
        store().setUserCredential("tok", "798273057", "sec", email = "me@x")
        val s = store()
        val realRead = s.readCredentials
        s.readCredentials = { throw CancellationException("prefetch dropped") }

        val thrown = runCatching { s.loginCredential() }.exceptionOrNull()
        assertThat(thrown).isInstanceOf(CancellationException::class.java)

        s.readCredentials = realRead
        assertThat(s.loginCredential()).isEqualTo(QbdlxLoginCredential("tok", "798273057", "sec"))
    }

    @Test
    fun `nothing of the account is readable on disk`() = runTest {
        store().setUserCredential("tok", "798273057", "sec", email = "me@x")
        val raw = store().dataStoreForTest.data.first()
        for (key in listOf("login_token", "login_app_secret", "login_email")) {
            assertThat(raw[stringPreferencesKey(key)]).startsWith(LoginSeal.MARK)
        }
    }

    @Test
    fun `an account an older version saved readable stays connected and is sealed`() = runTest {
        val saved = mapOf("login_token" to "tok", "login_app_secret" to "sec", "login_email" to "me@x")
        store().dataStoreForTest.edit { p ->
            saved.forEach { (k, v) -> p[stringPreferencesKey(k)] = v }
            p[stringPreferencesKey("login_app_id")] = "798273057"
        }
        assertThat(store().loginCredential()).isEqualTo(QbdlxLoginCredential("tok", "798273057", "sec"))
        store().sealSaved()
        val raw = store().dataStoreForTest.data.first()
        saved.keys.forEach { assertThat(raw[stringPreferencesKey(it)]).startsWith(LoginSeal.MARK) }
        val after = store()
        assertThat(after.loginCredential()).isEqualTo(QbdlxLoginCredential("tok", "798273057", "sec"))
        assertThat(after.connectedEmail()).isEqualTo("me@x")
        assertThat(after.hasLogin.first()).isTrue()
    }

    @Test
    fun `a Keystore that is not answering never disconnects the account`() = runTest {
        store().setUserCredential("tok", "798273057", "sec", email = "me@x")
        val s = store()
        phone.down = true
        assertThat(s.loginCredential()).isNull()
        assertThat(s.hasLogin.first()).isTrue()
        s.rejectLogin("tok") // must not read as a migrated token and clear it
        phone.down = false
        assertThat(s.loginCredential()).isEqualTo(QbdlxLoginCredential("tok", "798273057", "sec"))
    }

    @Test
    fun `an account sealed with a key the phone lost is not connected`() = runTest {
        store().setUserCredential("tok", "798273057", "sec", email = "me@x")
        phone.key = 0x11
        val s = store()
        assertThat(s.hasLogin.first()).isFalse()
        assertThat(s.loginCredential()).isNull()
    }

    @Test
    fun `rejectLogin clears a migrated pasted token but only cools a real account`() = runTest {
        val s = store()
        s.setUserCredential("tok", "712109809", "web-secret", email = null)   // no email = migrated paste
        s.rejectLogin("tok")
        assertThat(s.hasLogin.first()).isFalse()                // terminal: nothing to re-mint from

        s.setUserCredential("tok2", "712109809", "web-secret", email = "me@x")
        s.rejectLogin("tok2")
        assertThat(s.hasLogin.first()).isTrue()                 // still connected…
        assertThat(s.loginLive()).isFalse()                     // …just cooling
    }
}
