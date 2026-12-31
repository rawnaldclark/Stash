package com.stash.core.data.sync.workers

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.Data
import androidx.work.NetworkType
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.testing.SynchronousExecutor
import androidx.work.testing.WorkManagerTestInitHelper
import androidx.work.workDataOf
import com.google.common.truth.Truth.assertThat
import com.stash.core.data.blocklist.BlocklistGuard
import com.stash.core.data.db.dao.PlaylistDao
import com.stash.core.data.db.dao.StashMixRecipeDao
import com.stash.core.data.db.entity.PlaylistEntity
import com.stash.core.data.db.entity.StashMixRecipeEntity
import com.stash.core.data.db.entity.TrackEntity
import com.stash.core.data.lastfm.LastFmCredentials
import com.stash.core.data.lastfm.LastFmSessionPreference
import com.stash.core.data.mix.MixGenerator
import com.stash.core.data.mix.TagPoolBuilder
import com.stash.core.data.mix.v2.MixPool
import com.stash.core.data.prefs.DownloadNetworkPreference
import com.stash.core.data.share.SharedMixPublishWorker
import com.stash.core.model.DownloadNetworkMode
import com.stash.core.model.MusicSource
import com.stash.core.model.PlaylistType
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * A mix made in airplane mode. On a phone (Dec 27, 2026) it stayed empty until the phone was back online, although the library had
 * more than enough songs for it: the work that puts it together waited for a connection. The test WorkManager never meets a
 * network constraint, so what waits for one stays ENQUEUED.
 */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [33])
class StashMixRefreshWorkerOfflineTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private lateinit var workManager: WorkManager
    private val recipeDao: StashMixRecipeDao = mockk(relaxed = true)
    private val playlistDao: PlaylistDao = mockk(relaxed = true)
    private val generator: MixGenerator = mockk(relaxed = true)
    private val pool: MixPool = mockk(relaxed = true)
    private val linked = slot<List<Long>>()

    @Before fun setUp() {
        WorkManagerTestInitHelper.initializeTestWorkManager(
            context, Configuration.Builder().setExecutor(SynchronousExecutor()).setTaskExecutor(SynchronousExecutor()).build(),
        )
        workManager = WorkManager.getInstance(context)
        coEvery { playlistDao.getById(100L) } returns PlaylistEntity(
            id = 100L, name = "New mix", source = MusicSource.BOTH, sourceId = "stash_mix_1", type = PlaylistType.STASH_MIX, syncEnabled = true, isActive = true,
        )
        coEvery { generator.generate(any(), any(), any(), any()) } returns (1L..15L).map { TrackEntity(id = it, title = "t$it", artist = "a$it", isDownloaded = true) }
        coEvery { playlistDao.replaceMixMembership(any(), capture(linked), any(), any()) } returns Unit
        coEvery { playlistDao.getStreamableOrDoneTrackIdsForRecipe(any()) } returns emptyList()
        coEvery { playlistDao.getOrderedTrackIdsForPlaylist(any()) } returns emptyList()
        coEvery { pool.build(any(), any(), any(), any(), any(), any(), any()) } returns MixPool.Built(emptyList(), 0)
    }

    @After fun tearDown() { WorkManagerTestInitHelper.closeWorkDatabase() }

    private fun mix(ratio: Float = .5f) = StashMixRecipeEntity(
        id = 1L, name = "New mix", includeTagsCsv = "rock", discoveryRatio = ratio, targetLength = 15, playlistId = 100L, isBuiltin = false, isActive = true, algo = 2, seedStrategy = "TAG_GRAPH",
    )

    private fun run(data: Data, online: Boolean, recipe: StashMixRecipeEntity = mix()) = runBlocking {
        coEvery { recipeDao.getById(1L) } returns recipe
        coEvery { recipeDao.getActive() } returns listOf(recipe)
        val params: WorkerParameters = mockk(relaxed = true) { every { inputData } returns data }
        StashMixRefreshWorker(
            context, params, recipeDao, playlistDao, mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true), generator, mockk(relaxed = true), mockk(relaxed = true),
            mockk<LastFmCredentials> { every { isConfigured } returns true }, mockk<LastFmSessionPreference> { every { session } returns flowOf(null) },
            mockk<BlocklistGuard> { coEvery { isBlockedByTrackId(any()) } returns false }, mockk(relaxed = true), TagPoolBuilder(mockk(relaxed = true)), mockk(relaxed = true),
            mockk<DownloadNetworkPreference> { coEvery { current() } returns DownloadNetworkMode.entries.first() }, pool,
        ).apply { networkAvailable = { online } }.doWork()
    }

    private val saved = workDataOf(StashMixRefreshWorker.KEY_RECIPE_ID to 1L, StashMixRefreshWorker.KEY_MAKING to 1L, StashMixRefreshWorker.KEY_AT_ONCE to true)

    private fun works(name: String): List<WorkInfo> = workManager.getWorkInfosForUniqueWork(name).get()
    private fun waiting(name: String): List<WorkInfo> = works(name).filter { it.state == WorkInfo.State.ENQUEUED }
    private val later = StashMixRefreshWorker.laterWorkName(1L)

    @Test fun `a mix just saved doesn't wait for a connection, one that is refreshed does`() {
        StashMixRefreshWorker.enqueueOneTime(context, 1L, making = true, atOnce = true)
        assertThat(works("${StashMixRefreshWorker.ONE_SHOT_WORK_NAME}_1").single().constraints.requiredNetworkType).isEqualTo(NetworkType.NOT_REQUIRED)
        StashMixRefreshWorker.enqueueOneTime(context, 2L)
        assertThat(works("${StashMixRefreshWorker.ONE_SHOT_WORK_NAME}_2").single().constraints.requiredNetworkType).isEqualTo(NetworkType.CONNECTED)
    }

    @Test fun `offline it is whole at once from the library, and the search waits for a connection`() {
        run(saved, online = false)

        assertThat(linked.captured).containsExactlyElementsIn(1L..15L).inOrder()
        coVerify { generator.generate(any(), any(), any(), offline = true) }
        coVerify(exactly = 0) { pool.build(any(), any(), any(), any(), any(), any(), any()) }
        assertThat(waiting(later).single().constraints.requiredNetworkType).isEqualTo(NetworkType.CONNECTED)
        assertThat(works(StashDiscoveryWorker.ONE_SHOT_WORK_NAME)).isEmpty()
    }

    @Test fun `online nothing is left for later, and the places for finds wait for them`() {
        run(saved, online = true)

        assertThat(linked.captured).containsExactlyElementsIn(1L..7L).inOrder()
        coVerify { generator.generate(any(), any(), any(), offline = false) }
        coVerify { pool.build(any(), any(), any(), any(), any(), any(), any()) }
        assertThat(works(later)).isEmpty()
        assertThat(waiting(StashDiscoveryWorker.ONE_SHOT_WORK_NAME)).hasSize(1)
    }

    @Test fun `back online the mix stays whole while its new songs are looked for`() {
        run(workDataOf(StashMixRefreshWorker.KEY_RECIPE_ID to 1L, StashMixRefreshWorker.KEY_MAKING to 1L, StashMixRefreshWorker.KEY_LATER to true), online = true)

        assertThat(linked.captured).containsExactlyElementsIn(1L..15L).inOrder()
        coVerify { pool.build(any(), any(), any(), any(), any(), any(), any()) }
        assertThat(works(later)).isEmpty()
        assertThat(waiting(StashDiscoveryWorker.ONE_SHOT_WORK_NAME)).hasSize(1)
    }

    @Test fun `a mix of their own songs alone has nothing left to look for`() {
        run(saved, online = false, recipe = mix(ratio = 0f))

        assertThat(linked.captured).containsExactlyElementsIn(1L..15L).inOrder()
        assertThat(works(later)).isEmpty()
        assertThat(works(StashDiscoveryWorker.ONE_SHOT_WORK_NAME)).isEmpty()
    }

    /** Whoever follows a shared mix kept its old songs until the phone's next sync (Dec 31, 2026). */
    @Test fun `a mix with other songs goes to its followers, one that stayed as it is doesn't`() {
        run(saved, online = false)
        assertThat(waiting(SharedMixPublishWorker.WORK_NAME)).hasSize(1)

        workManager.cancelUniqueWork(SharedMixPublishWorker.WORK_NAME).result.get()
        coEvery { playlistDao.getOrderedTrackIdsForPlaylist(100L) } returns (1L..15L).toList()
        run(saved, online = false)
        assertThat(waiting(SharedMixPublishWorker.WORK_NAME)).isEmpty()
    }

    @Test fun `a refresh takes over what still waited for a connection`() {
        run(saved, online = false)
        assertThat(waiting(later)).hasSize(1)
        StashMixRefreshWorker.enqueueOneTime(context, 1L)
        assertThat(waiting(later)).isEmpty()
    }
}
