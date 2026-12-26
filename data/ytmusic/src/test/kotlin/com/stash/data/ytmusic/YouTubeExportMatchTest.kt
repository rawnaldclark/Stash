package com.stash.data.ytmusic

import com.stash.core.auth.TokenManager
import com.stash.core.auth.youtube.YouTubeCookieHelper
import com.stash.data.ytmusic.YouTubeExportMiss.Why
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever

/**
 * Whether a search's answer is the song the export asked for (issue #1111). Unless a comment says otherwise the pairs are what
 * YouTube Music's songs search really answered on 2026-12-22, asked the way the export asks, with the lengths Deezer or Apple
 * Music give the song asked for. Lengths are in seconds, left out where the names alone must do.
 */
class YouTubeExportMatchTest {

    private class Song(val artist: String, val title: String, val seconds: Double = 0.0)

    private fun isIt(asked: Song, found: Song): Boolean = isSongAskedFor(
        YouTubeExportSong(asked.artist, asked.title, durationMs = (asked.seconds * 1000).toLong()),
        CanonicalMatch("video", null, found.title, found.artist, found.seconds),
    )

    private fun assertIsIt(asked: Song, found: Song) = assertTrue("${asked.artist}, ${asked.title}", isIt(asked, found))
    private fun assertIsNot(asked: Song, found: Song) = assertFalse("${asked.artist}, ${asked.title}", isIt(asked, found))

    @Test fun `a version, more artists or more words around the title are still the song`() {
        assertIsIt(Song("Kraftwerk", "Das Model - 2009 Remaster"), Song("Kraftwerk", "Das Model"))
        assertIsIt(
            Song("2Pac, Roger, Dr. Dre", "California Love - Original Version"),
            Song("2Pac", "California Love (feat. Roger Troutman & Dr. Dre)"),
        )
        assertIsIt(Song("Dr. Dre ft. Snoop Dogg", "Nuthin' But a G Thang"), Song("Dr. Dre, Snoop Dogg", "Nuthin' But A \"G\" Thang"))
        assertIsIt(Song("Ado", "うっせぇわ"), Song("Ado", "うっせぇわ - Usseewa"))
        assertIsIt(
            Song("Wolfgang Amadeus Mozart, Karl Böhm, Wiener Philharmoniker", "Requiem in D Minor, K. 626: III. Sequentia: Lacrimosa"),
            Song("Wiener Singverein, Wiener Philharmoniker, Wolfgang Amadeus Mozart", "Mozart: Requiem, K. 626: IIIf. Lacrimosa"),
        )
    }

    @Test fun `another name for one of the two is still the song when it is as long`() {
        assertIsIt(Song("Tupac", "Changes", 269.0), Song("2Pac", "Changes (feat. Talent)", 269.0))
        assertIsIt(Song("ELO", "Don't Bring Me Down", 243.0), Song("Electric Light Orchestra", "Don't Bring Me Down", 244.0))
        assertIsIt(Song("Hall and Oates", "Maneater", 272.0), Song("Daryl Hall, John Oates", "Maneater", 274.0))
        assertIsIt(Song("Kadim Al Sahir", "Ana Wa Laila", 808.0), Song("Kazem Al Saher", "Ana Wa Laila", 809.0))
        assertIsIt(Song("A\$AP Rocky", "Taylor Swif", 155.0), Song("A\$AP Rocky", "Tailor Swif", 156.0))
        assertIsIt(Song("SEVENTEEN", "아주 NICE", 192.0), Song("SEVENTEEN", "VERY NICE", 193.0))
    }

    @Test fun `a name in another script is still the song when it is as long`() {
        assertIsIt(Song("米津玄師", "Lemon", 255.8), Song("Kenshi Yonezu", "Lemon", 257.0))
        assertIsIt(Song("BTS", "봄날", 274.1), Song("BTS", "Spring Day", 275.0))
        assertIsIt(Song("뉴진스", "어텐션", 180.1), Song("NewJeans", "Attention", 181.0))
        assertIsIt(Song("Umm Kulthum", "Enta Omri", 3551.0), Song("Om Kolthoum", "انت عمري", 3552.0))
        assertIsIt(Song("薛之謙", "演員", 261.2), Song("薛之谦", "演员", 262.0))
        assertIsIt(
            Song("Yoko Takahashi", "A Cruel Angel's Thesis", 246.0),
            Song("Yoko Takahashi", "残酷な天使のテーゼ - Zankoku na Tenshi no Thesis", 246.0),
        )
    }

