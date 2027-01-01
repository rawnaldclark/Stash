package com.stash.data.cloud.auth

import android.util.Log
import com.stash.core.auth.model.ServiceToken
import com.stash.core.auth.store.EncryptedTokenStore
import com.stash.core.data.db.dao.CloudDao
import com.stash.core.model.CloudProvider
import com.stash.data.cloud.LibraryAtStart
import com.stash.data.cloud.provider.CloudAuthRequiredException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

/** A kept sign-in, and the account it is for by the provider's own id: null when 0.9.128 or older kept it. */
data class CloudSignIn(val token: ServiceToken, val owner: String?)

/** Where cloud sign-ins are kept. Production: the Tink-encrypted [EncryptedTokenStore]. */
interface CloudTokenStore {
    suspend fun get(key: String): CloudSignIn?
    suspend fun save(key: String, token: ServiceToken, owner: String?)
    suspend fun clear(key: String)
}

class EncryptedCloudTokenStore @Inject constructor(private val store: EncryptedTokenStore) : CloudTokenStore {
    override suspend fun get(key: String) = store.readCloudSignIn(key)?.let { CloudSignIn(it.token, it.ownerId) }
    override suspend fun save(key: String, token: ServiceToken, owner: String?) = store.saveCloudToken(key, token, owner)
    override suspend fun clear(key: String) = store.clearCloudToken(key)
}

/**
 * Access tokens for connected cloud accounts, refreshed single-flight.
 *
 * One mutex per account: when the player, a download and the scan all find the token expired at
 * once, one of them refreshes and the others reuse its result. A caller that got a 401 passes
 * the token it used as `rejected`; the refresh only runs if the stored token is still that one
 * (someone else may have refreshed meanwhile).
 *
 * Google Drive has no refresh token on Android: its [ServiceToken.refreshToken] slot holds the
 * Google account name, and "refresh" is a silent re-authorization through Play services
 * ([com.stash.data.cloud.provider.gdrive.GoogleDriveAuth]).
 *
 * Dropbox and OneDrive rotate refresh tokens on some refreshes, so every refresh saves the whole
 * result. A refresh the provider refuses ([RefreshRejectedException]) forgets the dead sign-in
 * and surfaces as [CloudAuthRequiredException]: the account shows "Reconnect" (Settings reads
 * [hasToken]) and nothing retries in a loop. A refresh that merely failed (no network, provider
 * busy) throws its IOException and keeps the sign-in.
 *
 * A sign-in is kept by the account's row number, outside the library. A restored backup can give
 * that number to another account, so whose sign-in it is goes with it and is compared with the row
 * each time ([signIn]).
 */
