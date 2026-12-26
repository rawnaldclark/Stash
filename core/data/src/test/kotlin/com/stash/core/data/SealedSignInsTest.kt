package com.stash.core.data

import android.content.Context
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import com.stash.core.auth.crypto.LoginSeal
import com.stash.core.data.lastfm.LastFmSession
import com.stash.core.data.lastfm.LastFmSessionPreference
import com.stash.core.data.listenbrainz.ListenBrainzPreference
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** Last.fm's session key and ListenBrainz's token: sealed on disk, and nobody signed out by the update that seals them. */
@RunWith(RobolectricTestRunner::class)
class SealedSignInsTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val phone = FakeKeystore()
    private val lastFm = LastFmSessionPreference(context, phone.seal)
    private val brainz = ListenBrainzPreference(context, phone.seal)
    private val sessionKey = stringPreferencesKey("session_key")
    private val userToken = stringPreferencesKey("user_token")

    @Before fun setUp() = runBlocking {
        lastFm.dataStoreForTest.edit { it.clear() }
        brainz.dataStoreForTest.edit { it.clear() }
        Unit
    }

    @Test fun `a Last fm session is saved sealed`() = runTest {
        lastFm.save(LastFmSession("me", "sk-1"))
        assertThat(lastFm.dataStoreForTest.data.first()[sessionKey]).startsWith(LoginSeal.MARK)
        assertThat(lastFm.session.first()).isEqualTo(LastFmSession("me", "sk-1"))
    }

    @Test fun `a Last fm session from an older version stays connected and is sealed`() = runTest {
        lastFm.dataStoreForTest.edit { it[stringPreferencesKey("username")] = "me"; it[sessionKey] = "sk-old" }
        assertThat(lastFm.session.first()).isEqualTo(LastFmSession("me", "sk-old"))
        lastFm.sealSaved()
        assertThat(lastFm.dataStoreForTest.data.first()[sessionKey]).startsWith(LoginSeal.MARK)
        assertThat(lastFm.session.first()).isEqualTo(LastFmSession("me", "sk-old"))
    }

    @Test fun `a ListenBrainz token from an older version keeps its cutoff when connected again`() = runTest {
        brainz.connect("tok", 100)
        brainz.dataStoreForTest.edit { it[userToken] = "tok" } // as an older version saved it
        brainz.sealSaved()
        assertThat(brainz.dataStoreForTest.data.first()[userToken]).startsWith(LoginSeal.MARK)
        assertThat(brainz.tokenNow()).isEqualTo("tok")
        brainz.connect(" tok ", 200)
        assertThat(brainz.connectedAtNow()).isEqualTo(100)
        brainz.connect("another", 300)
        assertThat(brainz.connectedAtNow()).isEqualTo(300)
    }
}
