package com.stash.core.data.social

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import com.google.common.truth.Truth.assertThat
import com.stash.core.auth.TokenManager
import com.stash.core.auth.model.YouTubeIdentity
import com.stash.core.auth.spotify.SpotifyAccounts
import com.stash.core.auth.youtube.YouTubeCookieHelper
import com.stash.core.data.db.dao.TrackDao
import com.stash.core.data.lastfm.LastFmSession
import com.stash.core.data.lastfm.LastFmSessionPreference
import com.stash.core.data.social.spotify.SpotifyLibraryApiClient
import com.stash.core.model.Track
import com.stash.data.ytmusic.InnerTubeClient
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import org.junit.After
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Which account a heart goes to: the same account is seen again after a new sign-in, another one is told apart, and doubt is null. */
class ServiceLikeAccountsTest {

    @get:Rule val tmp = TemporaryFolder()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @After fun end() = scope.cancel()

    private var spotifyKey: String? = null
    private var spotifySignedIn = false
    private var cookie: String? = null
    private var identity = YouTubeIdentity()
    private var lastFm: LastFmSession? = null

    /** What YouTube Music says under the name of the account's own profile; null: it doesn't answer. */
    private var underTheName: String? = null

    private val innerTube = mockk<InnerTubeClient> {
        coEvery { accountsList() } answers {
            val line = underTheName ?: throw IOException("offline")
            Json.parseToJsonElement(
                """{"items":[{"accountItem":{"accountName":{"simpleText":"Sam"},"accountByline":{"simpleText":"$line"}}}]}""",
            ) as JsonObject
        }
    }
    private val ownership = LikeOwnership(PreferenceDataStoreFactory.create(scope = scope) { File(tmp.root, "like_mirror.preferences_pb") })
    private val accounts = ServiceLikeAccounts(
        mockk<SpotifyAccounts> {
            coEvery { isSpotifyAuthenticated() } answers { spotifySignedIn }
            coEvery { getSpotifyMainAccountKey() } answers { spotifyKey }
        },
        mockk<TokenManager> {
            coEvery { getYouTubeCookie() } answers { cookie }
            coEvery { getYouTubeIdentity() } answers { identity }
        },
        YouTubeCookieHelper(),
        innerTube,
        mockk<LastFmSessionPreference> {
            every { session } returns flow { emit(lastFm) }
            every { firstArtistOnly } returns flow { emit(false) }
        },
        ownership,
    )

    private fun asked(times: Int) = coVerify(exactly = times) { innerTube.accountsList() }

    @Test fun `YouTube Music is asked once per sign-in, and the same account is seen again after a new one`() = runBlocking<Unit> {
        cookie = "SAPISID=one; X=1"
        underTheName = "@sam"
        val sam = accounts.current(Destination.YT_MUSIC)!!
        cookie = "SAPISID=one; X=2" // the other cookies change all the time
        assertThat(accounts.current(Destination.YT_MUSIC)).isEqualTo(sam)
        assertThat(accounts.meantFor(Destination.YT_MUSIC)).isEqualTo(sam)
        asked(1)

        cookie = "SAPISID=two" // signed in again
        assertThat(accounts.meantFor(Destination.YT_MUSIC)).isNull() // nobody knows yet, and a heart doesn't wait for the answer
        assertThat(accounts.current(Destination.YT_MUSIC, ask = false)).isNull()
        asked(1)
        assertThat(accounts.current(Destination.YT_MUSIC)).isEqualTo(sam)
        asked(2)
        assertThat(ownership.accountSince(Destination.YT_MUSIC)).isNull()

        cookie = "SAPISID=three"
        underTheName = "@alex"
        assertThat(accounts.current(Destination.YT_MUSIC)).isNotEqualTo(sam)
        assertThat(ownership.accountSince(Destination.YT_MUSIC)).isNotNull()
    }

