package com.stash.core.data.db.dao

import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.stash.core.data.db.StashDatabase
import com.stash.core.data.db.entity.ArtistGenreEntity
import com.stash.core.data.db.entity.ArtistGenreEntity.Companion.FAILED_RETRY_MS
import com.stash.core.data.db.entity.ArtistGenreEntity.Companion.STATUS_FAILED
import com.stash.core.data.db.entity.ArtistGenreEntity.Companion.STATUS_TAGGED
import com.stash.core.data.db.entity.ArtistGenreEntity.Companion.STATUS_UNTAGGABLE
import com.stash.core.data.db.entity.ArtistGenreEntity.Companion.TAGGED_REFRESH_MS
import com.stash.core.data.db.entity.ArtistGenreEntity.Companion.UNTAGGABLE_RETRY_MS
import com.stash.core.data.db.entity.ListeningEventEntity
import com.stash.core.data.db.entity.TrackEntity
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * `ArtistGenreDao`: which listened artists [ArtistGenreDao.missingArtists] hands the worker (keyed
 * like the cache, most-listened first, retry ages honoured), and the NOCASE upsert.
 */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [33])
class ArtistGenreDaoTest {

    private lateinit var db: StashDatabase
    private lateinit var dao: ArtistGenreDao

    private val now = 1_800_000_000_000L
    private var nextTrackId = 1L