@Singleton
class CloudTokenManager @Inject constructor(
    private val store: CloudTokenStore,
    private val auths: Map<CloudProvider, @JvmSuppressWildcards ProviderAuth>,
    private val dao: CloudDao,
    private val library: LibraryAtStart,
) {
    /** Testing seam: seconds since the epoch. */
    internal var nowSeconds: () -> Long = { System.currentTimeMillis() / 1000 }

    private val locks = ConcurrentHashMap<String, Mutex>()

    /**
     * Whose each number is, once looked up. A library never gives one out twice, and another library
     * comes only with the app's next start. So playing asks for it once, and goes on while a restore has
     * the library closed.
     */
    private val accounts = ConcurrentHashMap<String, String>()

    private val _changes = MutableStateFlow(0L)

    /**
     * Bumps when a sign-in is stored or forgotten. The account row is inserted before its first
     * token is saved (the key needs the row id), so anything showing "signed in" re-checks on this.
     */
    val changes: StateFlow<Long> = _changes.asStateFlow()

    /**
     * [accountId]'s kept sign-in with whose it is, or null when there is none, or when it is ANOTHER
     * account's. That one is treated as signed out and never used: a scan with someone else's sign-in
     * would remove this account's songs. It is left where it is, since the listener's own backup can
     * bring its account back to this number.
     *
     * 0.9.128 and older kept no owner. Such a sign-in is the row's as long as there was no restore
     * since the update ([LibraryAtStart.sameSinceUpdate]).
     */
    private suspend fun signIn(provider: CloudProvider, accountId: Long): CloudSignIn? {
        val key = keyFor(provider, accountId)
        val kept = store.get(key) ?: return null
        val account = accounts[key]
            ?: dao.getAccount(accountId)?.takeIf { it.provider == provider.id }?.remoteId?.also { accounts[key] = it }
        val own = account != null && (kept.owner == account || (kept.owner == null && library.sameSinceUpdate()))
        if (!own) Log.w(TAG, "${provider.id} account #$accountId: its stored sign-in isn't this account's, not used")
        return if (own) kept.copy(owner = account) else null
    }

    /** A usable access token for [accountId]; refreshes when it is expired, expiring or [rejected]. */
    suspend fun accessToken(provider: CloudProvider, accountId: Long, rejected: String? = null): String {
        val key = keyFor(provider, accountId)
        return locks.getOrPut(key) { Mutex() }.withLock {
            val signIn = signIn(provider, accountId) ?: throw CloudAuthRequiredException(accountId, "not signed in")
            val current = signIn.token
            val stale = rejected != null && rejected == current.accessToken
            if (!stale && nowSeconds() < current.expiresAtEpoch - EXPIRY_MARGIN_SECONDS) {
                return@withLock current.accessToken
            }
            val auth = auths[provider] ?: throw CloudAuthRequiredException(accountId, "provider unavailable")
            val result = try {
                auth.refresh(current.refreshToken, current.accessToken)
            } catch (e: CancellationException) {
                throw e
            } catch (e: RefreshRejectedException) {
                // Dead for good (revoked, expired, Google wants the user): forget it so the account
                // card offers "Reconnect" instead of looking signed in while every request fails.
                store.clear(key)
                _changes.value++
                throw CloudAuthRequiredException(accountId, e.message ?: "sign-in expired")
            }
            val token = ServiceToken(
                accessToken = result.accessToken,
                refreshToken = result.refreshToken ?: current.refreshToken,
                expiresAtEpoch = nowSeconds() + result.expiresInSeconds,
                scope = result.scope.ifEmpty { current.scope },
            )
            store.save(key, token, signIn.owner)
            token.accessToken
        }
    }

    /**
     * Stores the first tokens of a new sign-in, made by [owner] (the provider's own id for it). Under
     * the account's lock, like every write: a refresh of the old sign-in, or [nameSignIns], can't land
     * on top of it.
     */
    suspend fun saveNew(provider: CloudProvider, accountId: Long, owner: String, result: TokenResult) {
        val refresh = result.refreshToken
            ?: throw IllegalStateException("${provider.displayName} gave no refresh token; offline access was not granted")
        val key = keyFor(provider, accountId)
        locks.getOrPut(key) { Mutex() }.withLock {
            store.save(key, ServiceToken(result.accessToken, refresh, nowSeconds() + result.expiresInSeconds, result.scope), owner)
        }
        _changes.value++
    }

    /**
     * Gives the sign-ins 0.9.128 and older kept their owner, while the rows still say who that is: at
     * the first start of this version, before a restore can change them.
     */
    suspend fun nameSignIns() {
        if (!library.sameSinceUpdate()) return
        for (account in dao.getAccounts()) {
            val provider = CloudProvider.fromId(account.provider) ?: continue
            val key = keyFor(provider, account.id)
            locks.getOrPut(key) { Mutex() }.withLock {
                val kept = store.get(key)
                if (kept != null && kept.owner == null) store.save(key, kept.token, account.remoteId)
            }
        }
    }

    /**
     * When [accessToken] stops being handed out (its expiry minus [EXPIRY_MARGIN_SECONDS]), in
     * epoch milliseconds, for a link that carries it. Null when it is no longer the stored token
     * (refreshed or forgotten meanwhile): the caller must not cache it.
     */
    suspend fun usableUntilMs(provider: CloudProvider, accountId: Long, accessToken: String): Long? =
        store.get(keyFor(provider, accountId))?.token
            ?.takeIf { it.accessToken == accessToken }
            ?.let { (it.expiresAtEpoch - EXPIRY_MARGIN_SECONDS) * 1000 }

    /** True while [accountId] is signed in, with a sign-in of its own ([signIn]). */
    suspend fun hasToken(provider: CloudProvider, accountId: Long): Boolean = signIn(provider, accountId) != null

    /**
     * Disconnect: the token is forgotten on this phone. Under the account's lock, so a refresh
     * already in flight finishes first and can't save a token back after this. Returns the access
     * token it forgot (null when there was none), for a provider that caches it elsewhere too.
     */
    suspend fun forget(provider: CloudProvider, accountId: Long): String? {
        val key = keyFor(provider, accountId)
        val forgotten = locks.getOrPut(key) { Mutex() }.withLock {
            store.get(key)?.token?.accessToken.also { store.clear(key) }
        }
        _changes.value++
        return forgotten
    }

    companion object {
        private const val TAG = "CloudTokens"

        /** Refresh this long before expiry so a token never dies mid-request. */
        const val EXPIRY_MARGIN_SECONDS = 120L

        fun keyFor(provider: CloudProvider, accountId: Long): String = "${provider.id}_$accountId"
    }
}
