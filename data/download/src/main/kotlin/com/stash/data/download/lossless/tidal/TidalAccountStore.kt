package com.stash.data.download.lossless.tidal

import android.content.Context
import android.util.Log
import androidx.datastore.core.DataStore
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.stash.core.auth.crypto.TinkEncryptionManager
import dagger.hilt.android.qualifiers.ApplicationContext
import java.util.Base64
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

private val Context.tidalAccountDataStore: DataStore<Preferences> by preferencesDataStore(
    name = "tidal_account",
    corruptionHandler = ReplaceFileCorruptionHandler { emptyPreferences() },
)

/** What is kept of the listener's own Tidal account. [refresh] is the long-lived secret; [access] is what the add-on is sent. */
@Serializable
internal data class StoredTidalAccount(
    val refresh: String,
    val access: String,
    /** Epoch seconds the [access] token expires. */
    val accessExp: Long,
    /** Epoch seconds the [access] token was issued. */
    val minted: Long,
    val userId: Long,
    val country: String? = null,
    /** Epoch seconds until which the account is not offered after a refusal; 0 = not refused. */
    val pausedUntil: Long = 0,
)

/** Where the record lives. The DataStore in the app, an in-memory one in tests. */
internal interface TidalAccountPersistence {
    val changes: Flow<StoredTidalAccount?>
    suspend fun read(): StoredTidalAccount?
    suspend fun write(account: StoredTidalAccount?)
}

/**
 * The listener's own Tidal account: the refresh token they pasted, and the access token it last bought.
 *
 * The refresh token (long-lived, no expiry) stays on this phone, sealed with the app's Tink keyset (AES-256-GCM)
 * before it reaches disk, and goes only to the Tidal add-on's `/account/refresh`. What each Tidal request carries is
 * the short-lived access token, which [usable] replaces itself, a few minutes before it expires.
 *
 * Failure handling, so a bad moment never ends the account for good:
 *  - the add-on can't be reached: no account this time ([usable] null, the pool answers), tried again after a
 *    minute, and the refresh token is untouched;
 *  - Tidal refuses the *refresh token*: the account is paused for [PAUSE_SEC] and then tried again, a revoked one
 *    just being refused again;
 *  - the add-on says Tidal refused the *access token*: that is only a stale one, replaced on the next call, unless
 *    it was issued under [FRESH_SEC] ago, which means the account itself is refused (paused).
 *
 * A record that can't be opened (the keyset was replaced) reads as "not connected". Only failure classes are
 * logged, never a message or a token.
 */
