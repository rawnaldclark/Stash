package com.stash.core.data.repository

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.stash.core.data.blocklist.BlocklistGuard
import com.stash.core.data.blocklist.FileDeleter
import com.stash.core.data.db.StashDatabase
import com.stash.core.data.db.entity.ListeningEventEntity
import com.stash.core.data.db.entity.PlaylistEntity
import com.stash.core.data.db.entity.PlaylistTrackCrossRef
import com.stash.core.data.db.entity.TrackEntity
import com.stash.core.data.library.FirstNames
import com.stash.core.data.library.SongEdit
import com.stash.core.data.repository.MusicRepository.CascadeRemovalSummary
import com.stash.core.data.sync.TrackMatcher
import com.stash.core.model.MusicSource
import com.stash.core.model.PlaylistType
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Library's question before a playlist is deleted promises that songs also in Liked Songs or another playlist stay. With
 * "Also block these songs" ticked they went too: out of every playlist, with their download, their like and their plays.
 */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [33])
class MusicRepositoryBlockWithPlaylistTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val fileDeleter = mockk<FileDeleter>(relaxed = true)
    private val matcher = TrackMatcher()
    private lateinit var db: StashDatabase
    private var trip = 0L
    private var liked = 0L
    private var gym = 0L

    @Before fun setUp() = runBlocking {
        db = Room.inMemoryDatabaseBuilder(context, StashDatabase::class.java).allowMainThreadQueries().build()
        trip = playlist("Road trip", PlaylistType.CUSTOM)
        liked = playlist("Liked Songs", PlaylistType.LIKED_SONGS)
        gym = playlist("Gym", PlaylistType.CUSTOM)
    }

    @After fun tearDown() {
        FirstNames.keep(emptyMap())
        db.close()
    }

    @Test fun `songs in Liked Songs or another playlist stay with their downloads and aren't blocked`() = runTest {
        val only = song("Only here", trip)
        val alsoLiked = song("Also liked", trip, liked)
        val alsoGym = song("Also in Gym", trip, gym)
        db.listeningEventDao().insert(ListeningEventEntity(trackId = alsoLiked, startedAt = 1_000L))

        val summary = repo().deletePlaylistWithCascade(trip, alsoBlacklist = true)

        assertEquals(CascadeRemovalSummary(deleted = 1, keptProtected = 1, keptElsewhere = 1, blacklisted = 1), summary)
        assertNull(db.playlistDao().getById(trip))
        assertNull(db.trackDao().getById(only))
        assertStays(alsoLiked, "Also liked", liked)
        assertStays(alsoGym, "Also in Gym", gym)
        assertEquals(1, plays(alsoLiked))
        assertEquals(listOf(keyOf("Only here")), db.trackBlocklistDao().getAllKeys())
        verify(exactly = 1) { fileDeleter.delete("/music/Only here.opus") }
    }

    /** The block goes by the song's words: the library would hide the liked row, and the next sync would unlink it. */
    @Test fun `a song whose other row is in Liked Songs is deleted but not blocked`() = runTest {
        val here = song("Karma Police", trip)
        val fromYouTube = song("Karma Police", liked, source = MusicSource.YOUTUBE)

        val summary = repo().deletePlaylistWithCascade(trip, alsoBlacklist = true)

        assertEquals(CascadeRemovalSummary(deleted = 1, keptProtected = 0, keptElsewhere = 0, blacklisted = 0), summary)
        assertNull(db.trackDao().getById(here))
        assertStays(fromYouTube, "Karma Police", liked)
        assertEquals(emptyList<String>(), db.trackBlocklistDao().getAllKeys())
    }

    /** The block goes by the names the song came with, so that is how its other row is found too. */
    @Test fun `a renamed song whose other row is in Liked Songs is deleted but not blocked`() = runTest {
        val here = song("Karma Police", trip)
        val row = checkNotNull(db.trackDao().getById(here))
        db.trackDao().update(row.copy(title = "Porch song", artist = "Grandpa"))
        FirstNames.keep(mapOf(here to SongEdit("Karma Police", ARTIST, "", "")))
        val fromYouTube = song("Karma Police", liked, source = MusicSource.YOUTUBE)

        val summary = repo().deletePlaylistWithCascade(trip, alsoBlacklist = true)

        assertEquals(CascadeRemovalSummary(deleted = 1, keptProtected = 0, keptElsewhere = 0, blacklisted = 0), summary)
        assertStays(fromYouTube, "Karma Police", liked)
        assertEquals(emptyList<String>(), db.trackBlocklistDao().getAllKeys())
    }

    @Test fun `two rows of a song that only the deleted playlist holds are both blocked`() = runTest {
        val one = song("Karma Police", trip)
        val two = song("Karma Police", trip, source = MusicSource.YOUTUBE)

        val summary = repo().deletePlaylistWithCascade(trip, alsoBlacklist = true)

        assertEquals(CascadeRemovalSummary(deleted = 2, keptProtected = 0, keptElsewhere = 0, blacklisted = 2), summary)
        assertNull(db.trackDao().getById(one))
        assertNull(db.trackDao().getById(two))
        assertEquals(listOf(keyOf("Karma Police")), db.trackBlocklistDao().getAllKeys())
    }

    /** One started by 0.9.129 and cut short is finished by this version, at its first launch. */
    @Test fun `a delete finished at the next launch keeps them too`() = runTest {
        val only = song("Only here", trip)
        val alsoLiked = song("Also liked", trip, liked)
        val repo = repo()
        repo.recordDeleteStarted(trip, alsoBlacklist = true)
        db.playlistDao().setActiveById(trip, false)

        assertEquals(1, repo.finishInterruptedPlaylistDeletes())

        assertNull(db.trackDao().getById(only))
        assertStays(alsoLiked, "Also liked", liked)
        assertEquals(listOf(keyOf("Only here")), db.trackBlocklistDao().getAllKeys())
    }

    /** The song itself was picked, and that question says it goes from everywhere. */
    @Test fun `a song blocked on the playlist's page still goes from Liked Songs`() = runTest {
        val picked = song("Also liked", trip, liked)

        val summary = repo().removeTrackFromPlaylistAndMaybeDelete(picked, trip, alsoBlacklist = true)

        assertEquals(CascadeRemovalSummary(deleted = 1, keptProtected = 0, keptElsewhere = 0, blacklisted = 1), summary)
        assertNull(db.trackDao().getById(picked))
        assertEquals(emptyList<Long>(), db.playlistDao().playlistIdsForTrack(picked))
        assertEquals(listOf(keyOf("Also liked")), db.trackBlocklistDao().getAllKeys())
    }

    private suspend fun assertStays(id: Long, title: String, playlistId: Long) {
        val row = db.trackDao().getById(id)
        assertNotNull("$title went", row)
        assertEquals("/music/$title.opus", row?.filePath)
        assertEquals(true, row?.isDownloaded)
        assertEquals(listOf(playlistId), db.playlistDao().playlistIdsForTrack(id))
        verify(exactly = 0) { fileDeleter.delete("/music/$title.opus") }
    }

    private fun plays(id: Long): Int =
        db.query("SELECT COUNT(*) FROM listening_events WHERE track_id = $id", null).use { it.moveToFirst(); it.getInt(0) }

    private fun keyOf(title: String) = "${matcher.canonicalArtist(ARTIST)}|${matcher.canonicalTitle(title)}"

    private suspend fun playlist(name: String, type: PlaylistType) = db.playlistDao().insert(
        PlaylistEntity(name = name, source = MusicSource.SPOTIFY, sourceId = name, type = type),
    )

    private suspend fun song(title: String, vararg playlists: Long, source: MusicSource = MusicSource.SPOTIFY): Long {
        val id = db.trackDao().insert(
            TrackEntity(
                title = title, artist = ARTIST, source = source,
                canonicalTitle = matcher.canonicalTitle(title), canonicalArtist = matcher.canonicalArtist(ARTIST),
                filePath = "/music/$title.opus", isDownloaded = true,
            ),
        )
        playlists.forEach {
            db.playlistDao().insertCrossRef(PlaylistTrackCrossRef(playlistId = it, trackId = id, position = id.toInt()))
        }
        return id
    }

    private fun repo() = MusicRepositoryImpl(
        context = context,
        trackDao = db.trackDao(),
        playlistDao = db.playlistDao(),
        syncHistoryDao = mockk(relaxed = true),
        downloadQueueDao = db.downloadQueueDao(),
        discoveryQueueDao = mockk(relaxed = true),
        blocklistGuard = BlocklistGuard(
            database = db,
            blocklistDao = db.trackBlocklistDao(),
            trackDao = db.trackDao(),
            playlistDao = db.playlistDao(),
            downloadQueueDao = db.downloadQueueDao(),
            fileDeleter = fileDeleter,
            matcher = matcher,
            canonicalRecompute = mockk(relaxed = true),
        ),
        trackMatcher = matcher,
        stashMixRecipeDao = mockk(relaxed = true),
        downloadNetworkPreference = mockk(relaxed = true),
        streamingPreference = mockk(relaxed = true),
        libraryScopePreference = mockk(relaxed = true),
        localFileOps = mockk(relaxed = true),
        syncPreferencesManager = mockk(relaxed = true),
        singleTrackDownloadEnqueuer = mockk(relaxed = true),
        lastFmRecommendationSource = mockk(relaxed = true),
        sharedMixDao = db.sharedMixDao(),
        downloadJobs = com.stash.core.data.sync.DownloadJobRegistry(),
    )

    private companion object {
        const val ARTIST = "Radiohead"
    }
}
