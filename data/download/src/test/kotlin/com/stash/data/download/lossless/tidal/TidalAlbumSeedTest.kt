package com.stash.data.download.lossless.tidal

import com.google.common.truth.Truth.assertThat
import com.stash.core.data.db.dao.AddonRefDao
import com.stash.core.data.db.entity.AddonRefEntity
import com.stash.data.ytmusic.model.AlbumDetail
import com.stash.data.ytmusic.model.TrackSummary
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.junit.Test

class TidalAlbumSeedTest {

    private fun song(n: Int) = TrackSummary(
        videoId = "", title = "Song $n", artist = "A", album = "Al", durationSeconds = 200.0, thumbnailUrl = null,
        explicit = false, isrc = "USAAA2400$n", remoteId = "td:900$n",
    )

    private val detail = AlbumDetail("1", "Al", "A", null, null, "2024", listOf(song(1), song(2)), emptyList())

    private fun rowFor(n: Int, id: String = "td:900$n") =
        TidalAlbumMapper.refFor(song(n), "Al", 1L)!!.copy(remoteId = id)

    @Test fun `only new or changed rows are written, in one batch`() = runBlocking {
        val dao = mockk<AddonRefDao>(relaxed = true)
        // Song 1 is known under the same id (with a miss stamp to keep); song 2 is not known.
        coEvery { dao.getAll("tidal", any()) } returns listOf(rowFor(1).copy(losslessMissAt = 5L))
        TidalAlbumFetcherImpl.seed(dao, detail, 9L)
        coVerify(exactly = 1) {
            dao.upsertAll(match { it.map { r -> r.remoteId } == listOf("td:9002") })
        }
        coVerify(exactly = 0) { dao.upsert(any()) }
    }

    @Test fun `a song known under another id is rewritten with the album's`() = runBlocking {
        val dao = mockk<AddonRefDao>(relaxed = true)
        coEvery { dao.getAll("tidal", any()) } returns listOf(rowFor(1, id = "td:1"), rowFor(2))
        TidalAlbumFetcherImpl.seed(dao, detail, 9L)
        coVerify { dao.upsertAll(match { it.size == 1 && it[0].remoteId == "td:9001" }) }
    }

    @Test fun `everything known writes nothing`() = runBlocking {
        val dao = mockk<AddonRefDao>(relaxed = true)
        coEvery { dao.getAll("tidal", any()) } returns listOf(rowFor(1), rowFor(2))
        TidalAlbumFetcherImpl.seed(dao, detail, 9L)
        coVerify(exactly = 0) { dao.upsertAll(any()) }
    }

    @Test fun `a failing database costs nothing but the seeding`() = runBlocking {
        val dao = mockk<AddonRefDao>()
        coEvery { dao.getAll(any(), any()) } throws IllegalStateException("db")
        TidalAlbumFetcherImpl.seed(dao, detail, 9L)
        assertThat(true).isTrue() // returned, did not throw
    }
}
