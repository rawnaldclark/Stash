package com.stash.core.data.db.dao

import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import com.stash.core.data.db.StashDatabase
import com.stash.core.data.db.entity.TrackAliasEntity
import com.stash.core.data.db.entity.TrackEntity
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Which of a results list's videos are downloaded: what Search's ticks follow. */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [33])
class TrackDaoDownloadedAmongTest {

    private lateinit var db: StashDatabase
    private lateinit var dao: TrackDao

    @Before fun setUp() {
        db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), StashDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        dao = db.trackDao()
    }

    @After fun tearDown() { db.close() }

    @Test fun `only the videos whose song is downloaded, until its download is removed`() = runTest {
        val here = song("here", downloaded = true)
        song("streamed", downloaded = false)

        assertThat(dao.observeDownloadedYoutubeIds(listOf("here", "streamed", "unknown")).first()).containsExactly("here")
        assertThat(dao.observeDownloadedIds(listOf(here)).first()).containsExactly(here)

        dao.clearDownloadState(here)

        assertThat(dao.observeDownloadedYoutubeIds(listOf("here")).first()).isEmpty()
        assertThat(dao.observeDownloadedIds(listOf(here)).first()).isEmpty()
    }

    /** As [TrackDao.findByYoutubeIdOrAlias]: a merged video stands for the song it went into, unless a row holds it again. */
    @Test fun `a merged video stands for the song it went into`() = runTest {
        val survivor = song("survivor", downloaded = true)
        db.duplicateDao().putAliases(
            listOf(
                TrackAliasEntity(TrackAliasEntity.KIND_YOUTUBE_ID, "merged", survivor),
                TrackAliasEntity(TrackAliasEntity.KIND_YOUTUBE_ID, "own row", survivor),
            ),
        )
        song("own row", downloaded = false)

        assertThat(dao.observeDownloadedYoutubeIds(listOf("merged", "own row")).first()).containsExactly("merged")
    }

    private suspend fun song(youtubeId: String, downloaded: Boolean): Long = dao.insert(
        TrackEntity(
            title = youtubeId, artist = "A", canonicalTitle = youtubeId, canonicalArtist = "a", youtubeId = youtubeId,
            isDownloaded = downloaded, filePath = if (downloaded) "/music/$youtubeId.opus" else null,
        ),
    )
}