    @Before fun setUp() {
        db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), StashDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        dao = db.artistGenreDao()
    }

    @After fun tearDown() = db.close()

    /** A song by [artist] listened to [plays] times; returns its id. */
    private suspend fun listened(artist: String, plays: Int, origin: String? = null): Long {
        val id = nextTrackId++
        db.trackDao().insert(
            TrackEntity(
                id = id, title = "Song $id", artist = artist,
                canonicalTitle = "song $id", canonicalArtist = artist.lowercase(),
            ),
        )
        repeat(plays) { i ->
            db.listeningEventDao().insert(
                ListeningEventEntity(trackId = id, startedAt = now - 1_000L * (i + 1), originDevice = origin),
            )
        }
        return id
    }

    private fun row(name: String, status: String, fetchedAt: Long, genres: String = "[]") =
        ArtistGenreEntity(artistName = name, genres = genres, status = status, fetchedAt = fetchedAt)

    @Test fun `no history means nothing to fetch`() = runTest {
        assertTrue(dao.missingArtists(limit = 300, now = now).isEmpty())
    }

    @Test fun `most-listened artists come first, ties by name`() = runTest {
        listened("Bee", plays = 2)
        listened("Ant", plays = 2)
        listened("Cat", plays = 5)

        assertEquals(listOf("Cat", "Ant", "Bee"), dao.missingArtists(limit = 300, now = now))
    }

    @Test fun `credits collapse to the primary artist and add their listens`() = runTest {
        listened("Drake", plays = 1)
        listened("Drake, 21 Savage", plays = 1)
        listened("drake feat. Rihanna", plays = 1)
        listened("Future", plays = 2)

        // Drake: 3 listens across three credits, one key; Future: 2.
        assertEquals(listOf("Drake", "Future"), dao.missingArtists(limit = 300, now = now))
    }

    @Test fun `allowlisted comma names stay whole`() = runTest {
        listened("Earth, Wind & Fire", plays = 1)

        assertEquals(listOf("Earth, Wind & Fire"), dao.missingArtists(limit = 300, now = now))
    }

    @Test fun `blank artists are skipped and plays from another device count`() = runTest {
        listened("   ", plays = 4)
        listened("Web Artist", plays = 1, origin = "d_web00000000000")

        assertEquals(listOf("Web Artist"), dao.missingArtists(limit = 300, now = now))
    }

    @Test fun `limit caps the batch`() = runTest {
        listened("A", plays = 3)
        listened("B", plays = 2)
        listened("C", plays = 1)

        assertEquals(listOf("A", "B"), dao.missingArtists(limit = 2, now = now))
        assertTrue(dao.missingArtists(limit = 0, now = now).isEmpty())
    }

    /** A song of the library (downloaded) by [artist] that was never listened to. */
    private suspend fun inLibrary(artist: String, songs: Int = 1, downloaded: Boolean = true) {
        repeat(songs) {
            val id = nextTrackId++
            db.trackDao().insert(
                TrackEntity(
                    id = id, title = "Song $id", artist = artist, isDownloaded = downloaded,
                    canonicalTitle = "song $id", canonicalArtist = artist.lowercase(),
                ),
            )
        }
    }

    @Test fun `library artists never listened to are fetched too, after the listened ones, most songs first`() = runTest {
        listened("Listened Once", plays = 1)
        inLibrary("Few Songs", songs = 1)
        inLibrary("Many Songs", songs = 3)
        inLibrary("Listened Once", songs = 5) // also in the library: still one artist, listens come first

        assertEquals(
            listOf("Listened Once", "Many Songs", "Few Songs"),
            dao.missingArtists(limit = 300, now = now),
        )
    }

    @Test fun `library credits collapse to the primary artist like listened ones`() = runTest {
        inLibrary("Drake", songs = 1)
        inLibrary("Drake feat. Rihanna", songs = 1)
        inLibrary("drake, Future", songs = 1)
        inLibrary("Earth, Wind & Fire", songs = 1)

        assertEquals(listOf("Drake", "Earth, Wind & Fire"), dao.missingArtists(limit = 300, now = now))
    }

    @Test fun `songs that are not in the library do not bring their artist in`() = runTest {
        inLibrary("Just Streamed", songs = 2, downloaded = false) // no file, in no playlist

        assertTrue(dao.missingArtists(limit = 300, now = now).isEmpty())
    }

    @Test fun `library artists with fresh genres are not fetched again, stale and missing ones are`() = runTest {
        inLibrary("Fresh", songs = 1)
        inLibrary("Stale", songs = 1)
        inLibrary("Never", songs = 1)
        dao.upsertAll(
            listOf(
                row("FRESH", STATUS_TAGGED, fetchedAt = now - TAGGED_REFRESH_MS + 60_000),
                row("Stale", STATUS_TAGGED, fetchedAt = now - TAGGED_REFRESH_MS - 60_000),
            ),
        )

        assertEquals(listOf("Never", "Stale"), dao.missingArtists(limit = 300, now = now))
    }

    @Test fun `tagged artists are not fetched again within the refresh age, whatever the case`() = runTest {
        listened("Drake", plays = 1)
        listened("Future", plays = 1)
        dao.upsertAll(listOf(row("DRAKE", STATUS_TAGGED, fetchedAt = now - TAGGED_REFRESH_MS + 60_000)))

        assertEquals(listOf("Future"), dao.missingArtists(limit = 300, now = now))
    }

    @Test fun `tagged artists are refreshed after 180 days`() = runTest {
        listened("Drake", plays = 1)
        dao.upsertAll(listOf(row("Drake", STATUS_TAGGED, fetchedAt = now - TAGGED_REFRESH_MS - 60_000)))

        assertEquals(listOf("Drake"), dao.missingArtists(limit = 300, now = now))
    }

    @Test fun `Clear history also empties the genre cache and Home's saved shelves`() = runTest {
        listened("Drake", plays = 2)
        dao.upsertAll(listOf(row("Drake", STATUS_TAGGED, fetchedAt = now)))
        val shelvesDir = kotlin.io.path.createTempDirectory("home_shelves").toFile()
        val shelves = com.stash.core.data.home.HomeShelfStore(shelvesDir)
        shelves.write("new_from_artists", kotlinx.serialization.serializer<String>(), "Drake")
        // The repository as Hilt builds it.
        val history = com.stash.core.data.listening.ListeningHistoryRepository(db.listeningHistoryDao(), dao, shelves)

        assertEquals(2, history.deleteAll())

        assertTrue(dao.observeAll().first().isEmpty())
        // "New from your artists" named Drake: it goes with the history
        assertEquals(null, shelves.read("new_from_artists", kotlinx.serialization.serializer<String>()))
        shelvesDir.deleteRecursively()
    }

    @Test fun `deleting listens drops Because you like and keeps the artist-level shelves`() = runTest {
        listened("Drake", plays = 2)
        val shelvesDir = kotlin.io.path.createTempDirectory("home_shelves").toFile()
        val shelves = com.stash.core.data.home.HomeShelfStore(shelvesDir)
        val text = kotlinx.serialization.serializer<String>()
        shelves.write("new_from_artists", text, "Drake")
        shelves.write("because_you_like", text, "Song 1")
        // The repository as Hilt builds it.
        val history = com.stash.core.data.listening.ListeningHistoryRepository(db.listeningHistoryDao(), dao, shelves)

        // A delete that deletes nothing leaves it
        assertEquals(0, history.deleteDay(0))
        assertEquals("Song 1", shelves.read("because_you_like", text))
        // A range (as a day or one listen would): "Because you like" named a song played, maybe this one
        assertEquals(2, history.deleteRange(com.stash.core.data.listening.DayRange(0, 1_000_000)))
        assertNull(shelves.read("because_you_like", text))
        // New from your artists and the genre cache are artist-level: other days still use those artists
        assertEquals("Drake", shelves.read("new_from_artists", text))
        shelvesDir.deleteRecursively()
    }

    @Test fun `an untaggable artist waits its retry age`() = runTest {
        listened("Fresh Miss", plays = 1)
        listened("Old Miss", plays = 1)
        dao.upsertAll(
            listOf(
                row("Fresh Miss", STATUS_UNTAGGABLE, fetchedAt = now - UNTAGGABLE_RETRY_MS + 60_000),
                row("Old Miss", STATUS_UNTAGGABLE, fetchedAt = now - UNTAGGABLE_RETRY_MS - 60_000),
            ),
        )

        assertEquals(listOf("Old Miss"), dao.missingArtists(limit = 300, now = now))
    }

    @Test fun `a failed artist is retried after a day`() = runTest {
        listened("Recent Fail", plays = 1)
        listened("Old Fail", plays = 1)
        dao.upsertAll(
            listOf(
                row("Recent Fail", STATUS_FAILED, fetchedAt = now - FAILED_RETRY_MS + 60_000),
                row("Old Fail", STATUS_FAILED, fetchedAt = now - FAILED_RETRY_MS - 60_000),
            ),
        )

        assertEquals(listOf("Old Fail"), dao.missingArtists(limit = 300, now = now))
    }

    @Test fun `upsert replaces a row case-insensitively and get finds it in any case`() = runTest {
        dao.upsertAll(listOf(row("Drake", STATUS_UNTAGGABLE, fetchedAt = 1L)))
        dao.upsertAll(listOf(row("drake", STATUS_TAGGED, fetchedAt = 2L, genres = """[{"g":"hip-hop","w":1.0}]""")))

        val all = dao.observeAll().first()
        assertEquals(1, all.size)
        assertEquals(STATUS_TAGGED, all.single().status)
        assertEquals(STATUS_TAGGED, dao.get("DRAKE")?.status)
        assertNull(dao.get("Future"))
    }

    @Test fun `an empty upsert is a no-op`() = runTest {
        dao.upsertAll(emptyList())
        assertTrue(dao.observeAll().first().isEmpty())
    }

    @Test fun `artists that renamed songs came with are asked about too, after the listened ones`() = runTest {
        listened("Nobody Test", plays = 1)
        dao.upsertAll(listOf(row("Radiohead", status = ArtistGenreEntity.STATUS_TAGGED, fetchedAt = now)))

        assertEquals(listOf("Nobody Test", "Elbow"), dao.missingArtists(limit = 300, now = now, alsoOf = listOf("Elbow", "Radiohead", "elbow")))
    }
}