    @Test fun `a Brand Account is its page id, and nobody is asked`() = runBlocking<Unit> {
        cookie = "SAPISID=one"
        identity = YouTubeIdentity(pageId = "112233445566778899001")
        val brand = accounts.current(Destination.YT_MUSIC)
        assertThat(brand).isNotNull()
        cookie = "SAPISID=two"
        assertThat(accounts.current(Destination.YT_MUSIC)).isEqualTo(brand)
        identity = YouTubeIdentity(pageId = "112233445566778899002")
        assertThat(accounts.current(Destination.YT_MUSIC)).isNotEqualTo(brand)
        asked(0)
    }

    @Test fun `no answer, or one that tells nobody apart, is no account`() = runBlocking<Unit> {
        cookie = "SAPISID=one"
        assertThat(accounts.current(Destination.YT_MUSIC)).isNull() // offline
        underTheName = "412 subscribers"
        assertThat(accounts.current(Destination.YT_MUSIC)).isNull()
        assertThat(ownership.account(Destination.YT_MUSIC)).isNull()
        underTheName = "@sam" // and it is asked again until it says
        assertThat(accounts.current(Destination.YT_MUSIC)).isNotNull()
    }

    @Test fun `while nobody is signed in a heart is meant for the one who was`() = runBlocking<Unit> {
        spotifySignedIn = true
        spotifyKey = "sam"
        lastFm = LastFmSession("Sam", "k")
        val spotify = accounts.current(Destination.SPOTIFY)!!
        val scrobbler = accounts.current(Destination.LAST_FM)!!
        assertThat(setOf(spotify, scrobbler)).hasSize(2)
        assertThat(spotify).doesNotContain("sam") // what is kept doesn't say who it is

        spotifySignedIn = false
        spotifyKey = null
        lastFm = null
        assertThat(accounts.current(Destination.SPOTIFY)).isNull()
        assertThat(accounts.meantFor(Destination.SPOTIFY)).isEqualTo(spotify)
        assertThat(accounts.meantFor(Destination.LAST_FM)).isEqualTo(scrobbler)

        // Signed in, but Spotify hasn't said yet whose it is: not taken for the one before
        spotifySignedIn = true
        assertThat(accounts.meantFor(Destination.SPOTIFY)).isNull()
        lastFm = LastFmSession("sam", "k2")
        assertThat(accounts.current(Destination.LAST_FM)).isEqualTo(scrobbler)
    }

    /** The iPhone's two tests of the same, with everything that decides it put together as the app does. */
    @Test fun `a like given in one account stays when the heart is taken off in another, and goes in the same one`() = runBlocking<Unit> {
        var row = Track(id = 7L, title = "t", artist = "a", spotifyUri = "spotify:track:abc")
        val dao = mockk<TrackDao>(relaxed = true) {
            coEvery { markSpotifySaved(7L, any()) } answers { row = row.copy(spotifySavedAt = secondArg()) }
            coEvery { clearSpotifySaved(7L) } answers { row = row.copy(spotifySavedAt = null) }
        }
        val spotify = mockk<SpotifyLibraryApiClient>(relaxed = true)
        val dispatcher = LikeDestinationDispatcher(
            spotify, mockk(), mockk(), dao, mockk(), mockk(), mockk<LikedThereCheck> { coEvery { onSpotify(any()) } returns LikedThere.NO },
            ownership, accounts,
        )
        val there = setOf(Destination.SPOTIFY)
        spotifySignedIn = true
        spotifyKey = "sam"
        dispatcher.like(row, there)
        delay(5)

        spotifyKey = "alex"
        dispatcher.unlike(row, there)
        coVerify(exactly = 0) { spotify.removeTracks(any()) }
        assertThat(row.spotifySavedAt).isNull()

        // Alex's own heart from Stash can be taken off again, also after signing out and in
        dispatcher.like(row, there)
        spotifyKey = null
        spotifySignedIn = false
        accounts.current(Destination.SPOTIFY)
        spotifyKey = "alex"
        spotifySignedIn = true
        dispatcher.unlike(row, there)
        coVerify(exactly = 1) { spotify.removeTracks(listOf("spotify:track:abc")) }
        coVerify(exactly = 2) { spotify.saveTracks(any()) }
    }
}