    @Test fun `another song by the artist, or somebody else's of that name, is not`() {
        assertIsNot(Song("T. Rex", "20th Century Boy - 2002 Remaster", 217.0), Song("T. Rex", "Children of the Revolution", 149.0))
        assertIsNot(
            Song("Eagles", "Hotel California - Live On MTV, 1994", 432.0),
            Song("Eagles", "Take It To The Limit (Live From The Forum, Inglewood, CA, 9/12, 14, 15/2018)", 262.0),
        )
        assertIsNot(Song("スピッツ", "チェリー", 259.9), Song("Spitz", "Mahouno Kotoba", 244.0))
        assertIsNot(Song("Björk", "Jóga", 306.0), Song("Anoushka Shankar", "Jóga", 256.0))
        assertIsNot(Song("Garth Brooks", "The Dance", 224.0), Song("Charlotte Martin", "The Dance", 275.0))
        assertIsNot(Song("宇多田ヒカル", "First Love", 258.0), Song("ReAmped Covers", "First Love", 238.0))
        assertIsNot(Song("中島みゆき", "糸", 307.4), Song("フォレスタ", "糸", 221.0))
    }

    /** As answered, but for the lengths: these songs aren't in any catalogue. */
    @Test fun `with both names other ones an equal length makes no song of it`() {
        assertIsNot(Song("Rihanna", "Emergency Room", 295.0), Song("T.I.", "Live Your Life (feat. Rihanna)", 295.0))
        assertIsNot(Song("Hazelwick", "Ghosts", 244.0), Song("Hazel", "Cabalgando Con Fantasmas", 244.0))
    }

    /** Pairs from above without a length, as a file with no tags or a row that says none has it. */
    @Test fun `without the lengths only names that may be the same will do`() {
        assertIsIt(Song("米津玄師", "Lemon"), Song("Kenshi Yonezu", "Lemon", 257.0))
        assertIsIt(Song("뉴진스", "어텐션", 180.1), Song("NewJeans", "Attention"))
        assertIsNot(Song("Björk", "Jóga"), Song("Anoushka Shankar", "Jóga", 256.0))
        assertIsNot(Song("T. Rex", "20th Century Boy - 2002 Remaster", 217.0), Song("T. Rex", "Children of the Revolution"))
        // Made up: names without a letter or digit, and titles that are all in brackets.
        assertIsIt(Song("!!!", "?"), Song("!!!", "?"))
        assertIsNot(Song("Peter Schilling", "(Intro)"), Song("Peter Schilling", "(Outro)"))
    }

    /** Every search answers with Kanye West's "Father Stretch My Hands Pt. 1", 2:16 (a real answer, see ExplicitBadgeTest). */
    @Test fun `the export adds only songs the search answered with, and names the others as not found`() {
        val answer = javaClass.classLoader!!.getResource("fixtures/search_songs_explicit_twins.json")!!.readText()
        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest) =
                MockResponse().setBody(if (request.path!!.contains("playlist/create")) """{"playlistId":"PLmade"}""" else answer)
        }
        server.start()
        val token = mock<TokenManager>()
        val cookies = mock<YouTubeCookieHelper>()
        runBlocking {
            whenever(token.getYouTubeCookie()).thenReturn("SAPISID=fake")
            whenever(token.getYouTubeIdentity()).thenReturn(null)
        }
        whenever(cookies.extractSapiSid(any())).thenReturn("fake")
        whenever(cookies.generateAuthHeader(any())).thenReturn("SAPISIDHASH fake")
        val client = InnerTubeClient(OkHttpClient(), token, cookies).also {
            it.apiBaseOverride = server.url("/youtubei/v1").toString().trimEnd('/')
        }

        val itself = YouTubeExportSong("Kanye West", "Father Stretch My Hands, Pt. 1")
        val otherScript = YouTubeExportSong("カニエ・ウェスト", "Father Stretch My Hands Pt. 1", durationMs = 135_920)
        val somebodysEdit = YouTubeExportSong("kitchen edits", "Kanye West - Father Stretch My Hands (Garage Edit)")
        val coverInOtherScript = YouTubeExportSong("カバー隊", "Father Stretch My Hands Pt. 1", durationMs = 201_000)
        try {
            val r = runBlocking {
                YouTubeMusicPlaylistExport(client).export("Mix", listOf(itself, somebodysEdit, coverInOtherScript))
            }
            val left = listOf(somebodysEdit, coverInOtherScript).map { YouTubeExportMiss(it, Why.NOT_FOUND) }
            assertEquals(YouTubeMusicExportResult.Created("PLmade", added = 1, left), r)
            assertEquals(
                YouTubeMusicExportResult.Created("PLmade", added = 1, emptyList()),
                runBlocking { YouTubeMusicPlaylistExport(client).export("Mix", listOf(otherScript)) },
            )
        } finally {
            server.shutdown()
        }
    }
}
