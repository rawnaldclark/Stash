package com.stash.core.data.db.dao

import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.stash.core.data.db.StashDatabase
import com.stash.core.data.db.entity.TrackEntity
import com.stash.core.model.MusicSource
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.Instant

/** Shrink my library's part of [TrackDao]: which songs it may touch, and what it leaves in the row. */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [33])
class TrackDaoShrinkTest {

    private lateinit var db: StashDatabase
    private lateinit var dao: TrackDao

    @Before fun setUp() {
        db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), StashDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        dao = db.trackDao()
    }

    @After fun tearDown() { db.close() }

    private suspend fun insert(
        id: Long,
        format: String = "flac",
        source: MusicSource = MusicSource.SPOTIFY,
        path: String? = "/music/$id.$format",
        downloaded: Boolean = true,
        shrunkTo: String? = null,
        added: Long = 1_000,
        cover: String? = null,
        art: String? = null,
        bytes: Long = 30_000_000,
    ) = dao.insert(
        TrackEntity(
            id = id, title = "Track $id", artist = "Artist", canonicalTitle = "track $id", canonicalArtist = "artist",
            source = source, filePath = path, fileFormat = format, isDownloaded = downloaded, fileSizeBytes = bytes,
            sampleRateHz = 96_000, bitsPerSample = 24, shrunkTo = shrunkTo, dateAdded = Instant.ofEpochMilli(added),
            albumArtUrl = cover, albumArtPath = art,
        ),
    )

    @Test fun `only FLACs that Stash downloaded are offered, never the listener's own music`() = runTest {
        insert(1)
        insert(2, format = "FLAC", source = MusicSource.YOUTUBE)
        insert(3, format = "opus")
        insert(4, source = MusicSource.LOCAL)
        insert(5, source = MusicSource.CLOUD)
        insert(6, source = MusicSource.DEVICE)
        insert(7, downloaded = false)
        insert(8, path = null)
        insert(9, shrunkTo = "CD")

        assertEquals(listOf(1L, 2L, 9L), dao.getShrinkable().map { it.id })
    }

    @Test fun `the covers are those of the biggest songs of any format, each once`() = runTest {
        insert(1, format = "opus", cover = "https://a", bytes = 5)
        insert(2, cover = "https://b", art = "/kept/b.jpg", bytes = 9)
        insert(3, cover = "https://a", bytes = 20)
        insert(4, cover = "https://c", art = "", bytes = 7)
        insert(5, bytes = 90)
        insert(6, cover = "https://d", bytes = 99, downloaded = false)
        assertEquals(listOf("https://a", "/kept/b.jpg", "https://c"), dao.biggestCovers(24))
        assertEquals(listOf("https://a"), dao.biggestCovers(1))
    }

    @Test fun `new songs are those since the choice that nothing was decided for`() = runTest {
        insert(1, added = 999)
        insert(2, added = 1_000)
        insert(3, added = 2_000, shrunkTo = "LIGHT")
        insert(4, added = 2_000, shrunkTo = TrackEntity.SHRUNK_KEEP_FULL)
        insert(5, added = 2_000, format = "opus")
        insert(6, added = 3_000)

        assertEquals(listOf(2L, 6L), dao.getNewToShrink(since = 1_000))
    }

    @Test fun `the small file is recorded for every song that played from the old one`() = runTest {
        insert(1, path = "/music/shared.flac", added = 500)
        insert(2, path = "/music/shared.flac")
        insert(3)

        val rows = dao.recordShrunkFile("/music/shared.flac", "/music/shared.opus", 6_000_000, "opus", 192, 48_000, null, "OPUS")

        assertEquals(2, rows)
        for (id in 1L..2L) {
            val song = dao.getById(id)!!
            assertEquals("/music/shared.opus", song.filePath)
            assertEquals("opus", song.fileFormat)
            assertEquals(6_000_000, song.fileSizeBytes)
            assertEquals(192, song.qualityKbps)
            assertEquals(48_000, song.sampleRateHz)
            assertNull("an Opus file has no bit depth", song.bitsPerSample)
            assertEquals("OPUS", song.shrunkTo)
        }
        assertEquals("the day it was added stays", 500, dao.getById(1)!!.dateAdded.toEpochMilli())
        assertEquals("/music/3.flac", dao.getById(3)!!.filePath)
        assertEquals(listOf(1L, 2L), dao.idsWithFilePath("/music/shared.opus"))
    }

    @Test fun `a song shrunk to Opus is not upgraded back to FLAC by itself`() = runTest {
        insert(1, format = "opus")
        insert(2, format = "opus", shrunkTo = "OPUS")

        assertEquals(listOf(1L), dao.getLosslessUpgradeCandidates(retryBefore = 0).map { it.id })
    }

    @Test fun `a new download starts afresh, and a moved file keeps what was done to it`() = runTest {
        insert(1, shrunkTo = "LIGHT")
        insert(2, shrunkTo = "LIGHT")

        dao.markAsDownloaded(1, "/music/again.flac", 1)
        dao.markAsDownloaded(2, "/card/2.flac", 1, keepShrunk = true)

        assertNull(dao.getById(1)!!.shrunkTo)
        assertEquals("LIGHT", dao.getById(2)!!.shrunkTo)
    }
}
