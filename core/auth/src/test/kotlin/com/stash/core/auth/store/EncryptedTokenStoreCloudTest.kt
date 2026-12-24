package com.stash.core.auth.store

import android.util.Base64
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import com.stash.core.auth.crypto.TinkEncryptionManager
import com.stash.core.auth.model.ServiceToken
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * Cloud storage accounts' sign-ins in the encrypted token store: each says whose it is, since a restored backup can give the row
 * number it is kept under to another account. A real DataStore file; a stand-in cipher for the Keystore.
 */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [33])
class EncryptedTokenStoreCloudTest {

    @get:Rule val tmp = TemporaryFolder()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val dataStore: DataStore<Preferences> by lazy {
        PreferenceDataStoreFactory.create(scope = scope) { File(tmp.root, "auth_tokens.preferences_pb") }
    }

    /** Reverses the bytes: enough to read back what was written. */
    private val cipher = mockk<TinkEncryptionManager> {
        every { encrypt(any()) } answers { firstArg<ByteArray>().reversedArray() }
        every { decrypt(any()) } answers { firstArg<ByteArray>().reversedArray() }
        every { consumeKeysetReset() } returns false
    }

    private val store by lazy { EncryptedTokenStore(dataStore, cipher) }

    @After fun tearDown() = scope.cancel()

    private val token = ServiceToken("access", "refresh", expiresAtEpoch = 5_000, scope = "files.read")

    @Test fun `a cloud sign-in comes back with whose it is`() = runBlocking {
        store.saveCloudToken("dropbox_3", token, ownerId = "dbid:me")
        store.saveCloudToken("dropbox_4", token.copy(accessToken = "other"), ownerId = "dbid:other")

        assertEquals(StoredCloudSignIn(token, "dbid:me"), store.readCloudSignIn("dropbox_3"))
        assertEquals("dbid:other", store.readCloudSignIn("dropbox_4")!!.ownerId)
        assertNull(store.readCloudSignIn("dropbox_5"))

        store.clearCloudToken("dropbox_3")
        assertNull(store.readCloudSignIn("dropbox_3"))
    }

    @Test fun `one that 0_9_128 kept reads as nobody's known`() = runBlocking {
        val kept = """{"accessToken":"access","refreshToken":"refresh","expiresAtEpoch":5000,"scope":"files.read"}"""
        val blob = Base64.encodeToString(kept.toByteArray().reversedArray(), Base64.NO_WRAP)
        dataStore.edit { it[stringPreferencesKey("cloud_token_dropbox_3")] = blob }

        assertEquals(StoredCloudSignIn(token, ownerId = null), store.readCloudSignIn("dropbox_3"))
    }

    @Test fun `one that can't be read is no sign-in`() = runBlocking {
        store.saveCloudToken("dropbox_3", token, ownerId = "dbid:me")
        every { cipher.decrypt(any()) } throws java.security.GeneralSecurityException("lost key")

        assertNull(store.readCloudSignIn("dropbox_3"))
    }
}
