package com.stash.core.data.sync.workers

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.Data
import androidx.work.WorkerParameters
import androidx.work.testing.SynchronousExecutor
import androidx.work.testing.WorkManagerTestInitHelper
import androidx.work.workDataOf
import com.google.common.truth.Truth.assertThat
import com.stash.core.data.blocklist.BlocklistGuard
import com.stash.core.data.db.dao.DiscoveryQueueDao
import com.stash.core.data.db.dao.ListeningEventDao
import com.stash.core.data.db.dao.PlaylistDao
import com.stash.core.data.db.dao.StashMixRecipeDao
import com.stash.core.data.db.dao.TrackDao
import com.stash.core.data.db.dao.TrackSkipEventDao
import com.stash.core.data.db.entity.PlaylistEntity
import com.stash.core.data.db.entity.StashMixRecipeEntity
import com.stash.core.data.db.entity.TrackEntity
import com.stash.core.data.lastfm.LastFmCredentials
import com.stash.core.data.lastfm.LastFmSessionPreference
import com.stash.core.data.mix.MixGenerator
import com.stash.core.data.mix.TagPoolBuilder
import com.stash.core.data.mix.v2.MixPool
import com.stash.core.data.prefs.DownloadNetworkPreference
import com.stash.core.data.recs.ArtistKey
import com.stash.core.data.recs.SongKey
import com.stash.core.model.DownloadNetworkMode
import com.stash.core.model.MusicSource
import com.stash.core.model.PlaylistType
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * A New mix's refresh asks Last.fm for songs only when the ones its listener hasn't heard run low. It used to read the genre's lists
 * again from the top every week, some 600 questions, for the songs it already had.
 */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [33])
class StashMixRefreshWorkerStockTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val recipeDao: StashMixRecipeDao = mockk(relaxed = true)
    private val playlistDao: PlaylistDao = mockk(relaxed = true)
    private val queueDao: DiscoveryQueueDao = mockk(relaxed = true)
    private val listeningDao: ListeningEventDao = mockk(relaxed = true)
    private val trackDao: TrackDao = mockk(relaxed = true)
    private val skipDao: TrackSkipEventDao = mockk(relaxed = true)
    private val generator: MixGenerator = mockk(relaxed = true)
    private val pool: MixPool = mockk(relaxed = true)
    private val asked = ArrayList<Asked>()

    private class Asked(val want: Int, val soon: Int, val known: Set<String>, val had: Set<String>)

    @Before fun setUp() {
        WorkManagerTestInitHelper.initializeTestWorkManager(
            context, Configuration.Builder().setExecutor(SynchronousExecutor()).setTaskExecutor(SynchronousExecutor()).build(),
        )
        coEvery { playlistDao.getById(100L) } returns PlaylistEntity(
            id = 100L, name = "New mix", source = MusicSource.BOTH, sourceId = "stash_mix_1", type = PlaylistType.STASH_MIX, syncEnabled = true, isActive = true,
        )
        coEvery { generator.generate(any(), any(), any(), any()) } returns emptyList()
        coEvery { playlistDao.getOrderedTrackIdsForPlaylist(any()) } returns emptyList()
        coEvery { trackDao.getLibraryCanonicalKeys() } returns listOf(SongKey.of("Ride", "Vapour Trail"))
        coEvery { skipDao.getEarlySkipBannedCanonicalKeys(any(), any(), any()) } returns emptyList()
        coEvery { queueDao.foundForRecipeSince(any(), any()) } returns emptyList()
        found(0, heard = 0)
        finds(MixPool.Built((1..60).map { MixPool.Song("Artist $it", "Song $it", 1f) }, 60))
    }

    @After fun tearDown() { WorkManagerTestInitHelper.closeWorkDatabase() }

    /** [n] songs were found for the mix so far, and its listener has played the first [heard]; [waiting] more are to be looked up. */
    private fun found(n: Int, heard: Int, waiting: Int = 0, artist: String = "Someone") {
        coEvery { playlistDao.getStreamableOrDoneTrackIdsForRecipe(1L) } returns (1L..n).toList()
        coEvery { listeningDao.getPlayedTrackIdsAmong(any()) } returns (1L..heard).toList()
        coEvery { queueDao.countPendingForRecipe(1L) } returns waiting
        coEvery { trackDao.getByIds(any()) } answers { firstArg<List<Long>>().map { TrackEntity(id = it, title = "t$it", artist = artist, isStreamable = true) } }
    }

    private fun finds(built: MixPool.Built) {
        coEvery { pool.build(any(), any(), any(), any(), any(), any(), any()) } answers {
            asked += Asked(secondArg(), thirdArg(), arg(3), arg(4))
            built
        }
    }

    private fun refresh(byHand: Boolean = false, leaveOut: String = "") = runBlocking {
        val recipe = StashMixRecipeEntity(
            id = 1L, name = "New mix", includeTagsCsv = "shoegaze", discoveryRatio = .5f, targetLength = 15, playlistId = 100L, isBuiltin = false, isActive = true,
            algo = 2, seedStrategy = "TAG_GRAPH", leaveOutJson = leaveOut,
        )
        coEvery { recipeDao.getById(1L) } returns recipe
        coEvery { recipeDao.getActive() } returns listOf(recipe)
        val params: WorkerParameters = mockk(relaxed = true) {
            every { inputData } returns if (byHand) workDataOf(StashMixRefreshWorker.KEY_RECIPE_ID to 1L) else Data.EMPTY
        }
        StashMixRefreshWorker(
            context, params, recipeDao, playlistDao, queueDao, listeningDao, trackDao, generator, mockk(relaxed = true), mockk(relaxed = true),
            mockk<LastFmCredentials> { every { isConfigured } returns true }, mockk<LastFmSessionPreference> { every { session } returns flowOf(null) },
            mockk<BlocklistGuard> { coEvery { isBlockedByTrackId(any()) } returns false }, skipDao, TagPoolBuilder(mockk(relaxed = true)), mockk(relaxed = true),
            mockk<DownloadNetworkPreference> { coEvery { current() } returns DownloadNetworkMode.entries.first() }, pool,
        ).apply { networkAvailable = { true } }.doWork()
    }

    @Test fun `with two days of songs nobody heard there is nothing to look for`() {
        found(40, heard = 12, waiting = 2)
        refresh()
        refresh(byHand = true)
        assertThat(asked).isEmpty()
        coVerify(exactly = 0) { pool.firstFew(any(), any(), any(), any()) }
    }

    @Test fun `when they run low it looks past what the mix and the library have`() {
        found(20, heard = 10)
        coEvery { queueDao.foundForRecipeSince(1L, any()) } returns listOf(DiscoveryQueueDao.FoundSong("Slowdive", "Alison"))
        refresh(byHand = true)

        val search = asked.single()
        assertThat(search.want).isEqualTo(45)
        assertThat(search.soon).isEqualTo(5) // fifteen places, ten songs for them
        assertThat(search.known).containsExactly(SongKey.of("Slowdive", "Alison"), SongKey.of("Ride", "Vapour Trail"))
        assertThat(search.had).containsExactly(ArtistKey.of("Slowdive"))
        coVerify(exactly = 1) { pool.firstFew(any(), any(), search.known, any()) }
    }

    /** The first songs and the search read the same lists, and may come across a song in two versions. */
    @Test fun `a song is queued once, whatever its version`() {
        val song = "Music Sounds Better With You"
        coEvery { trackDao.getLibraryCanonicalKeys() } returns listOf(SongKey.of("Modjo", "Lady - Radio Edit"))
        coEvery { pool.firstFew(any(), any(), any(), any()) } coAnswers { arg<suspend (MixPool.Built) -> Unit>(3)(MixPool.Built(listOf(MixPool.Song("Stardust", song, 1f)), 1)) }
        // An artist comes again only after five others.
        val others = (1..5).map { "Artist $it" to "Song $it" }
        val came = listOf("Stardust" to "$song - Radio Edit", "Modjo" to "Lady") + others + listOf("Stardust" to "$song - Bob Sinclar Remix", "Modjo" to "Chillin'")
        finds(MixPool.Built(came.map { MixPool.Song(it.first, it.second, 1f) }, came.size))
        val queued = ArrayList<String>()
        coEvery { generator.queueDiscoveryCandidates(any(), any(), any()) } answers { queued += secondArg<List<MixGenerator.DiscoveryCandidate>>().map { it.title } }

        refresh(byHand = true)

        assertThat(queued).containsExactlyElementsIn(listOf(song, "$song - Bob Sinclar Remix", "Chillin'") + others.map { it.second })
        assertThat(asked.single().known).containsAtLeast("modjo|lady - radio edit", "modjo|lady")
    }

    @Test fun `at night nobody waits, and the next night rests`() {
        refresh()
        assertThat(asked.single().soon).isEqualTo(0)
        coVerify(exactly = 0) { pool.firstFew(any(), any(), any(), any()) }
        refresh()
        assertThat(asked).hasSize(1)
        refresh(byHand = true)
        assertThat(asked).hasSize(2)
    }

    @Test fun `a search Last fm didn't answer is made again the next night`() {
        finds(MixPool.Built(emptyList(), 0, answered = false))
        refresh()
        refresh()
        assertThat(asked).hasSize(2)
    }

    @Test fun `songs of an artist left out since don't fill the mix, so it looks for others`() {
        found(40, heard = 0, artist = "Kenny G")
        refresh(leaveOut = "[\"Kenny G\"]")
        assertThat(asked).hasSize(1)
    }
}
