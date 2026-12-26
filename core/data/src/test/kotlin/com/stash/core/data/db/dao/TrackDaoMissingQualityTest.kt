package com.stash.core.data.db.dao

import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.stash.core.data.db.StashDatabase
import com.stash.core.data.db.entity.TrackEntity
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Which songs the quality sweep reads: lossless files on the phone with no sample rate or bit depth, by row. */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [33])
class TrackDaoMissingQualityTest {

    private lateinit var db: StashDatabase
    private lateinit var dao: TrackDao

    @Before fun setUp() {
        db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), StashDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        dao = db.trackDao()
    }

    @After fun tearDown() { db.close() }

    private fun track(id: Long, format: String = "flac", rateHz: Int? = null, bits: Int? = null, downloaded: Boolean = true) =
        TrackEntity(
            id = id,
            title = "Title $id",
            artist = "Artist $id",
            canonicalTitle = "title $id",
            canonicalArtist = "artist $id",
            filePath = if (downloaded) "/$id.$format" else null,
            isDownloaded = downloaded,
            fileFormat = format,
            sampleRateHz = rateHz,
            bitsPerSample = bits,
        )

    @Test fun `a page starts after the last row looked at, so files that never answer don't hold up the rest`() = runTest {
        (1L..5L).forEach { dao.insert(track(it)) }
        dao.insert(track(6L, rateHz = 96_000, bits = 24)) // known
        dao.insert(track(7L, format = "opus"))
        dao.insert(track(8L, downloaded = false))
        dao.insert(track(9L, format = "FLAC", rateHz = 44_100)) // no bit depth

        assertEquals(listOf(1L, 2L), dao.getMissingQualityInfo(afterId = 0L, limit = 2).map { it.id })
        assertEquals(listOf(3L, 4L), dao.getMissingQualityInfo(afterId = 2L, limit = 2).map { it.id })
        assertEquals(listOf(5L, 9L), dao.getMissingQualityInfo(afterId = 4L, limit = 10).map { it.id })
        assertEquals(emptyList<Long>(), dao.getMissingQualityInfo(afterId = 9L, limit = 10).map { it.id })
    }
}
