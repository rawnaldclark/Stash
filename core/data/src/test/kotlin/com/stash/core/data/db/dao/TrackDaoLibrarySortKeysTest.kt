package com.stash.core.data.db.dao

import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.stash.core.data.db.StashDatabase
import com.stash.core.data.db.entity.TrackEntity
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.Instant

/**
 * What the Library's per-list sorts read from the database (2026-12):
 * - [TrackDao.getAllArtists] carries each credit's newest song, plays and latest play, for the
 *   Artists tab's Recently added, Most played and Recently played.
 * - The Songs feed's Recently added order (the database's own) and an artist page's Album order
 *   break ties by row id, so they come out the same on every read; the feed's tie-break must not
 *   cost the date index its ordering (a whole-library sort on every write at 66,703 songs).
 */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [33])
class TrackDaoLibrarySortKeysTest {

    private lateinit var db: StashDatabase
    private lateinit var dao: TrackDao

    @Before fun setUp() {
        db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), StashDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        dao = db.trackDao()
    }

    @After fun tearDown() { db.close() }

    // ── getAllArtists ───────────────────────────────────────────────────

    @Test fun `each credit carries its newest song, its plays and its latest play`() = runTest {
        insert(1, artist = "Drake", added = 100, plays = 3, lastPlayed = 500)
        insert(2, artist = "Drake", added = 900, plays = 4, lastPlayed = 200)
        insert(3, artist = "Drake", added = 300, plays = 0, lastPlayed = null)
        // The same act under an album-artist credit is a pair of its own.
        insert(4, artist = "Someone", albumArtist = "Drake", added = 50, plays = 1, lastPlayed = 700)
        // Never played.
        insert(5, artist = "Eve", added = 400)
        insert(6, artist = "Eve", added = 600)

        val rows = dao.getAllArtists(includeNotDownloaded = false, libraryOnly = false).first()
            .associateBy { it.artist to it.albumArtist }

        val drake = rows.getValue("Drake" to "")
        assertEquals(900L, drake.latestDateAdded)
        assertEquals(7, drake.totalPlays)
        assertEquals(500L, drake.lastPlayed)

        val credit = rows.getValue("Someone" to "Drake")
        assertEquals(Triple(50L, 1, 700L), Triple(credit.latestDateAdded, credit.totalPlays, credit.lastPlayed))

        val eve = rows.getValue("Eve" to "")
        assertEquals(600L, eve.latestDateAdded)
        assertEquals(0, eve.totalPlays)
        assertEquals(null, eve.lastPlayed)
    }

    @Test fun `the sort keys follow the Download switch with the counts`() = runTest {
        insert(1, artist = "Drake", added = 100, plays = 2, lastPlayed = 100)
        insert(2, artist = "Drake", added = 900, plays = 5, lastPlayed = 900, downloaded = false)

        val download = dao.getAllArtists(includeNotDownloaded = false, libraryOnly = false).first().single()
        val streamOnly = dao.getAllArtists(includeNotDownloaded = true, libraryOnly = false).first().single()

        assertEquals(Triple(100L, 2, 100L), Triple(download.latestDateAdded, download.totalPlays, download.lastPlayed))
        assertEquals(Triple(900L, 7, 900L), Triple(streamOnly.latestDateAdded, streamOnly.totalPlays, streamOnly.lastPlayed))
    }

    // ── Ties ────────────────────────────────────────────────────────────

    @Test fun `songs added together come newest row first, the same on every read`() = runTest {
        // One sync: the same date. Inserted out of id order.
        listOf(3L, 1L, 4L, 2L).forEach { insert(it, artist = "A", added = 1_000) }
        insert(5, artist = "A", added = 2_000)

        assertEquals(listOf(5L, 4L, 3L, 2L, 1L), dao.getLibraryByDateAdded().first().map { it.id })
        assertEquals(listOf(5L, 4L, 3L, 2L, 1L), dao.getLibraryWithOnlineByDateAdded().first().map { it.id })
    }

    @Test fun `an artist page's songs of one album and title come in row order`() = runTest {
        insert(3, artist = "Drake", album = "Views", title = "Intro")
        insert(1, artist = "Drake", album = "Views", title = "Intro")
        insert(2, artist = "Drake", album = "Views", title = "Hotline Bling")
        insert(4, artist = "Drake", album = "Scorpion", title = "Intro")

        val page = dao.getByArtist("Drake", includeNotDownloaded = false, libraryOnly = false).first()

        assertEquals(listOf(4L, 2L, 1L, 3L), page.map { it.id })
    }

    /**
     * The date index lists equal dates in rowid order, and `id` is the rowid: `date_added DESC, id
     * DESC` is still a backwards walk of that index, never a sort of the whole library.
     */
    @Test fun `the songs feed's tie-break adds no sort to its plan`() {
        val downloadedFeed = """
            SELECT t.id FROM tracks t
            LEFT JOIN track_blocklist bl
                ON bl.canonical_key = (t.canonical_artist || '|' || t.canonical_title)
                OR (bl.spotify_uri IS NOT NULL AND bl.spotify_uri = t.spotify_uri)
                OR (bl.youtube_id  IS NOT NULL AND bl.youtube_id  = t.youtube_id)
            WHERE bl.canonical_key IS NULL AND (t.is_downloaded = 1 OR t.source = 'CLOUD')
        """
        val onlineFeed = "SELECT t.id FROM tracks t WHERE $IN_LIBRARY"
        for (feed in listOf(downloadedFeed, onlineFeed)) {
            val before = plan("$feed ORDER BY t.date_added DESC")
            val after = plan("$feed ORDER BY t.date_added DESC, t.id DESC")
            assertEquals("$after vs $before", before.count { "TEMP B-TREE" in it }, after.count { "TEMP B-TREE" in it })
            assertTrue("$after", after.none { "TEMP B-TREE FOR ORDER BY" in it })
        }
    }

    // ── Helpers ─────────────────────────────────────────────────────────

    private fun plan(sql: String): List<String> =
        db.openHelper.readableDatabase.query("EXPLAIN QUERY PLAN $sql").use { c ->
            val detail = c.getColumnIndexOrThrow("detail")
            buildList { while (c.moveToNext()) add(c.getString(detail)) }
        }

    private suspend fun insert(
        id: Long,
        artist: String,
        albumArtist: String = "",
        album: String = "Album",
        title: String = "Title $id",
        added: Long = 0,
        plays: Int = 0,
        lastPlayed: Long? = null,
        downloaded: Boolean = true,
    ) {
        dao.insert(
            TrackEntity(
                id = id,
                title = title,
                artist = artist,
                album = album,
                albumArtist = albumArtist,
                canonicalTitle = title.lowercase(),
                canonicalArtist = artist.lowercase(),
                dateAdded = Instant.ofEpochMilli(added),
                playCount = plays,
                lastPlayed = lastPlayed?.let(Instant::ofEpochMilli),
                isDownloaded = downloaded,
                filePath = if (downloaded) "/music/$id.flac" else null,
            ),
        )
    }
}
