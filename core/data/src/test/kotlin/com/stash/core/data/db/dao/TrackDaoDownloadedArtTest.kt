package com.stash.core.data.db.dao

import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import com.stash.core.data.db.StashDatabase
import com.stash.core.data.db.entity.TrackEntity
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * #928: the queries behind the pass that keeps a copy of every downloaded song's cover on the
 * phone, and the check that keeps an album's shared cover file until its last song goes.
 */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [33])
class TrackDaoDownloadedArtTest {

    private lateinit var db: StashDatabase
    private lateinit var dao: TrackDao

    @Before fun setUp() {
        db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), StashDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        dao = db.trackDao()
    }

    @After fun tearDown() { db.close() }

    private fun track(
        id: Long,
        downloaded: Boolean = true,
        filePath: String? = "/music/$id.opus",
        url: String? = "https://i.scdn.co/image/$id",
        path: String? = null,
    ) = TrackEntity(
        id = id,
        title = "Song $id",
        artist = "Artist $id",
        canonicalTitle = "song$id",
        canonicalArtist = "artist$id",
        isDownloaded = downloaded,
        filePath = filePath,
        albumArtUrl = url,
        albumArtPath = path,
    )

    @Test fun `the pass reads downloaded songs with a file, by id, a page at a time`() = runTest {
        dao.insert(track(1))
        dao.insert(track(2, downloaded = false, filePath = null))
        dao.insert(track(3, filePath = ""))
        dao.insert(track(4, path = "/files/downloaded_art/art_a.jpg"))
        dao.insert(track(5, path = ""))
        dao.insert(track(6))

        // Every downloaded song with a file, its recorded cover or not.
        assertThat(dao.downloadedArtAfter(0, 10, everyRow = true).map { it.id }).containsExactly(1L, 4L, 5L, 6L).inOrder()
        // Only those with no cover file recorded (NULL or blank).
        assertThat(dao.downloadedArtAfter(0, 10, everyRow = false).map { it.id }).containsExactly(1L, 5L, 6L).inOrder()
        // Paged by id.
        assertThat(dao.downloadedArtAfter(0, 2, everyRow = true).map { it.id }).containsExactly(1L, 4L).inOrder()
        assertThat(dao.downloadedArtAfter(4, 2, everyRow = true).map { it.id }).containsExactly(5L, 6L).inOrder()

        val row = dao.downloadedArtAfter(3, 1, everyRow = true).single()
        assertThat(row).isEqualTo(DownloadedArtRow(4, "/music/4.opus", "https://i.scdn.co/image/4", "/files/downloaded_art/art_a.jpg"))
    }

    @Test fun `the count the pass watches is the downloaded songs with no cover file`() = runTest {
        dao.insert(track(1))
        dao.insert(track(2, path = "/files/downloaded_art/art_a.jpg"))
        dao.insert(track(3, downloaded = false, filePath = null))
        assertThat(dao.observeDownloadedWithoutArtCount().first()).isEqualTo(1)

        dao.insert(track(4))
        assertThat(dao.observeDownloadedWithoutArtCount().first()).isEqualTo(2)
    }

    @Test fun `a cover file is written only while the row still records what the pass looked at`() = runTest {
        dao.insert(track(1))
        dao.insert(track(2, path = "/cache/albumart/local_2.jpg"))
        dao.insert(track(3, path = "/files/downloaded_art/art_new.jpg"))

        val written = dao.setAlbumArtPaths(
            listOf(
                AlbumArtPathChange(1, checkedPath = null, path = "/files/downloaded_art/art_a.jpg"),
                AlbumArtPathChange(2, checkedPath = "/cache/albumart/local_2.jpg", path = "/files/downloaded_art/art_b.jpg"),
                // The row changed since the pass read it: left alone.
                AlbumArtPathChange(3, checkedPath = null, path = "/files/downloaded_art/art_c.jpg"),
            ),
        )

        assertThat(written).isEqualTo(2)
        assertThat(dao.getById(1)?.albumArtPath).isEqualTo("/files/downloaded_art/art_a.jpg")
        assertThat(dao.getById(2)?.albumArtPath).isEqualTo("/files/downloaded_art/art_b.jpg")
        assertThat(dao.getById(3)?.albumArtPath).isEqualTo("/files/downloaded_art/art_new.jpg")
    }

    @Test fun `a cover file that has gone can be forgotten`() = runTest {
        dao.insert(track(1, path = "/cache/albumart/gone.jpg"))

        assertThat(dao.setAlbumArtPaths(listOf(AlbumArtPathChange(1, "/cache/albumart/gone.jpg", null)))).isEqualTo(1)

        assertThat(dao.getById(1)?.albumArtPath).isNull()
    }

    @Test fun `an album's shared cover counts the other songs that show it`() = runTest {
        val shared = "/files/downloaded_art/art_album.jpg"
        dao.insert(track(1, path = shared))
        dao.insert(track(2, path = shared))
        dao.insert(track(3, path = "/files/downloaded_art/art_other.jpg"))

        assertThat(dao.countOtherTracksWithArtPath(shared, 1)).isEqualTo(1)
        assertThat(dao.artUsedByAnotherTrack(shared, 1)).isTrue()

        dao.deleteById(2)
        assertThat(dao.artUsedByAnotherTrack(shared, 1)).isFalse()
    }

    @Test fun `the sweep sees every kept cover a song or a playlist records, and only those`() = runTest {
        dao.insert(track(1, path = "/data/files/downloaded_art/art_a.jpg"))
        dao.insert(track(2, path = "/data/files/downloaded_art/art_a.jpg"))
        dao.insert(track(3, downloaded = false, filePath = null, path = "/data/files/downloaded_art/art_b.jpg"))
        dao.insert(track(4, path = "/data/files/cloud_art/c.jpg"))
        dao.insert(track(5, path = "/data/cache/albumart/local_1.jpg"))
        db.playlistDao().insert(
            com.stash.core.data.db.entity.PlaylistEntity(
                name = "Liked Songs",
                source = com.stash.core.model.MusicSource.YOUTUBE,
                sourceId = "liked",
                artUrl = "/data/files/downloaded_art/art_c.jpg",
            ),
        )
        db.playlistDao().insert(
            com.stash.core.data.db.entity.PlaylistEntity(
                name = "Mix",
                source = com.stash.core.model.MusicSource.YOUTUBE,
                sourceId = "mix",
                artUrl = "https://i.scdn.co/image/x",
            ),
        )

        assertThat(dao.artPathsIn("downloaded_art")).containsExactly(
            "/data/files/downloaded_art/art_a.jpg",
            "/data/files/downloaded_art/art_b.jpg",
            "/data/files/downloaded_art/art_c.jpg",
        )
    }

    @Test fun `the start's check reads the kept covers downloaded songs record, once each`() = runTest {
        dao.insert(track(1, path = "/data/files/downloaded_art/art_a.jpg"))
        dao.insert(track(2, path = "/data/files/downloaded_art/art_a.jpg"))
        dao.insert(track(3, path = "/data/files/downloaded_art/art_b.jpg", downloaded = false, filePath = null))
        dao.insert(track(4, path = "/data/cache/albumart/local_1.jpg"))
        dao.insert(track(5))

        assertThat(dao.downloadedArtPathsIn("downloaded_art")).containsExactly("/data/files/downloaded_art/art_a.jpg")
    }

    @Test fun `the start's check counts downloaded songs whose cover file is elsewhere`() = runTest {
        dao.insert(track(1, path = "/data/files/downloaded_art/art_a.jpg"))
        dao.insert(track(2, path = "/data/cache/albumart/local_1.jpg"))
        dao.insert(track(3, path = "/data/files/cloud_art/c.jpg"))
        dao.insert(track(4, path = "/data/cache/albumart/x.jpg", downloaded = false, filePath = null))
        dao.insert(track(5, path = "content://media/external/images/5"))
        dao.insert(track(6, path = ""))
        dao.insert(track(7))

        assertThat(dao.countDownloadedArtOutside("downloaded_art")).isEqualTo(2)
    }

    @Test fun `a download records its kept cover whatever the row had`() = runTest {
        dao.insert(track(1))
        dao.insert(track(2, path = "/data/cache/albumart/old.jpg"))

        assertThat(dao.setAlbumArtPath(1, "/data/files/downloaded_art/art_a.jpg")).isEqualTo(1)
        assertThat(dao.setAlbumArtPath(2, "/data/files/downloaded_art/art_a.jpg")).isEqualTo(1)
        assertThat(dao.setAlbumArtPath(99, "/data/files/downloaded_art/art_a.jpg")).isEqualTo(0)

        assertThat(dao.getById(1)?.albumArtPath).isEqualTo("/data/files/downloaded_art/art_a.jpg")
        assertThat(dao.getById(2)?.albumArtPath).isEqualTo("/data/files/downloaded_art/art_a.jpg")
    }
}
