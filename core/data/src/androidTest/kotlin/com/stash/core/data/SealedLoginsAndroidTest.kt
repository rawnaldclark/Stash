package com.stash.core.data

import android.content.Context
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStoreFile
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.stash.core.auth.crypto.LoginSeal
import com.stash.core.auth.crypto.TinkEncryptionManager
import com.stash.core.data.lastfm.LastFmSession
import com.stash.core.data.lastfm.LastFmSessionPreference
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * A login sealed with the phone's own Keystore (the unit tests use a stand-in): saved sealed, one an older version saved
 * readable sealed where it lies, and nothing of either readable in the file. Runs in the test app's own storage.
 * Run: `./gradlew :core:data:assembleDebugAndroidTest`, install on one phone with `adb -s`, then `am instrument`.
 */
@RunWith(AndroidJUnit4::class)
class SealedLoginsAndroidTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val seal = LoginSeal(TinkEncryptionManager(context))
    private val prefs = LastFmSessionPreference(context, seal)
    private val sessionKey = stringPreferencesKey("session_key")
    private val file get() = context.preferencesDataStoreFile("lastfm_session")

    private fun onDisk(text: String) = String(file.readBytes(), Charsets.ISO_8859_1).contains(text)

    @Test fun aLoginIsSealedWithTheKeystoreAndAnOldOneIsSealedWhereItLies() = runBlocking {
        prefs.clear()
        prefs.save(LastFmSession("me", "DEVICE-SECRET-1"))
        assertEquals(LastFmSession("me", "DEVICE-SECRET-1"), prefs.session.first())
        assertTrue(prefs.dataStoreForTest.data.first()[sessionKey]!!.startsWith(LoginSeal.MARK))
        assertFalse(onDisk("DEVICE-SECRET-1"))

        prefs.dataStoreForTest.edit { it[sessionKey] = "DEVICE-SECRET-2" } // as an older version saved it
        assertEquals("DEVICE-SECRET-2", prefs.session.first()?.sessionKey)
        prefs.sealSaved()
        assertFalse(onDisk("DEVICE-SECRET-2"))
        // A new instance, as after a restart, opens it with the same Keystore key.
        assertEquals("DEVICE-SECRET-2", LastFmSessionPreference(context, LoginSeal(TinkEncryptionManager(context))).session.first()?.sessionKey)
        prefs.clear()
    }
}
