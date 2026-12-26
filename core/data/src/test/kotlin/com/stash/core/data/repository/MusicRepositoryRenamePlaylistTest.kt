package com.stash.core.data.repository

import com.google.common.truth.Truth.assertThat
import com.stash.core.data.db.dao.PlaylistDao
import com.stash.core.data.db.dao.SharedMixDao
import com.stash.core.data.db.entity.PlaylistEntity
import com.stash.core.data.db.entity.SharedMixEntity
import com.stash.core.data.share.SharedMixPublishWorker
import com.stash.core.model.MusicSource
import com.stash.core.model.PlaylistType
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import io.mockk.verify
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Before
import org.junit.Test

/**
 * Rename Playlist: the listener's own playlists only, never a name a service, a release or a mix's owner gives; and a link
 * the playlist is shared by carries the new name to its followers, unless the link was named on its own.
 */
class MusicRepositoryRenamePlaylistTest {

    private val playlistDao = mockk<PlaylistDao>(relaxed = true)
    private val sharedMixDao = mockk<SharedMixDao>(relaxed = true)

    @Before fun setUp() {
        mockkObject(SharedMixPublishWorker.Companion)
        every { SharedMixPublishWorker.enqueue(any(), any()) } returns Unit
        coEvery { sharedMixDao.forPlaylist(any()) } returns null
    }

    @After fun tearDown() = unmockkObject(SharedMixPublishWorker.Companion)

    private fun holds(
        sourceId: String = "custom_1",
        source: MusicSource = MusicSource.BOTH,
        type: PlaylistType = PlaylistType.CUSTOM,
        name: String = "Road trip",
    ) {
        coEvery { playlistDao.getById(PID) } returns PlaylistEntity(id = PID, name = name, source = source, sourceId = sourceId, type = type)
    }

    private fun shared(role: String, name: String = "Road trip", status: String = SharedMixEntity.STATUS_ACTIVE) {
        coEvery { sharedMixDao.forPlaylist(PID) } returns
            SharedMixEntity(playlistId = PID, shareId = "abc", role = role, editKey = "k", name = name, status = status)
    }

    private fun repo() = MusicRepositoryImpl(
        context = mockk(relaxed = true),
        trackDao = mockk(relaxed = true),
        playlistDao = playlistDao,
        syncHistoryDao = mockk(relaxed = true),
        downloadQueueDao = mockk(relaxed = true),
        discoveryQueueDao = mockk(relaxed = true),
        blocklistGuard = mockk(relaxed = true),
        trackMatcher = mockk(relaxed = true),
        stashMixRecipeDao = mockk(relaxed = true),
        downloadNetworkPreference = mockk(relaxed = true),
        streamingPreference = mockk(relaxed = true),
        libraryScopePreference = mockk(relaxed = true),
        localFileOps = mockk(relaxed = true),
        syncPreferencesManager = mockk(relaxed = true),
        singleTrackDownloadEnqueuer = mockk(relaxed = true),
        lastFmRecommendationSource = mockk(relaxed = true),
        sharedMixDao = sharedMixDao,
        downloadJobs = com.stash.core.data.sync.DownloadJobRegistry(),
    )

    private fun wroteNothing() {
        coVerify(exactly = 0) { playlistDao.updateName(any(), any()) }
        coVerify(exactly = 0) { sharedMixDao.renameOwned(any(), any()) }
        verify(exactly = 0) { SharedMixPublishWorker.enqueue(any(), any()) }
    }

    @Test fun `the listener's own playlist takes the new name, trimmed`() = runTest {
        // Made in Stash, from a link, from a file, by Stash Bot, from another device, and a mix whose owner stopped sharing it.
        for (sourceId in listOf("custom_1", "custom_link_spotify_x", "custom_link_file_x", "opus_x", "custom_sync_x", "share:x")) {
            holds(sourceId)
            assertThat(repo().renamePlaylist(PID, "  Summer, 2027 ")).isTrue()
        }
        coVerify(exactly = 6) { playlistDao.updateName(PID, "Summer, 2027") }
        verify(exactly = 0) { SharedMixPublishWorker.enqueue(any(), any()) } // none is shared
    }

    @Test fun `a synced playlist, an album, a mix and the likes keep their names`() = runTest {
        holds("spotify:playlist:x", source = MusicSource.SPOTIFY)
        assertThat(repo().renamePlaylist(PID, "Mine")).isFalse()
        holds("PLx", source = MusicSource.YOUTUBE)
        assertThat(repo().renamePlaylist(PID, "Mine")).isFalse()
        holds("album:qobuz:1")
        assertThat(repo().renamePlaylist(PID, "Mine")).isFalse()
        holds("stash_mix_1", type = PlaylistType.STASH_MIX)
        assertThat(repo().renamePlaylist(PID, "Mine")).isFalse()
        holds("stash_liked", type = PlaylistType.STASH_LIKED)
        assertThat(repo().renamePlaylist(PID, "Mine")).isFalse()
        wroteNothing()
    }

    @Test fun `a followed mix keeps its owner's name until they stop sharing it`() = runTest {
        holds("share:abc")
        shared(SharedMixEntity.ROLE_FOLLOWER)
        assertThat(repo().renamePlaylist(PID, "Mine")).isFalse()
        wroteNothing()

        shared(SharedMixEntity.ROLE_FOLLOWER, status = SharedMixEntity.STATUS_REMOVED)
        assertThat(repo().renamePlaylist(PID, "Mine")).isTrue()
        coVerify(exactly = 1) { playlistDao.updateName(PID, "Mine") }
    }

    @Test fun `a blank name or a playlist that is gone changes nothing`() = runTest {
        holds()
        assertThat(repo().renamePlaylist(PID, "   ")).isFalse()
        coEvery { playlistDao.getById(PID) } returns null
        assertThat(repo().renamePlaylist(PID, "Mine")).isFalse()
        wroteNothing()
    }

    @Test fun `the same name again is fine and writes nothing`() = runTest {
        holds()
        shared(SharedMixEntity.ROLE_OWNER)
        assertThat(repo().renamePlaylist(PID, "Road trip ")).isTrue()
        wroteNothing()
    }

    @Test fun `the link a playlist is shared by takes the new name to its followers`() = runTest {
        holds()
        shared(SharedMixEntity.ROLE_OWNER)
        repo().renamePlaylist(PID, "Summer")
        coVerify(exactly = 1) { sharedMixDao.renameOwned(PID, "Summer") }
        verify(exactly = 1) { SharedMixPublishWorker.enqueue(any(), 30) }
    }

    @Test fun `a link with a name of its own keeps it`() = runTest {
        holds()
        shared(SharedMixEntity.ROLE_OWNER, name = "For Sam")
        assertThat(repo().renamePlaylist(PID, "Summer")).isTrue()
        coVerify(exactly = 1) { playlistDao.updateName(PID, "Summer") }
        coVerify(exactly = 0) { sharedMixDao.renameOwned(any(), any()) }
        verify(exactly = 0) { SharedMixPublishWorker.enqueue(any(), any()) }
    }

    private companion object { const val PID = 5L }
}
