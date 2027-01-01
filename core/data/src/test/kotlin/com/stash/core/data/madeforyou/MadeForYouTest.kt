package com.stash.core.data.madeforyou

import com.google.common.truth.Truth.assertThat
import com.stash.core.data.db.dao.TrackDao
import com.stash.core.data.db.entity.TrackEntity
import com.stash.core.data.lastfm.LastFmApiClient
import com.stash.core.data.library.RenamedSongs
import com.stash.core.model.MusicSource
import com.stash.core.model.Track
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Before
import org.junit.Test

class MadeForYouTest {

    private val server = MockWebServer()
    private var token: String? = "tok"

    /** title -> (id, mine) */
    private val library = mutableMapOf("halah" to (1L to true), "glue" to (2L to true), "myth" to (3L to false))
    private val unreal = setOf("nope", "nope 2", "nope 3")
    private val looked = mutableListOf<String>()
    private val saved = mutableListOf<String>()
    private lateinit var made: MadeForYou

    @Before fun setUp() {
        server.start()
        val client = MadeForYouClient(OkHttpClient(), MadeForYouConfig(server.url("/").toString().trimEnd('/'))) { token }
        made = MadeForYou(
            client = client,
            library = { title, _ -> library[title.lowercase()]?.let { PickLibrary.Owned(it.first, it.second, "art-${it.first}") } },
            catalog = { title, _ ->
                looked += title
                when {
                    title.lowercase() in unreal -> PickCatalog.Found.No
                    title == "Offline" -> PickCatalog.Found.Unknown
                    else -> PickCatalog.Found.Yes("https://art/$title")
                }
            },
            save = { saved += it.title; 100L + saved.size },
            savePlaylist = { existing, _, ids, art -> kept = Triple(existing, ids, art); ids.sum() },
        )
    }

    private var kept: Triple<Long?, List<Long>, String?>? = null

    @After fun tearDown() = server.shutdown()

    private fun song(title: String, mine: Boolean, why: String = "why $title") =
        """{"title":"$title","artist":"A","from_library":$mine,"why":"$why"}"""

    private fun answer(vararg songs: String, did: String = "", left: Int = 39) = MockResponse().setHeader("Content-Type", "application/json")
        .setBody("""{"name":"Low Lamps","note":"Slow ones, because you play them late.","did":"$did","songs":[${songs.joinToString(",")}],"allowance":{"left":$left,"of":40,"resets_at":9}}""")

    private val brief = Brief("Slow songs", lean = listOf("Slowdive"), avoid = listOf("Bicep"), count = 4)

