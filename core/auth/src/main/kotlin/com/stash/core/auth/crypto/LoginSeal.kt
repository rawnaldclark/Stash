package com.stash.core.auth.crypto

import android.util.Log
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import java.util.Base64
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first

/**
 * Seals one saved login (a token, a session key, a pass) so it can sit in a Preferences DataStore without being
 * readable there. The key is the one behind every other sign-in ([TinkEncryptionManager]: AES-256-GCM under the Android
 * Keystore).
 *
 * **Every login a store writes goes through [seal], and every one it reads through [open].** A sealed value starts with
 * [MARK]; one without it was saved by a version of Stash that did not seal it, and is read as it is, so an update signs
 * nobody out. [sealSaved] then seals those where they lie, once per start.
 *
 * Nothing here logs a value or an exception's text: either could quote a login.
 */
@Singleton
class LoginSeal(
    private val encrypt: (ByteArray) -> ByteArray,
    private val decrypt: (ByteArray) -> ByteArray,
) {
    @Inject constructor(tink: TinkEncryptionManager) : this(tink::encrypt, tink::decrypt)

    /** [plain] as it may be stored. Throws when the Keystore is not answering: a login is never stored unsealed instead. */
    fun seal(plain: String): String =
        MARK + Base64.getEncoder().withoutPadding().encodeToString(encrypt(plain.toByteArray(Charsets.UTF_8)))

    /**
     * What [stored] holds, or null when there is nothing or it can never be read again (sealed with a key this phone has
     * lost, or damaged): the person signs in again, as with any other sign-in.
     *
     * Throws when the Keystore is not answering right now. That says nothing about the login, so a caller must not take
     * it for "signed out" and write over it.
     */
    fun open(stored: String?): String? {
        if (stored == null) return null
        if (!stored.startsWith(MARK)) return stored
        val sealed = try {
            Base64.getDecoder().decode(stored.removePrefix(MARK))
        } catch (_: IllegalArgumentException) {
            return null
        }
        return try {
            String(decrypt(sealed), Charsets.UTF_8)
        } catch (e: Exception) {
            // A fresh seal that opens: the key works and this value is not its. One that fails too: the Keystore is down.
            val keyWorks = runCatching { decrypt(encrypt(PROBE)).contentEquals(PROBE) }.getOrDefault(false)
            if (keyWorks) null else throw e
        }
    }

    /** [open] for a flow that must keep going: null too when the Keystore is not answering. */
    fun openOrNull(stored: String?): String? = runCatching { open(stored) }.getOrNull()

    /**
     * Seals whatever [keys] of [store] an older version left readable, in one write. Cheap when there is nothing to do (a
     * read). Never throws for a failure: the values stay as they were, still working, and the next start tries again.
     */
    suspend fun sealSaved(store: DataStore<Preferences>, vararg keys: Preferences.Key<String>) {
        try {
            val saved = store.data.first()
            if (keys.none { isReadable(saved[it]) }) return
            store.edit { prefs ->
                keys.forEach { key -> prefs[key]?.takeIf(::isReadable)?.let { prefs[key] = seal(it) } }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "saved logins not sealed yet (${e.javaClass.simpleName}); tried again next start")
        }
    }

    private fun isReadable(stored: String?): Boolean = !stored.isNullOrEmpty() && !stored.startsWith(MARK)

    companion object {
        private const val TAG = "LoginSeal"

        /** No token, key or email Stash saves starts like this. */
        const val MARK = "sealed:1:"
        private val PROBE = byteArrayOf(0x53, 0x74, 0x61, 0x73, 0x68)
    }
}
