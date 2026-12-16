package com.stash.core.data.db.dao

import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import com.stash.core.data.db.StashDatabase
import com.stash.core.data.db.entity.TrackBlocklistEntity
import com.stash.core.data.db.entity.TrackEntity
import com.stash.core.data.db.ftsPrefixMatch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The mix builder's song search against a real full-text index: [ftsPrefixMatch] for the typed text, then
 * [TrackDao.searchSongCards]. It matches while a word is still being typed, reads at most the limit, keeps the
 * library search's rules (the Download switch, the blocklist), and no typed character changes what it means.
 */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [33])
class TrackDaoSongCardSearchTest {

    private lateinit var db: StashDatabase
    private lateinit var dao: TrackDao

    @Before fun setUp() {
        db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), StashDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        dao = db.trackDao()
    }

    @After fun tearDown() { db.close() }

    /** What the picker runs for [typed]: the titles it gets back, or none when nothing can be asked. */
    private suspend fun find(typed: String, includeStreamable: Boolean = true, limit: Int = 20): List<String> {
        val match = ftsPrefixMatch(typed) ?: return emptyList()
        return dao.searchSongCards(match, includeStreamable, limit).first().map { it.title }
    }

    @Test fun `the last word matches as the start of a word, the others as whole words`() = runTest {
        song(1, "Nights", "Frank Ocean", album = "Blonde")
        song(2, "Night Moves", "Bob Seger")
        song(3, "Knights of Cydonia", "Muse")
        song(4, "Midnight City", "M83")

        assertThat(find("nigh")).containsExactly("Nights", "Night Moves") // the start of a word, not its middle
        assertThat(find("NIGH")).containsExactly("Nights", "Night Moves")
        assertThat(find("frank nigh")).containsExactly("Nights")
        assertThat(find("blon")).containsExactly("Nights") // the album's words count, as in the library search
        assertThat(find("fran nights")).isEmpty() // only the last word is a start
    }

    @Test fun `at most the limit, most played first`() = runTest {
        (1L..30L).forEach { song(it, "Song $it", "Same Artist", plays = it.toInt()) }

        val found = find("same", limit = 20)

        assertThat(found).hasSize(20)
        assertThat(found).containsExactlyElementsIn((30 downTo 11).map { "Song $it" }).inOrder()
    }

    @Test fun `a card reads its words and both covers`() = runTest {
        song(1, "Nights", "Frank Ocean", artPath = "/art/1.jpg", artUrl = "http://c/1.jpg")

        val card = dao.searchSongCards(ftsPrefixMatch("nigh")!!, includeStreamable = false, limit = 20).first().single()

        assertThat(card).isEqualTo(SongCardRow("Frank Ocean", "Nights", "/art/1.jpg", "http://c/1.jpg"))
    }

    @Test fun `quotes, stars, hyphens, colons and operator words are plain text`() = runTest {
        song(1, "Nights", "Frank Ocean")
        song(2, "Night Moves", "Bob Seger")
        song(3, "Title Fight", "Nightjar")
        song(4, "Ok Computer", "Radiohead")
        song(5, "Back in Black", "AC/DC")
        song(6, "Don't Stop Me Now", "Queen")
        val nigh = setOf("Nights", "Night Moves", "Title Fight")

        val cases = mapOf(
            "nigh" to nigh,
            "\"nigh" to nigh, // an unclosed quote: a malformed MATCH if it reached the query
            "nigh\"" to nigh,
            "nigh*" to nigh,
            "-nigh" to nigh, // not NOT
            "^nigh" to nigh,
            "(nigh)" to nigh,
            "title:nigh" to setOf("Title Fight"), // not a column filter (that would be Nights and Night Moves)
            "ok -computer" to setOf("Ok Computer"), // not "ok but not computer"
            "ok*computer" to setOf("Ok Computer"),
            "nights OR computer" to emptySet(), // OR is a word: no song has all three
            "nights NEAR computer" to emptySet(),
            "NEAR" to emptySet(),
            "ac/dc" to setOf("Back in Black"),
            "don't" to setOf("Don't Stop Me Now"),
            "back in bla" to setOf("Back in Black"),
            "nigh;DROP TABLE tracks" to emptySet(),
            "*" to emptySet(),
            "\"" to emptySet(),
            "-" to emptySet(),
            ":" to emptySet(),
            "\"*\"" to emptySet(),
        )
        cases.forEach { (typed, expected) ->
            assertWithMessage(typed).that(find(typed).toSet()).isEqualTo(expected)
        }
        // Still there after the semicolon one.
        assertThat(find("nigh").toSet()).isEqualTo(nigh)
    }

    @Test fun `letters of any script are words`() = runTest {
        song(1, "Halo", "Beyoncé")
        song(2, "夜に駆ける", "YOASOBI")

        assertThat(find("beyoncé")).containsExactly("Halo")
        assertThat(find("夜に")).containsExactly("夜に駆ける")
    }

    @Test fun `the Download switch's rule is the library search's`() = runTest {
        song(1, "Nights", "Frank Ocean", downloaded = true)
        song(2, "Night Moves", "Bob Seger", downloaded = false, streamable = true, checkedAt = 1_000_000L)
        song(3, "Nightcall", "Kavinsky", downloaded = false, streamable = false, checkedAt = 1_000_000L) // unavailable
        song(4, "Nightswimming", "R.E.M.", downloaded = false, streamable = false, checkedAt = null) // not checked yet

        assertThat(find("nigh", includeStreamable = false)).containsExactly("Nights") // Download: on the phone only
        assertThat(find("nigh", includeStreamable = true)).containsExactly("Nights", "Night Moves")
        for (includeStreamable in listOf(false, true)) {
            val match = ftsPrefixMatch("nigh")!!
            val library = dao.search(match, includeStreamable).first().map { it.title }.toSet()
            assertWithMessage("includeStreamable=$includeStreamable")
                .that(find("nigh", includeStreamable).toSet()).isEqualTo(library)
        }
    }

    @Test fun `blocked songs and songs with no artist or title are left out`() = runTest {
        song(1, "Nights", "Frank Ocean")
        song(2, "Nightcall", "Kavinsky")
        db.trackBlocklistDao().insert(
            TrackBlocklistEntity(
                canonicalKey = "kavinsky|nightcall", artist = "Kavinsky", title = "Nightcall",
                blockedAt = 1L, blockedFrom = "OTHER",
            ),
        )
        song(3, "Night Fever", "  ")
        song(4, " ", "Nightjar")

        assertThat(find("nigh")).containsExactly("Nights")
    }

    private suspend fun song(
        id: Long,
        title: String,
        artist: String,
        album: String = "",
        plays: Int = 0,
        downloaded: Boolean = true,
        streamable: Boolean = false,
        checkedAt: Long? = null,
        artPath: String? = null,
        artUrl: String? = null,
    ) {
        dao.insert(
            TrackEntity(
                id = id,
                title = title,
                artist = artist,
                album = album,
                canonicalTitle = title.lowercase().trim(),
                canonicalArtist = artist.lowercase().trim(),
                playCount = plays,
                isDownloaded = downloaded,
                isStreamable = streamable,
                isStreamableCheckedAt = checkedAt,
                albumArtPath = artPath,
                albumArtUrl = artUrl,
            ),
        )
    }
}