    @Test fun `picks are sorted against the phone, and the request carries the summary and the brief`() = runBlocking {
        server.enqueue(answer(song("Halah", true), song("Glue", false), song("Myth", false), song("Alison", false), song("Offline", false)))

        val v = (made.make("the summary of listening, long enough", brief) as Answer.Ok).value

        assertThat(v.name).isEqualTo("Low Lamps")
        assertThat(v.allowance?.left).isEqualTo(39)
        assertThat(v.picks.map { Triple(it.title, it.isNew, it.trackId) }).containsExactly(
            Triple("Halah", false, 1L),
            Triple("Glue", false, 2L), // offered as new, but theirs
            Triple("Myth", true, 3L), // a row an earlier new song left: still new, and not looked up again
            Triple("Alison", true, null),
            Triple("Offline", true, null), // the catalog did not answer: kept
        ).inOrder()
        assertThat(v.picks[3].art).isEqualTo("https://art/Alison")
        assertThat(looked).containsExactly("Alison", "Offline")
        val req = server.takeRequest(2, TimeUnit.SECONDS)!!
        assertThat(req.path).isEqualTo("/v1/playlist")
        assertThat(req.getHeader("X-Stash-Pass")).isEqualTo("tok")
        val body = req.body.readUtf8()
        assertThat(body).contains(""""profile":"the summary of listening, long enough"""")
        assertThat(body).contains(""""ask":"Slow songs"""")
        assertThat(body).contains(""""lean":["Slowdive"]""")
        assertThat(body).contains(""""avoid":["Bicep"]""")
        assertThat(server.requestCount).isEqualTo(1)
    }

    @Test fun `enough picks that are not real or already theirs get one top-up, told which`() = runBlocking {
        server.enqueue(answer(song("Halah", true), song("Glue", false), song("Nope", false), song("Nope 2", false), song("Alison", false)))
        server.enqueue(answer(song("Halah", true), song("Glue", true), song("Alison", false), song("Sugar", false), song("Nope 3", false), did = "Filled it up", left = 38))

        val v = (made.make("the summary of listening, long enough", brief) as Answer.Ok).value

        assertThat(v.picks.map { it.title }).containsExactly("Halah", "Glue", "Alison", "Sugar").inOrder()
        assertThat(v.did).isEmpty()
        assertThat(v.allowance?.left).isEqualTo(38)
        server.takeRequest()
        val second = server.takeRequest(2, TimeUnit.SECONDS)!!.body.readUtf8()
        assertThat(second).contains(""""owned":[{"title":"Glue","artist":"A"}]""")
        assertThat(second).contains(""""missing":[{"title":"Nope","artist":"A"},{"title":"Nope 2","artist":"A"}]""")
        assertThat(second).contains(""""prior":[{"title":"Halah","artist":"A","from_library":true},{"title":"Glue","artist":"A","from_library":true},{"title":"Alison","artist":"A"}]""")
        // Alison was checked for the first answer and is not looked up again.
        assertThat(looked.count { it == "Alison" }).isEqualTo(1)
        assertThat(server.requestCount).isEqualTo(2)
    }

    @Test fun `a change keeps untouched songs as they were and never brings back a removed one`() = runBlocking {
        val current = Version("Low Lamps", "", listOf(
            Pick("Halah", "A", "the first line", isNew = false, trackId = 1, art = "art-1"),
            Pick("Alison", "A", "kept line", isNew = true, art = "https://art/Alison"),
        ), null)
        val removed = listOf(Pick("Sugar", "A", "", isNew = true))
        server.enqueue(answer(song("Halah", true, "rewritten"), song("Alison", false, "rewritten"), song("Sugar", false), song("Katy Song", false), did = "Added a slower one"))
        // So short a playlist is asked for a top-up; it is refused here at once (left unanswered, the test waited two minutes).
        server.enqueue(MockResponse().setResponseCode(502).setBody("""{"error":"ai_failed"}"""))

        val v = (made.change("the summary of listening, long enough", brief, current, "Calmer", removed) as Answer.Ok).value

        assertThat(v.did).isEqualTo("Added a slower one")
        assertThat(v.picks.map { it.title to it.why }).containsExactly("Halah" to "the first line", "Alison" to "kept line", "Katy Song" to "why Katy Song").inOrder()
        assertThat(looked).containsExactly("Katy Song")
        val body = server.takeRequest(2, TimeUnit.SECONDS)!!.body.readUtf8()
        assertThat(body).contains(""""change":"Calmer"""")
        assertThat(body).contains(""""removed":[{"title":"Sugar","artist":"A"}]""")
    }

    @Test fun `the worker's refusals are told apart`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(401).setBody("""{"error":"not_supporter"}"""))
        server.enqueue(MockResponse().setResponseCode(429).setBody("""{"error":"allowance_used","allowance":{"left":0,"of":40,"resets_at":5}}"""))
        server.enqueue(MockResponse().setResponseCode(429).setBody("""{"error":"month_full"}"""))
        server.enqueue(MockResponse().setResponseCode(429).setBody("""{"error":"slow_down"}"""))
        server.enqueue(MockResponse().setResponseCode(502).setBody("""{"error":"ai_failed"}"""))
        server.enqueue(MockResponse().setBody("""{"allowance":{"left":12,"of":40,"resets_at":5}}"""))

        assertThat(made.make("p", brief)).isEqualTo(Answer.NotSupporter)
        assertThat(made.make("p", brief)).isEqualTo(Answer.AllowanceUsed(Allowance(0, 40, 5)))
        assertThat(made.make("p", brief)).isEqualTo(Answer.MonthFull)
        assertThat(made.make("p", brief)).isEqualTo(Answer.SlowDown)
        assertThat(made.make("p", brief)).isEqualTo(Answer.Failed)
        assertThat(made.allowance()).isEqualTo(Answer.Ok(Allowance(12, 40, 5)))
        token = null
        assertThat(made.make("p", brief)).isEqualTo(Answer.NotSupporter)
        assertThat(server.requestCount).isEqualTo(6)
    }

    /** What the Worker answers while no one person has a limit (infra/ai-playlists, AI_UNLIMITED_UNTIL): there is no number to show. */
    @Test fun `without an allowance in the answers, playlists are made all the same`() = runBlocking {
        val whole = """{"name":"Low Lamps","note":"n","did":"","songs":[${song("Halah", true)},${song("Myth", false)},${song("Alison", false)},${song("Offline", false)}],"allowance":null}"""
        server.enqueue(MockResponse().setHeader("Content-Type", "application/json").setBody("""{"allowance":null}"""))
        server.enqueue(MockResponse().setHeader("Content-Type", "application/json").setBody(whole))
        server.enqueue(stream("start" to "{}", "done" to whole))
        server.enqueue(MockResponse().setResponseCode(429).setBody("""{"error":"month_full","allowance":null}"""))

        // Not known, which the screen takes as no counter; NotSupporter would close it.
        assertThat(made.allowance()).isEqualTo(Answer.Failed)
        val plain = (made.make("p", brief) as Answer.Ok).value
        val live = (made.make("p", brief) { } as Answer.Ok).value
        for (v in listOf(plain, live)) {
            assertThat(v.picks.map { it.title }).containsExactly("Halah", "Myth", "Alison", "Offline").inOrder()
            assertThat(v.allowance).isNull()
        }
        assertThat(made.make("p", brief)).isEqualTo(Answer.MonthFull)
        assertThat(server.requestCount).isEqualTo(4)
    }

    @Test fun `keeping saves the new songs and makes a playlist in order`() = runBlocking {
        val id = made.keep("Low Lamps", listOf(Pick("Halah", "A", "", isNew = false, trackId = 1), Pick("Alison", "A", "", isNew = true), Pick("Myth", "A", "", isNew = true, trackId = 3)))

        assertThat(saved).containsExactly("Alison")
        assertThat(id).isEqualTo(1L + 101L + 3L)
    }

    @Test fun `a saved playlist gets a cover from its songs, and saving again replaces the same playlist`() = runBlocking {
        val picks = listOf(Pick("Halah", "A", "", isNew = false, trackId = 1, art = "a.jpg"), Pick("Myth", "A", "", isNew = true, trackId = 3, art = "https://art/Myth"), Pick("Blue", "A", "", isNew = false, trackId = 4, art = "a.jpg"))

        made.keep("Low Lamps", picks, existing = 77L)

        assertThat(kept).isEqualTo(Triple(77L, listOf(1L, 3L, 4L), "a.jpg|https://art/Myth"))
    }

    @Test fun `a change that asks for a longer playlist keeps every song it returns, and the note comes back`() = runBlocking {
        val current = Version("Low Lamps", "", (1..4).map { Pick("Old $it", "A", "", isNew = false, trackId = it.toLong()) }, null)
        (1..9).forEach { library["old $it"] = it.toLong() to true }
        server.enqueue(answer(*(1..9).map { song("Old $it", true) }.toTypedArray(), did = "Made it 9"))

        val made = (made.change("profile", brief, current, "make it 9 songs", emptyList()) as Answer.Ok).value

        assertThat(made.picks).hasSize(9)
        assertThat(made.note).isEqualTo("Slow ones, because you play them late.")
        assertThat(server.requestCount).isEqualTo(1)
    }

    @Test fun `a song the library has under two names is in the playlist once`() = runBlocking {
        library["glue (remastered)"] = 2L to true
        server.enqueue(answer(song("Halah", true), song("Glue", true), song("Glue (Remastered)", true), song("Alison", false)))
        val landed = mutableListOf<String>()

        val v = (made.make("the summary of listening, long enough", brief.copy(balance = "mine")) { if (it is Live.Landed) landed += it.pick.title } as Answer.Ok).value

        assertThat(v.picks.map { it.title }).containsExactly("Halah", "Glue", "Alison").inOrder()
        assertThat(landed).containsNoDuplicates()
    }

    @Test fun `the words name the number of songs the playlist has, not the number written`() = runBlocking {
        val current = Version("Low Lamps", "", (1..12).map { Pick("Old $it", "A", "", isNew = false, trackId = it.toLong()) }, null)
        (1..13).forEach { library["old $it"] = it.toLong() to true }
        server.enqueue(answer(*((1..13).map { song("Old $it", true) } + song("Nope", false)).toTypedArray(), did = "Now 14 songs, with 2 songs from 1914 and 114 songs left out"))

        val v = (made.change("profile", brief, current, "longer", emptyList()) as Answer.Ok).value

        assertThat(v.picks).hasSize(13)
        assertThat(v.did).isEqualTo("Now 13 songs, with 2 songs from 1914 and 114 songs left out")
    }

    @Test fun `upload-style names are left out of the summary`() {
        assertThat(ListeningSummary.clean("Fade Into You")).isTrue()
        assertThat(ListeningSummary.clean("Sigur Rós")).isTrue()
        assertThat(ListeningSummary.clean("【MV】★ full album ★ 2019 ▶▶ [HD]")).isFalse()
        assertThat(ListeningSummary.clean("x".repeat(71))).isFalse()
        assertThat(ListeningSummary.clean(" ")).isFalse()
    }

    private fun stream(vararg events: Pair<String, String>) = MockResponse().setHeader("Content-Type", "text/event-stream; charset=utf-8")
        .setBody(events.joinToString("") { (name, data) -> "event: $name\ndata: $data\n\n" })

    @Test fun `made live, each song is told once it holds up, in order, and the playlist is the same`() = runBlocking {
        val whole = """{"name":"Low Lamps","note":"n","did":"","songs":[${song("Halah", true)},${song("Nope", false)},${song("Alison", false)}],"allowance":{"left":39,"of":40,"resets_at":9}}"""
        server.enqueue(
            stream(
                "start" to "{}",
                "thought" to """{"text":"Halah is the centre. "}""",
                "song" to song("Halah", true).replace("}", ""","aside":"Starting where you loop."}"""),
                "song" to song("Nope", false),
                "song" to song("Alison", false),
                "done" to whole,
            ),
        )
        val heard = java.util.Collections.synchronizedList(ArrayList<Live>())

        val v = (made.make("the summary of listening, long enough", brief.copy(count = 2)) { heard += it } as Answer.Ok).value

        assertThat(server.takeRequest(2, TimeUnit.SECONDS)!!.getHeader("Accept")).isEqualTo("text/event-stream")
        assertThat(v.picks.map { it.title }).containsExactly("Halah", "Alison").inOrder()
        assertThat(heard.filterIsInstance<Live.Thought>().map { it.text }).containsExactly("Halah is the centre. ")
        val landed = heard.filterIsInstance<Live.Landed>()
        assertThat(landed.map { it.pick.title }).containsExactly("Halah", "Alison").inOrder() // the one that is not real never lands
        assertThat(landed[0].aside).isEqualTo("Starting where you loop.")
        assertThat(landed[1].pick.art).isEqualTo("https://art/Alison")
        assertThat(looked).containsExactly("Nope", "Alison") // each looked up once, as it arrived
        assertThat(server.requestCount).isEqualTo(1)
    }

    @Test fun `a change made live tells its thinking and each song, and keeps untouched songs as they were`() = runBlocking {
        val current = Version("Low Lamps", "", listOf(
            Pick("Halah", "A", "the first line", isNew = false, trackId = 1, art = "art-1"),
            Pick("Alison", "A", "kept line", isNew = true, art = "https://art/Alison"),
        ) + (1..6).map { Pick("Old $it", "A", "", isNew = false, trackId = 10L + it) }, null)
        val removed = listOf(Pick("Sugar", "A", "", isNew = true))
        // Long enough that nothing is asked for a second time.
        val rest = (1..6).map { song("Old $it", true) }
        val whole = """{"name":"Other","note":"n","did":"Added a slower one","songs":[${(listOf(song("Halah", true, "rewritten"), song("Sugar", false), song("Alison", false, "rewritten")) + rest + song("Katy Song", false)).joinToString(",")}]}"""
        server.enqueue(
            stream(
                "start" to "{}",
                "thought" to """{"text":"It wants something slower at the end. "}""",
                "song" to song("Halah", true, "rewritten"),
                "song" to song("Sugar", false),
                "song" to song("Alison", false, "rewritten"),
                *rest.map { "song" to it }.toTypedArray(),
                "song" to song("Katy Song", false).replace("}", ""","aside":"The slow one, last."}"""),
                "done" to whole,
            ),
        )
        val heard = java.util.Collections.synchronizedList(ArrayList<Live>())

        val v = (made.change("the summary of listening, long enough", brief, current, "Slower at the end", removed) { heard += it } as Answer.Ok).value

        val asked = server.takeRequest(2, TimeUnit.SECONDS)!!
        assertThat(asked.getHeader("Accept")).isEqualTo("text/event-stream")
        assertThat(asked.body.readUtf8()).contains(""""change":"Slower at the end"""")
        assertThat(heard.filterIsInstance<Live.Thought>().map { it.text }).containsExactly("It wants something slower at the end. ")
        val landed = heard.filterIsInstance<Live.Landed>()
        // The one taken out by hand never lands; the kept ones land as they were.
        assertThat(landed.map { it.pick.title }).containsExactly("Halah", "Alison", "Old 1", "Old 2", "Old 3", "Old 4", "Old 5", "Old 6", "Katy Song").inOrder()
        assertThat(landed[0].pick.why).isEqualTo("the first line")
        assertThat(landed.last().aside).isEqualTo("The slow one, last.")
        assertThat(v.did).isEqualTo("Added a slower one")
        assertThat(v.picks.map { it.title }).containsExactly("Halah", "Alison", "Old 1", "Old 2", "Old 3", "Old 4", "Old 5", "Old 6", "Katy Song").inOrder()
        assertThat(v.picks.take(2).map { it.why }).containsExactly("the first line", "kept line").inOrder()
        assertThat(looked).containsExactly("Katy Song")
        assertThat(server.requestCount).isEqualTo(1)
    }

    @Test fun `a stream that ends without an answer, or with an error, is a failure`() = runBlocking {
        server.enqueue(stream("start" to "{}", "song" to song("Halah", true)))
        assertThat(made.make("the summary of listening, long enough", brief) { }).isEqualTo(Answer.Failed)
        server.enqueue(stream("start" to "{}", "error" to """{"error":"ai_failed"}"""))
        assertThat(made.make("the summary of listening, long enough", brief) { }).isEqualTo(Answer.Failed)
        // A Worker that does not stream answers as before.
        server.enqueue(answer(song("Halah", true), song("Glue", true), song("Myth", false), song("Alison", false)))
        assertThat(made.make("the summary of listening, long enough", brief) { }).isInstanceOf(Answer.Ok::class.java)
    }

    @Test fun `the key Home and Library know these playlists by does not change`() {
        // core:ui's MadePlaylistCover keeps a copy of it (MADE_FOR_YOU_PREFIX): change them together.
        assertThat(MadeForYou.SOURCE_PREFIX).isEqualTo("opus_")
    }

    @Test fun `a new playlist is told what the last ones used, in the first ask and in the top-up`() = runBlocking {
        server.enqueue(answer(song("Halah", true), song("Nope", false), song("Nope 2", false), song("Nope 3", false)))
        server.enqueue(answer(song("Halah", true), song("Alison", false), song("Myth", false), song("Glue", true)))

        made.make("the summary of listening, long enough", brief, used = listOf(WireSong("Fade Into You", "Mazzy Star", fromLibrary = true)), said = listOf("Old: a note"))

        repeat(2) {
            assertThat(server.takeRequest(2, TimeUnit.SECONDS)!!.body.readUtf8()).contains(""""used":[{"title":"Fade Into You","artist":"Mazzy Star","from_library":true}],"said":["Old: a note"]""")
        }
    }

    @Test fun `a playlist with new songs is planned first, and chosen from songs looked up for the plan`() = runBlocking {
        val plan = MockResponse().setHeader("Content-Type", "application/json").setBody("""{"idea":"The quiet end.","artists":["Low","Grouper"]}""")
        val asked = mutableListOf<List<String>>()
        fun maker(found: Int) = MadeForYou(
            client = MadeForYouClient(OkHttpClient(), MadeForYouConfig(server.url("/").toString().trimEnd('/'))) { token },
            library = { _, _ -> null }, catalog = { _, _ -> PickCatalog.Found.Yes(null) }, save = { 1L }, savePlaylist = { _, _, _, _ -> 1L },
            candidates = { artists -> asked += artists; List(found) { WireSong("Song $it", "Low") } },
        )
        val live = java.util.Collections.synchronizedList(mutableListOf<Live>())

        server.enqueue(plan)
        server.enqueue(answer(song("Song 1", false), song("Song 2", false)))
        val v = (maker(MadeForYou.ENOUGH_CANDIDATES).make("the summary of listening, long enough", brief.copy(count = 2)) { live += it } as Answer.Ok).value

        assertThat(v.picks.map { it.title }).containsExactly("Song 1", "Song 2").inOrder()
        assertThat(asked).containsExactly(listOf("Low", "Grouper"))
        assertThat(live.filterIsInstance<Live.Looking>().single().artists).containsExactly("Low", "Grouper").inOrder()
        assertThat(server.takeRequest(2, TimeUnit.SECONDS)!!.body.readUtf8()).contains(""""plan":true""")
        val second = server.takeRequest(2, TimeUnit.SECONDS)!!.body.readUtf8()
        assertThat(second).contains(""""idea":"The quiet end."""")
        assertThat(second).contains(""""candidates":[{"title":"Song 0","artist":"Low"}""")
        assertThat(second).doesNotContain(""""plan":true""")

        // Too few found (the lookups failed): asked the old way, held to no list.
        server.enqueue(plan)
        server.enqueue(answer(song("Alison", false)))
        maker(3).make("the summary of listening, long enough", brief)
        server.takeRequest(2, TimeUnit.SECONDS)
        assertThat(server.takeRequest(2, TimeUnit.SECONDS)!!.body.readUtf8()).doesNotContain("candidates")

        // Only their own songs: nothing new to look up, so no plan.
        server.enqueue(answer(song("Halah", true)))
        made.make("the summary of listening, long enough", brief.copy(balance = "mine"))
        assertThat(server.takeRequest(2, TimeUnit.SECONDS)!!.body.readUtf8()).doesNotContain(""""plan":true""")
        Unit
    }

    /** One that chooses among [found], all of them real. */
    private fun choosing(found: List<WireSong>, looked: MutableList<String> = mutableListOf()) = MadeForYou(
        client = MadeForYouClient(OkHttpClient(), MadeForYouConfig(server.url("/").toString().trimEnd('/'))) { token },
        library = { _, _ -> null }, catalog = { title, _ -> looked += title; if (title.lowercase() in unreal) PickCatalog.Found.No else PickCatalog.Found.Yes("https://art/$title") },
        save = { 1L }, savePlaylist = { _, _, _, _ -> 1L }, candidates = { artists -> found.filter { it.artist in artists } },
    )

    @Test fun `the songs it was chosen from are kept to swap in, one an artist first, never one that was taken out`() = runBlocking<Unit> {
        val found = List(MadeForYou.ENOUGH_CANDIDATES) { WireSong("Song $it", if (it % 4 == 0) "Grouper" else "Low") } + WireSong("Nope", "Grouper")
        server.enqueue(MockResponse().setHeader("Content-Type", "application/json").setBody("""{"idea":"The quiet end.","artists":["Low","Grouper"]}"""))
        server.enqueue(answer("""{"title":"Song 1","artist":"Low","from_library":false,"why":""}""", """{"title":"Song 2","artist":"Low","from_library":false,"why":""}"""))
        val maker = choosing(found)
        val v = (maker.make("the summary of listening, long enough", brief.copy(count = 2)) as Answer.Ok).value
        assertThat(v.pool.map { it.title }).doesNotContain("Song 1")
        assertThat(v.pool).hasSize(found.size - 2)

        val out = Pick("Song 0", "Grouper", "", isNew = true)
        val spares = maker.spares(v, out = listOf(out))
        assertThat(spares).hasSize(MadeForYou.SPARES)
        assertThat(spares.all { it.isNew && it.art != null }).isTrue()
        assertThat(spares.map { it.artist }.take(2)).containsExactly("Grouper", "Low").inOrder() // none by Grouper is in it yet
        assertThat(spares.map { it.title }).containsNoneOf("Song 0", "Song 1", "Song 2", "Nope")
        assertThat(maker.spares(v, emptyList(), avoid = listOf("low")).map { it.artist }.toSet()).containsExactly("Grouper")
    }

    @Test fun `a song or two short, it is filled up from the songs it was chosen from, and nothing more is asked`() = runBlocking<Unit> {
        val found = List(MadeForYou.ENOUGH_CANDIDATES) { WireSong("Song $it", if (it % 4 == 0) "Grouper" else "Low") }
        server.enqueue(MockResponse().setHeader("Content-Type", "application/json").setBody("""{"idea":"The quiet end.","artists":["Low","Grouper"]}"""))
        fun low(n: Int, artist: String = "Low") = """{"title":"Song $n","artist":"$artist","from_library":false,"why":""}"""
        // Four were asked for. One of them is by the artist left out, so three are left.
        server.enqueue(answer(low(1), low(2), low(3), low(90, artist = "Bicep")))
        val live = java.util.Collections.synchronizedList(mutableListOf<Live>())
        val v = (choosing(found).make("the summary of listening, long enough", brief) { live += it } as Answer.Ok).value
        assertThat(v.picks).hasSize(4)
        assertThat(v.picks.take(3).map { it.title }).containsExactly("Song 1", "Song 2", "Song 3").inOrder()
        assertThat(v.picks.last().artist).isEqualTo("Grouper") // the artist it has least of
        assertThat(v.picks.last().why).isNotEmpty()
        assertThat(v.pool.map { it.title }).doesNotContain(v.picks.last().title)
        assertThat(live.filterIsInstance<Live.Landed>().last().pick).isEqualTo(v.picks.last()) // its groove is cut too
        assertThat(server.requestCount).isEqualTo(2) // the plan and the playlist
    }

    @Test fun `with no songs kept to swap in, those of its new songs' artists are looked up`() = runBlocking<Unit> {
        val v = Version("Low Lamps", "", listOf(Pick("Lullaby", "Low", "", isNew = true), Pick("Halah", "Mazzy Star", "", isNew = false, trackId = 1)), null)
        val spares = choosing(listOf(WireSong("Lullaby", "Low"), WireSong("Words", "Low"), WireSong("Fade Into You", "Mazzy Star"))).spares(v, emptyList())
        assertThat(spares.map { it.title }).containsExactly("Words")
        assertThat(spares.single().why).isEqualTo("Another by Low.")
        assertThat(server.requestCount).isEqualTo(0)
    }

    @Test fun `an artist left out is not in the playlist, even when the answer has them`() = runBlocking<Unit> {
        server.enqueue(answer(song("Halah", true), """{"title":"Glue","artist":"Bicep","from_library":true,"why":""}""", song("Alison", false)))
        server.enqueue(answer(song("Myth", false)))
        val v = (made.make("the summary of listening, long enough", brief.copy(balance = "mine")) as Answer.Ok).value
        assertThat(v.picks.map { it.title }).contains("Halah")
        assertThat(v.picks.map { it.artist }).doesNotContain("Bicep")
    }

    @Test fun `who is left out and the songs to swap in are kept with the playlist`() = runBlocking<Unit> {
        val dir = java.nio.file.Files.createTempDirectory("mfy").toFile()
        val store = SavedPlaylists(dir, flowOf(listOf(1L)))
        val one = SavedPlaylist(1, "Low Lamps", picks = listOf(SavedPick("Halah", "Mazzy Star")), avoid = listOf("Drake"), spares = listOf(SavedPick("Words", "Low", isNew = true, art = "https://art/words")))
        store.put(one)
        assertThat(store.get(1)).isEqualTo(one)
        // One kept before there were any.
        java.io.File(dir, "1.json").writeText("""{"playlistId":1,"name":"Old","picks":[]}""")
        assertThat(store.get(1)!!.spares).isEmpty()
        dir.deleteRecursively()
    }

    @Test fun `without a supporter token the phone asks under its install id, and is told what is free`() = runBlocking {
        val client = MadeForYouClient(OkHttpClient(), MadeForYouConfig(server.url("/").toString().trimEnd('/')), install = { "0f8fad5b-d9cb-469f-a165-70867728950e" }) { null }
        server.enqueue(MockResponse().setHeader("Content-Type", "application/json").setBody("""{"allowance":{"left":2,"of":3,"resets_at":9,"free":true}}"""))

        assertThat((client.allowance() as Answer.Ok).value).isEqualTo(Allowance(left = 2, of = 3, resetsAt = 9, free = true))
        val req = server.takeRequest(2, TimeUnit.SECONDS)!!
        assertThat(req.getHeader("X-Stash-Install")).isEqualTo("0f8fad5b-d9cb-469f-a165-70867728950e")
        assertThat(req.getHeader("X-Stash-Pass")).isNull()
        // A pass the Worker says has run out is fetched again, once, and the call is made with the new one.
        val asked = mutableListOf<Boolean>()
        val supporter = MadeForYouClient(OkHttpClient(), MadeForYouConfig(server.url("/").toString().trimEnd('/')), install = { "0f8fad5b-d9cb-469f-a165-70867728950e" }) { fresh -> asked += fresh; if (fresh) "new" else "old" }
        server.enqueue(MockResponse().setResponseCode(401).setBody("""{"error":"pass_expired"}"""))
        server.enqueue(MockResponse().setHeader("Content-Type", "application/json").setBody("""{"allowance":{"left":38,"of":40,"resets_at":9}}"""))
        assertThat((supporter.allowance() as Answer.Ok).value.left).isEqualTo(38)
        assertThat(asked).containsExactly(false, true).inOrder()
        assertThat(server.takeRequest(2, TimeUnit.SECONDS)!!.getHeader("X-Stash-Pass")).isEqualTo("old")
        server.takeRequest(2, TimeUnit.SECONDS)!!.let { assertThat(it.getHeader("X-Stash-Pass")).isEqualTo("new"); assertThat(it.getHeader("X-Stash-Install")).isNull() }
        // With neither, nothing is asked.
        token = null
        assertThat(made.allowance()).isEqualTo(Answer.NotSupporter)
        assertThat(server.requestCount).isEqualTo(3)
    }

    @Test fun `the songs of the playlists saved last come back newest first, without repeats`() = runBlocking {
        val dir = java.nio.file.Files.createTempDirectory("mfy").toFile()
        val store = SavedPlaylists(dir, flowOf(listOf(1L, 2L)))
        store.put(SavedPlaylist(1, "Old", note = "The first note.", picks = listOf(SavedPick("Halah", "Mazzy Star"), SavedPick("Glue", "Bicep"))))
        java.io.File(dir, "1.json").setLastModified(1_000)
        store.put(SavedPlaylist(2, "New", picks = listOf(SavedPick("Alison", "Slowdive"), SavedPick("halah", "mazzy star"))))

        assertThat(store.recentSongs().map { it.title }).containsExactly("Alison", "halah", "Glue").inOrder()
        assertThat(store.recentSongs(except = 2).map { it.title }).containsExactly("Halah", "Glue").inOrder()
        assertThat(store.recentNotes()).containsExactly("Old: The first note.")
        assertThat(SavedPlaylists(java.io.File(dir, "none"), flowOf(listOf(1L, 2L))).recentSongs()).isEmpty()
        dir.deleteRecursively()
        Unit
    }

    @Test fun `earlier playlists that cloud songs may be behind are left out when asked`() = runBlocking {
        val dir = java.nio.file.Files.createTempDirectory("mfy").toFile()
        val store = SavedPlaylists(dir, flowOf(listOf(1L, 2L)))
        store.put(SavedPlaylist(1, "Before", note = "An older note.", picks = listOf(SavedPick("Glue", "Bicep"))))
        store.put(SavedPlaylist(2, "Since", note = "A newer note.", picks = listOf(SavedPick("Halah", "Mazzy Star")), withoutCloud = true))

        assertThat(store.recentSongs(withoutCloud = true).map { it.title }).containsExactly("Halah")
        assertThat(store.recentNotes(withoutCloud = true)).containsExactly("Since: A newer note.")
        assertThat(store.recentSongs()).hasSize(2)
        dir.deleteRecursively()
        Unit
    }

    /** The app's own [MadeForYou], where songs 90 and up play from the listener's cloud storage. */
    private fun withCloud() = MadeForYou(
        client = MadeForYouClient(OkHttpClient(), MadeForYouConfig(server.url("/").toString().trimEnd('/'))) { token },
        library = { title, _ -> library[title.lowercase()]?.let { PickLibrary.Owned(it.first, it.second, null) } },
        catalog = { _, _ -> PickCatalog.Found.Yes(null) }, save = { 1L }, savePlaylist = { _, _, _, _ -> 1L },
        load = { ids -> ids.map { Track(id = it, title = "t$it", artist = "a", source = if (it >= 90) MusicSource.CLOUD else MusicSource.YOUTUBE) } },
    )

    @Test fun `no request holds a cloud song, whatever part of it one was in`() = runBlocking {
        fun own(title: String, id: Long) = WireSong(title, "A", fromLibrary = true, trackId = id)
        val around = listOf(AroundList("Drives", listOf(own("Halah", 1), own("Attic Tape", 90))), AroundList("Only mine", listOf(own("Garage Demo", 91))))
        server.enqueue(answer(song("Halah", true), song("Glue", true)))
        withCloud().make("the summary of listening, long enough", brief.copy(balance = "mine", around = around), used = listOf(own("Glue", 2), own("Cellar Take", 92)))

        val body = server.takeRequest(2, TimeUnit.SECONDS)!!.body.readUtf8()
        assertThat(body).contains(""""around":[{"name":"Drives","songs":[{"title":"Halah","artist":"A","from_library":true}]}]""")
        assertThat(body).contains(""""used":[{"title":"Glue","artist":"A","from_library":true}]""")
        // Nor the number that tells them apart on this phone
        assertThat(body.lowercase()).doesNotContain("trackid")
        Unit
    }

    @Test fun `a change leaves cloud songs out of what it sends, and where they were in the playlist`() = runBlocking {
        fun own(title: String, id: Long) = Pick(title, "A", "", isNew = false, trackId = id)
        val current = Version("Low Lamps", "", listOf(own("Attic Tape", 90), own("Halah", 1), own("Garage Demo", 91), own("Glue", 2)), null)
        server.enqueue(answer(song("Halah", true), song("Alison", false), song("Sugar", false), did = "Took one out"))
        // So short a playlist is asked for a top-up, refused here at once.
        server.enqueue(MockResponse().setResponseCode(502).setBody("""{"error":"ai_failed"}"""))

        val v = (withCloud().change("the summary of listening, long enough", brief, current, "Calmer", removed = listOf(own("Cellar Take", 92))) as Answer.Ok).value

        val body = server.takeRequest(2, TimeUnit.SECONDS)!!.body.readUtf8()
        assertThat(body).contains(""""prior":[{"title":"Halah","artist":"A","from_library":true},{"title":"Glue","artist":"A","from_library":true}]""")
        assertThat(body).doesNotContain("removed")
        for (title in listOf("Attic Tape", "Garage Demo", "Cellar Take")) assertThat(body).doesNotContain(title)
        assertThat(v.picks.map { it.title }).containsExactly("Attic Tape", "Halah", "Garage Demo", "Alison", "Sugar").inOrder()
    }

    @Test fun `a song had only in the cloud is not one the Worker is told they have`() {
        val cloud = TrackEntity(id = 90, title = "Halah", artist = "Mazzy Star", source = MusicSource.CLOUD, isDownloaded = true, playCount = 5)
        assertThat(MadeForYou.owned(listOf(cloud))).isNull()
        assertThat(MadeForYou.owned(listOf(cloud, cloud.copy(id = 1, source = MusicSource.YOUTUBE)))?.trackId).isEqualTo(1L)
    }

    @Test fun `while Stash Bot is off nothing is asked, not even for a pass`() = runBlocking {
        var on = false
        var passes = 0
        val client = MadeForYouClient(
            OkHttpClient(), MadeForYouConfig(server.url("/").toString().trimEnd('/')), install = { "0f8fad5b-d9cb-469f-a165-70867728950e" }, on = { on },
        ) { passes++; null }
        assertThat(client.allowance()).isEqualTo(Answer.Off)
        assertThat(client.playlist(PlaylistRequest("the summary of listening, long enough"))).isEqualTo(Answer.Off)
        assertThat(server.requestCount).isEqualTo(0)
        assertThat(passes).isEqualTo(0)

        on = true
        server.enqueue(MockResponse().setHeader("Content-Type", "application/json").setBody("""{"allowance":{"left":2,"of":7,"resets_at":9,"free":true}}"""))
        assertThat(client.allowance()).isInstanceOf(Answer.Ok::class.java)
        assertThat(server.requestCount).isEqualTo(1)
    }

    @Test fun `in a playlist made very long by hand, the songs past the most that is sent stay where they were`() = runBlocking {
        val current = Version("Low Lamps", "", List(Brief.MAX_COUNT + 3) { Pick("Song $it", "A", "", isNew = false, trackId = it + 1L) }, null)
        server.enqueue(answer(*Array(Brief.MAX_COUNT - 1) { song("Song ${it + 1}", true) }, did = "Took the first one out"))
        val known = MadeForYou(
            client = MadeForYouClient(OkHttpClient(), MadeForYouConfig(server.url("/").toString().trimEnd('/'))) { token },
            library = { _, _ -> null }, catalog = { _, _ -> PickCatalog.Found.Yes(null) }, save = { 1L }, savePlaylist = { _, _, _, _ -> 1L },
        )

        val v = (known.change("the summary of listening, long enough", brief, current, "Without the first one", emptyList()) as Answer.Ok).value

        val body = server.takeRequest(2, TimeUnit.SECONDS)!!.body.readUtf8()
        assertThat(body).contains("\"Song 49\"")
        assertThat(body).doesNotContain("\"Song 50\"")
        assertThat(v.picks.map { it.title }).isEqualTo(List(Brief.MAX_COUNT + 2) { "Song ${it + 1}" })
    }

    @Test fun `a kept playlist has the songs the library has in it, each with what was kept of it`() {
        fun track(id: Long, title: String, artist: String = "Mazzy Star") = Track(id = id, title = title, artist = artist, albumArtUrl = "https://art/$id")
        val kept = SavedPlaylist(
            7, "Low Lamps", note = "Slow ones",
            picks = listOf(
                SavedPick("Halah", "Mazzy Star", "You liked it", trackId = 1, art = "a"),
                SavedPick("Alison", "Slowdive", "New to you", isNew = true, art = "b"), // it had no row yet
                SavedPick("Glue", "Bicep", "On repeat", trackId = 3, art = "c"),
            ),
        )
        // Glue was taken out elsewhere, Alison has a row by now, and two songs were put in by hand.
        val now = kept.withSongsOf(listOf(track(1, "Halah"), track(8, "Alison (2005 Remaster)", "Slowdive"), track(9, "Halah (Live)"), track(4, "Myth", "Beach House")))

        assertThat(now.note).isEqualTo("Slow ones")
        assertThat(now.picks).containsExactly(
            SavedPick("Halah", "Mazzy Star", "You liked it", trackId = 1, art = "a"),
            SavedPick("Alison", "Slowdive", "New to you", isNew = true, trackId = 8, art = "b"),
            SavedPick("Halah (Live)", "Mazzy Star", trackId = 9, art = "https://art/9"),
            SavedPick("Myth", "Beach House", trackId = 4, art = "https://art/4"),
        ).inOrder()
        // The library couldn't be read, or has no such playlist: as it was kept.
        assertThat(kept.withSongsOf(emptyList())).isEqualTo(kept)
        // One song, whatever the library has it as twice: the page tells its rows apart by title and artist.
        assertThat(kept.withSongsOf(listOf(track(1, "Halah"), track(12, "halah"))).picks).hasSize(1)
    }

    /** The summary says what the listener calls a song, so an answer with it names the song that way. */
    @Test fun `a song the listener renamed is still theirs when it comes back`() = runBlocking<Unit> {
        val row = TrackEntity(id = 7, title = "Birds Test", artist = "A", isDownloaded = true)
        val renamed = mockk<RenamedSongs> {
            coEvery { all() } returns listOf(RenamedSongs.Renamed(row, cameAs = row.copy(title = "Starlings", artist = "Elbow")))
        }
        val trackDao = mockk<TrackDao> { coEvery { findAllByCanonicalIdentity(any(), any()) } returns emptyList() }
        val lastFm = mockk<LastFmApiClient>()
        val client = MadeForYouClient(OkHttpClient(), MadeForYouConfig(server.url("/").toString().trimEnd('/'))) { token }
        server.enqueue(answer(song("Birds Test", true)))

        val v = (MadeForYou(client, trackDao, mockk(relaxed = true), lastFm, mockk(relaxed = true), renamed)
            .make("the summary of listening, long enough", brief.copy(count = 1, balance = "mine")) as Answer.Ok).value

        assertThat(v.picks.map { Triple(it.title, it.isNew, it.trackId) }).containsExactly(Triple("Birds Test", false, 7L))
        coVerify(exactly = 0) { lastFm.getTrackInfo(any(), any(), any(), any(), any()) }
    }
}
