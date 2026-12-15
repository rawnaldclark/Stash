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
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

private val Context.tidalAccountDataStore: DataStore<Preferences> by preferencesDataStore(
    name = "tidal_account",
    corruptionHandler = ReplaceFileCorruptionHandler { emptyPreferences() },
)

/**
 * The listener's own Tidal account, sealed with the app's Tink keyset (AES-256-GCM) before it reaches disk, like
 * the add-ons' tokens. One record: the token, who it belongs to, its expiry, and whether it was refused.
 *
 * A record that cannot be opened (the keyset was replaced) reads as "not connected" and is overwritten by the next
 * connect; it is never shown or logged. Only the classes of failures are logged, never a message.
 */
@Singleton
class TidalAccountStore internal constructor(
    private val store: DataStore<Preferences>,
    private val sealer: Sealer,
) : TidalAccountSource {
    @Inject constructor(@ApplicationContext context: Context, tink: TinkEncryptionManager) :
        this(context.tidalAccountDataStore, TinkSealer(tink))

    /** The encryption, a seam for tests. */
    interface Sealer {
        fun seal(plain: ByteArray): ByteArray
        fun open(sealed: ByteArray): ByteArray
    }

    private class TinkSealer(private val tink: TinkEncryptionManager) : Sealer {
        override fun seal(plain: ByteArray): ByteArray = tink.encrypt(plain)
        override fun open(sealed: ByteArray): ByteArray = tink.decrypt(sealed)
    }

    @Serializable
    private data class Stored(
        val token: String,
        val userId: Long,
        val country: String? = null,
        val exp: Long? = null,
        /** Epoch seconds until which the account is not offered after a refusal; 0 = not refused. */
        val rejectedUntil: Long = 0,
    )

    /** The clock, epoch seconds; a seam for tests. */
    internal var clock: () -> Long = { System.currentTimeMillis() / 1000 }

    private val key = stringPreferencesKey("sealed")
    private val json = Json { ignoreUnknownKeys = true }

    /** What Settings shows: null when no account is connected. Never carries the token. */
    val status: Flow<TidalAccountStatus?> = store.data.map {
        read(it[key])?.let { s -> TidalAccountStatus(s.userId, s.country, s.exp, rejected = s.rejectedUntil > clock()) }
    }

    override suspend fun usable(nowSec: Long): TidalAccount? {
        val s = read(store.data.first()[key]) ?: return null
        // A refusal pauses the account rather than ending it: one a track or a region caused mends itself, and a token
        // that really is dead is simply asked about once every REJECTED_PAUSE_SEC, and refused again.
        if (s.rejectedUntil > nowSec) return null
        val account = TidalAccount(s.token, s.userId, s.country, s.exp)
        return account.takeUnless { it.expired(nowSec) }
    }

    /** Connects [account]: replaces whatever was there, and clears any earlier refusal. */
    suspend fun save(account: TidalAccount) {
        val plain = json.encodeToString(Stored.serializer(), Stored(account.token, account.userId, account.country, account.expiresAtSec))
        store.edit { it[key] = Base64.getEncoder().encodeToString(sealer.seal(plain.toByteArray(Charsets.UTF_8))) }
    }

    override suspend fun markRejected(token: String) {
        store.edit { p ->
            val s = read(p[key]) ?: return@edit
            if (s.token != token || s.rejectedUntil > clock()) return@edit
            val paused = s.copy(rejectedUntil = clock() + REJECTED_PAUSE_SEC)
            p[key] = Base64.getEncoder().encodeToString(sealer.seal(json.encodeToString(Stored.serializer(), paused).toByteArray(Charsets.UTF_8)))
        }
    }

    suspend fun clear() {
        store.edit { it.remove(key) }
    }

    private fun read(stored: String?): Stored? {
        if (stored == null) return null
        return try {
            json.decodeFromString(Stored.serializer(), String(sealer.open(Base64.getDecoder().decode(stored)), Charsets.UTF_8))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "the stored Tidal account could not be opened: ${e.javaClass.simpleName}")
            null
        }
    }

    companion object {
        /** How long a refused account is left alone before it is tried again. */
        const val REJECTED_PAUSE_SEC = 15 * 60L
        private const val TAG = "TidalAccountStore"
    }
}
