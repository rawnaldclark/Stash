package com.stash.core.auth.crypto

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import java.io.File
import java.security.ProviderException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class LoginSealTest {
    @get:Rule val tmp = TemporaryFolder()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val phone = FakeKeystore()
    private val seal = phone.seal
    private val token = stringPreferencesKey("token")
    private val other = stringPreferencesKey("other")

    @After fun tearDown() = scope.cancel()

    private fun store(): DataStore<Preferences> =
        PreferenceDataStoreFactory.create(scope = scope) { File(tmp.root, "t.preferences_pb") }

    @Test fun `a sealed login is not readable and opens again`() {
        val sealed = seal.seal("tok-\u00e9-123")
        assertTrue(sealed.startsWith(LoginSeal.MARK))
        assertFalse("tok-" in sealed)
        assertEquals("tok-\u00e9-123", seal.open(sealed))
    }

    @Test fun `one saved by an older version still reads, and nothing is nothing`() {
        assertEquals("plain-token", seal.open("plain-token"))
        assertNull(seal.open(null))
    }

    @Test fun `a login whose key the phone lost, or that is damaged, reads as none`() {
        val sealed = seal.seal("tok")
        phone.key = 0x11
        assertNull(seal.open(sealed))
        assertNull(seal.open(LoginSeal.MARK + "***"))
    }

    @Test fun `a Keystore that is not answering throws, and never stores a login readable`() {
        val sealed = seal.seal("tok")
        phone.down = true
        assertThrows(ProviderException::class.java) { seal.open(sealed) }
        assertNull(seal.openOrNull(sealed))
        assertThrows(ProviderException::class.java) { seal.seal("tok") }
    }

    @Test fun `logins saved readable are sealed on disk, the rest of the file stays`() = runBlocking {
        val store = store()
        store.edit { it[token] = "plain-token"; it[other] = "theme" }
        seal.sealSaved(store, token)
        val saved = store.data.first()
        assertEquals("plain-token", seal.open(saved[token]))
        assertEquals("theme", saved[other])
        assertFalse(File(tmp.root, "t.preferences_pb").readText(Charsets.ISO_8859_1).contains("plain-token"))
        // Again: nothing to do.
        seal.sealSaved(store, token)
        assertEquals(saved[token], store.data.first()[token])
    }

    @Test fun `sealing waits for a Keystore that is down, and the login keeps working`() = runBlocking {
        val store = store()
        store.edit { it[token] = "plain-token" }
        phone.down = true
        seal.sealSaved(store, token)
        assertEquals("plain-token", seal.open(store.data.first()[token]))
        phone.down = false
        seal.sealSaved(store, token)
        assertTrue(store.data.first()[token]!!.startsWith(LoginSeal.MARK))
    }
}
