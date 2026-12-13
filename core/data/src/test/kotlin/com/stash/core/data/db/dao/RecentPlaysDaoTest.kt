package com.stash.core.data.db.dao

import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.stash.core.data.db.StashDatabase
import com.stash.core.data.db.entity.ListeningEventEntity
import com.stash.core.data.db.entity.PlaylistEntity
import com.stash.core.data.db.entity.PlaylistTrackCrossRef
import com.stash.core.data.db.entity.TrackEntity
import com.stash.core.data.listening.ListeningDay
import com.stash.core.data.listening.ListeningHistoryRepository
import com.stash.core.data.listening.PlayedFrom
import com.stash.core.data.listening.RecentPlay
import com.stash.core.model.MusicSource
import com.stash.core.model.PlaylistType
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.Instant
import java.time.ZoneOffset

/**
 * Home's mixed "Your listening" rail (v83, owner's option A 2026-12-10): what the newest listens were played from,
 * an album, a playlist or the Liked list once each, every other listen its song.
 */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [33])
class RecentPlaysDaoTest {

    private lateinit var db: StashDatabase
    private lateinit var dao: ListeningHistoryDao
    private lateinit var repo: ListeningHistoryRepository

    @Before fun setUp() {
        db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), StashDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        dao = db.listeningHistoryDao()
        repo = ListeningHistoryRepository(dao, { 0L }, { ZoneOffset.UTC })
    }

    @After fun tearDown() = db.close()

    private suspend fun track(id: Long, art: String? = "https://art/$id") {
        db.trackDao().insert(
            TrackEntity(
                id = id, title = "T$id", artist = "A$id", album = "", durationMs = 200_000,
                canonicalTitle = "t$id", canonicalArtist = "a$id", albumArtUrl = art,
            ),
        )
    }

    private suspend fun playlist(
        id: Long,
        name: String,
        type: PlaylistType = PlaylistType.CUSTOM,
        songs: List<Long> = emptyList(),
        active: Boolean = true,
        hidden: Boolean = false,
    ) {
        db.playlistDao().insert(
            PlaylistEntity(
                id = id, name = name, source = MusicSource.BOTH, sourceId = "p$id", type = type,
                trackCount = songs.size, isActive = active, userHidden = hidden,
            ),
        )
        songs.forEachIndexed { i, t ->
            db.playlistDao().insertCrossRef(PlaylistTrackCrossRef(id, t, position = i, addedAt = Instant.ofEpochMilli(1_000L * (i + 1))))
        }
    }

    private suspend fun listen(trackId: Long, startedAt: Long, from: PlayedFrom? = null) {
        db.listeningEventDao().insert(
            ListeningEventEntity(
                trackId = trackId, startedAt = startedAt, completedAt = startedAt + 30_000,
                localDay = startedAt / ListeningDay.MS_PER_DAY, localMinute = 0,
                playedFromKind = from?.kind, playedFromId = from?.id, playedFromName = from?.name, playedFromArtist = from?.artist,
            ),
        )
    }

    private fun album(name: String, artist: String, id: String? = null) = PlayedFrom(PlayedFrom.Kind.ALBUM, id, name, artist)
    private fun inPlaylist(id: Long, name: String, mix: Boolean = false) =
        PlayedFrom(if (mix) PlayedFrom.Kind.MIX else PlayedFrom.Kind.PLAYLIST, id.toString(), name)

    /**
     * The DAO's rows newest first, as the repository orders them: Robolectric's SQLite (3.8.7) was seen returning
     * the joined rows out of order (ListeningHistorySql.RECENT_PLAYS).
     */
    private suspend fun rows(limit: Int = 24, window: Int = 1_000) =
        dao.observeRecentPlays(limit, window).first().sortedWith(compareByDescending<RecentPlayRow> { it.lastPlayedAt }.thenBy { it.track.id })

    @Test fun `an album, a playlist and the Liked list are one row each, songs one each, newest first`() = runTest {
        (1L..8L).forEach { track(it) }
        playlist(9, "Road trip", songs = listOf(4, 5))
        // Album: the case of its name and artist set aside.
        listen(1, 1_000, album("Dummy", "Portishead"))
        listen(2, 2_000, album("DUMMY", "portishead", "YOUTUBE:MPREb_x"))
        listen(3, 3_000) // a song on its own (before v83, or a single)
        listen(4, 4_000, inPlaylist(9, "Road trip"))
        listen(5, 5_000, inPlaylist(9, "Road trip"))
        listen(6, 6_000, PlayedFrom(PlayedFrom.Kind.LIKED, PlayedFrom.LIKED_ALL))
        listen(7, 7_000, PlayedFrom(PlayedFrom.Kind.LIKED, "SPOTIFY"))
        listen(8, 8_000, PlayedFrom(PlayedFrom.Kind.RADIO, name = "Portishead"))
        listen(3, 9_000, PlayedFrom.NONE) // the same song again

        val rows = rows()
        assertEquals(listOf(3L, 8L, 7L, 5L, 2L), rows.map { it.track.id })
        assertEquals(listOf(null, null, "liked", "playlist", "album"), rows.map { it.fromKind })
        assertEquals(listOf(9_000L, 8_000L, 7_000L, 5_000L, 2_000L), rows.map { it.lastPlayedAt })
        // The album as its newest listen named it, with its catalog id.
        assertEquals("YOUTUBE:MPREb_x", rows[4].fromId)
        assertEquals("DUMMY", rows[4].fromName)
        // The playlist's name and size as the library has them now.
        assertEquals("Road trip", rows[3].playlistName)
        assertEquals(2, rows[3].playlistSongs)
    }

    @Test fun `a playlist that is gone gives its listens back to their songs`() = runTest {
        (1L..4L).forEach { track(it) }
        playlist(10, "Off", active = false)
        playlist(11, "Hidden", hidden = true)
        listen(1, 1_000, inPlaylist(10, "Off"))
        listen(2, 2_000, inPlaylist(11, "Hidden"))
        listen(3, 3_000, inPlaylist(12, "Deleted"))
        listen(4, 4_000, inPlaylist(12, "Deleted"))
        val rows = rows()
        assertEquals(listOf(4L, 3L, 2L, 1L), rows.map { it.track.id })
        assertTrue(rows.all { it.fromKind == null })
    }

    @Test fun `an album with no name is its songs`() = runTest {
        track(1); track(2)
        listen(1, 1_000, album("", "Portishead"))
        listen(2, 2_000, album("", "Portishead"))
        assertEquals(listOf(2L, 1L), rows().map { it.track.id })
    }

    @Test fun `only the newest listens are read, and the rows are cut to the limit`() = runTest {
        (1L..5L).forEach { track(it) }
        (1L..5L).forEach { listen(it, it * 1_000) }
        assertEquals(listOf(5L, 4L), rows(window = 2).map { it.track.id })
        assertEquals(listOf(5L, 4L, 3L), rows(limit = 3).map { it.track.id })
    }

    @Test fun `a playlist's covers come in its order, each once, and the Liked list counts every like once`() = runTest {
        (1L..6L).forEach { track(it, art = if (it == 3L) "https://art/2" else "https://art/$it") }
        playlist(9, "Road trip", songs = listOf(1, 2, 3, 4, 5, 6))
        assertEquals(listOf("https://art/1", "https://art/2", "https://art/4", "https://art/5"), dao.playlistCovers(9, 4))

        playlist(20, "Liked", type = PlaylistType.LIKED_SONGS, songs = listOf(1, 2, 3))
        playlist(21, "Stash likes", type = PlaylistType.STASH_LIKED, songs = listOf(3, 4))
        assertEquals(4, dao.likedCount())
        // Newest like first, each cover once: song 3's (= 2's, liked at 3 s), then 4's (2 s), then 1's (1 s).
        assertEquals(listOf("https://art/2", "https://art/4", "https://art/1"), dao.likedCovers(4))
    }

    @Test fun `the repository turns rows into cards with their covers and counts`() = runTest {
        (1L..5L).forEach { track(it) }
        playlist(9, "Daily Discover", type = PlaylistType.STASH_MIX, songs = listOf(1, 2, 3, 4, 5))
        playlist(20, "Liked", type = PlaylistType.LIKED_SONGS, songs = listOf(1, 2))
        listen(1, 1_000, album("Dummy", "Portishead", "SAVED:7"))
        listen(2, 2_000, inPlaylist(9, "Daily Discover", mix = true))
        listen(3, 3_000, PlayedFrom(PlayedFrom.Kind.LIKED, PlayedFrom.LIKED_ALL))
        listen(4, 4_000)

        val cards = repo.observeRecentPlays().first()
        assertEquals(4, cards.size)
        assertEquals(RecentPlay.Song::class, cards[0]::class)
        val liked = cards[1] as RecentPlay.Liked
        assertEquals(2, liked.songs)
        assertEquals(listOf("https://art/2", "https://art/1"), liked.covers)
        val mix = cards[2] as RecentPlay.Playlist
        assertEquals(9L, mix.playlistId)
        assertTrue(mix.mix)
        assertEquals(5, mix.songs)
        assertEquals(listOf("https://art/1", "https://art/2", "https://art/3", "https://art/4"), mix.covers)
        assertEquals(RecentPlay.Album("Dummy", "Portishead", "SAVED:7", cards[3].track, 1_000L), cards[3])
    }

    // ── Query plan (the same guard as ListeningHistoryBrowseTest) ─────

    @Test fun `the rail reads only the newest listens off the started_at index`() {
        val sql = ListeningHistorySql.RECENT_PLAYS
        val args = Regex(":([A-Za-z]+)").findAll(sql).map { it.groupValues[1] }.toList()
            .map<String, Any> { if (it == "window") 1_000L else 24L }.toTypedArray()
        val p = db.openHelper.readableDatabase.query("EXPLAIN QUERY PLAN $sql", args).use { c ->
            val detail = c.getColumnIndexOrThrow("detail")
            buildList { while (c.moveToNext()) add(c.getString(detail)) }
        }
        assertTrue("should read the started_at index: $p", p.any { "index_listening_events_started_at" in it })
        assertFalse("scans the whole history: $p", p.any { Regex("""SCAN (TABLE )?listening_events(?! USING)""").containsMatchIn(it) })
    }
}