@Singleton
class TidalAccountStore internal constructor(
    private val persist: TidalAccountPersistence,
    private val exchange: TidalTokenExchange,
    private val clock: () -> Long,
) : TidalAccountSource {
    @Inject constructor(@ApplicationContext context: Context, tink: TinkEncryptionManager, exchange: TidalTokenExchange) :
        this(DataStorePersistence(context.tidalAccountDataStore, TinkSealer(tink)), exchange, { System.currentTimeMillis() / 1000 })

    private val lock = Mutex()

    @Volatile private var noRefreshBefore = 0L

    /** What Settings shows: null when no account is connected. Never carries a token. */
    val status: Flow<TidalAccountStatus?> = persist.changes.map { s ->
        s?.let { TidalAccountStatus(it.userId, it.country, paused = it.pausedUntil > clock()) }
    }

    override suspend fun usable(nowSec: Long): TidalAccount? {
        val s = persist.read() ?: return null
        if (s.pausedUntil > nowSec) return null
        if (s.accessExp > nowSec + ACCESS_MARGIN_SEC) return s.asAccount()
        if (nowSec < noRefreshBefore) return null
        return lock.withLock {
            // Another caller may have refreshed while this one waited.
            val cur = persist.read() ?: return@withLock null
            if (cur.pausedUntil > nowSec) return@withLock null
            if (cur.accessExp > nowSec + ACCESS_MARGIN_SEC) return@withLock cur.asAccount()
            when (val r = exchange.exchange(cur.refresh)) {
                is TidalExchange.Granted -> {
                    val next = cur.copy(
                        refresh = r.refreshToken ?: cur.refresh,
                        access = r.accessToken,
                        accessExp = r.accessExpiresAtSec,
                        minted = nowSec,
                        country = r.country ?: cur.country,
                    )
                    persist.write(next)
                    next.asAccount()
                }
                TidalExchange.Refused -> {
                    persist.write(cur.copy(pausedUntil = nowSec + PAUSE_SEC))
                    null
                }
                // The plan lapsed since it was connected: there is nothing for this account to play, so leave it be for a while.
                TidalExchange.NoLossless -> {
                    persist.write(cur.copy(pausedUntil = nowSec + PAUSE_SEC))
                    null
                }
                TidalExchange.Unavailable -> {
                    noRefreshBefore = nowSec + UNREACHABLE_BACKOFF_SEC
                    null
                }
            }
        }
    }

    /** Connects an account from a first exchange: [refresh] is the token the listener pasted. Replaces whatever was there. */
    internal suspend fun connect(refresh: String, granted: TidalExchange.Granted) = lock.withLock {
        val now = clock()
        noRefreshBefore = 0
        persist.write(
            StoredTidalAccount(
                refresh = granted.refreshToken ?: refresh,
                access = granted.accessToken,
                accessExp = granted.accessExpiresAtSec,
                minted = now,
                userId = granted.userId,
                country = granted.country,
            ),
        )
    }

    override suspend fun markRejected(token: String) = lock.withLock {
        val s = persist.read() ?: return@withLock
        // A newer access token that replaced it is left alone.
        if (s.access != token) return@withLock
        val now = clock()
        persist.write(
            if (now - s.minted < FRESH_SEC) s.copy(pausedUntil = now + PAUSE_SEC) else s.copy(accessExp = 0),
        )
    }

    suspend fun clear() = lock.withLock { persist.write(null) }

    private fun StoredTidalAccount.asAccount() = TidalAccount(access, userId, country, accessExp)

    companion object {
        /** A new access token is fetched when the stored one has less than this left. */
        const val ACCESS_MARGIN_SEC = 120L

        /** How long a refused account is left alone before it is tried again. */
        const val PAUSE_SEC = 15 * 60L

        /** An access token refused this soon after it was issued means the account is refused, not that the token went stale. */
        const val FRESH_SEC = 120L

        /** After the add-on could not be reached, no new attempt for this long. */
        const val UNREACHABLE_BACKOFF_SEC = 60L
    }
}

/** The encryption, a seam for tests. */
internal interface TidalSealer {
    fun seal(plain: ByteArray): ByteArray
    fun open(sealed: ByteArray): ByteArray
}

private class TinkSealer(private val tink: TinkEncryptionManager) : TidalSealer {
    override fun seal(plain: ByteArray): ByteArray = tink.encrypt(plain)
    override fun open(sealed: ByteArray): ByteArray = tink.decrypt(sealed)
}

/** One sealed string in its own DataStore (`tidal_account`, which backups and transfers leave out). */
private class DataStorePersistence(
    private val store: DataStore<Preferences>,
    private val sealer: TidalSealer,
) : TidalAccountPersistence {
    private val key = stringPreferencesKey("sealed")
    private val json = Json { ignoreUnknownKeys = true }

    override val changes: Flow<StoredTidalAccount?> = store.data.map { open(it[key]) }

    override suspend fun read(): StoredTidalAccount? = open(store.data.first()[key])

    override suspend fun write(account: StoredTidalAccount?) {
        store.edit { p ->
            if (account == null) {
                p.remove(key)
            } else {
                val plain = json.encodeToString(StoredTidalAccount.serializer(), account).toByteArray(Charsets.UTF_8)
                p[key] = Base64.getEncoder().encodeToString(sealer.seal(plain))
            }
        }
    }

    private fun open(stored: String?): StoredTidalAccount? {
        if (stored == null) return null
        return try {
            json.decodeFromString(StoredTidalAccount.serializer(), String(sealer.open(Base64.getDecoder().decode(stored)), Charsets.UTF_8))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "the stored Tidal account could not be opened: ${e.javaClass.simpleName}")
            null
        }
    }

    private companion object {
        const val TAG = "TidalAccountStore"
    }
}
