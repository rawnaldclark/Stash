package com.stash.core.data.db.dao

import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.stash.core.data.db.StashDatabase
import com.stash.core.data.db.entity.ListeningEventEntity
import com.stash.core.data.db.entity.TrackEntity
import com.stash.core.data.db.entity.TrackSkipEventEntity
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [33])
class RecsHistoryDaoTest {

    private lateinit var db: StashDatabase
    private lateinit var dao: RecsHistoryDao

    @Before fun setUp() = runTest {
        db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), StashDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        dao = db.recsHistoryDao()
        db.trackDao().insert(track(1, "Mazzy Star", "Fade Into You", "mazzy star", "fade into you"))
        db.trackDao().insert(track(2, "Slowdive", "Alison", "slowdive", "alison"))
        db.trackDao().insert(track(3, "Slowdive", "Alison (Remastered)", "slowdive", "alison"))
        db.trackDao().insert(track(4, "Low", "Words", "low", "words"))
    }

    @After fun tearDown() { db.close() }

    private fun track(id: Long, artist: String, title: String, ca: String, ct: String) = TrackEntity(
        id = id, title = title, artist = artist, canonicalTitle = ct, canonicalArtist = ca, isDownloaded = true,
    )

    private suspend fun play(trackId: Long, at: Long) = db.listeningEventDao().insert(ListeningEventEntity(trackId = trackId, startedAt = at))

    private suspend fun skip(trackId: Long, at: Long, positionMs: Long) =
        db.trackSkipEventDao().insert(TrackSkipEventEntity(trackId = trackId, skippedAt = at, positionMs = positionMs))

    @Test fun `heard joins plays and skips, keyed by canonical words, last time wins`() = runTest {
        play(1, at = 100)
        play(1, at = 300)
        skip(2, at = 200, positionMs = 5_000)
        play(3, at = 250) // another row of the same song: one key
        play(4, at = 10) // before the window

        val heard = dao.heardSince(50).associate { "${it.artist}|${it.title}" to it.lastAt }

        assertEquals(mapOf("mazzy star|fade into you" to 300L, "slowdive|alison" to 250L), heard)
    }

    @Test fun `early skips are the ones inside the position cutoff and the window`() = runTest {
        skip(1, at = 100, positionMs = 2_000)
        skip(2, at = 200, positionMs = 90_000) // played a while: not early
        skip(4, at = 10, positionMs = 0) // before the station started

        val early = dao.earlySkipsSince(50, maxPositionMs = 30_000)

        assertEquals(listOf("Mazzy Star"), early.map { it.artist })
        assertEquals(2_000L, early.single().positionMs)
    }
}
