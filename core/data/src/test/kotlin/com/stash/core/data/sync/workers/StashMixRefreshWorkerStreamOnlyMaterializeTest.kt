package com.stash.core.data.sync.workers

import android.content.Context
import androidx.work.Data
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.stash.core.data.blocklist.BlocklistGuard
import com.stash.core.data.db.dao.DiscoveryQueueDao
import com.stash.core.data.db.dao.ListeningEventDao
import com.stash.core.data.db.dao.MixPoolTrack
import com.stash.core.data.db.dao.PlaylistDao
import com.stash.core.data.db.dao.StashMixRecipeDao
import com.stash.core.data.db.dao.TrackDao
import com.stash.core.data.db.dao.TrackSkipEventDao
import com.stash.core.data.db.entity.PlaylistEntity
import com.stash.core.data.db.entity.PlaylistTrackCrossRef
import com.stash.core.data.db.entity.StashMixRecipeEntity
import com.stash.core.data.db.entity.TrackEntity
import com.stash.core.data.lastfm.LastFmApiClient
import com.stash.core.data.lastfm.LastFmCredentials
import com.stash.core.data.lastfm.LastFmSessionPreference
import com.stash.core.data.mix.MixGenerator
import com.stash.core.data.mix.MixSeedGenerator
import com.stash.core.data.mix.stubLibrary
import com.stash.core.data.mix.TagPoolBuilder
import com.stash.core.data.prefs.DownloadNetworkPreference
import com.stash.core.data.sync.TrackMatcher
import com.stash.core.model.MusicSource
import com.stash.core.model.PlaylistType
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import io.mockk.slot
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * MockK end-to-end test for the v0.9.37 Stash Mix streaming-first rollout
 * (Task 3). `StashMixRefreshWorker.materializeMix` now sources discovery
 * survivors via `PlaylistDao.getStreamableOrDoneTrackIdsForRecipe` instead
 * of `DiscoveryQueueDao.getDoneTrackIdsForRecipe`, so DONE rows whose track
 * stub is stream-only (is_streamable = 1, is_downloaded = 0) are linked
 * into the materialized Mix playlist alongside downloaded survivors.
 *
 * The DAO query itself is unit-tested in `PlaylistDaoStreamableOrDoneTest`
 * — this test verifies the WORKER calls the streaming-aware query (not the
 * legacy downloaded-only one) and inserts the returned ids as
 * [PlaylistTrackCrossRef] rows on the Mix playlist.
 */
class StashMixRefreshWorkerStreamOnlyMaterializeTest {

    private val appContext: Context = mockk(relaxed = true)
    private val recipeDao: StashMixRecipeDao = mockk(relaxed = true)
    private val playlistDao: PlaylistDao = mockk(relaxed = true)
    private val discoveryQueueDao: DiscoveryQueueDao = mockk(relaxed = true)
    private val listeningEventDao: ListeningEventDao = mockk(relaxed = true)
    private val trackDao: TrackDao = mockk(relaxed = true)
    private val mixGenerator: MixGenerator = mockk()
    private val seedGenerator: MixSeedGenerator = mockk(relaxed = true)
    private val lastFmApiClient: LastFmApiClient = mockk(relaxed = true)
    private val lastFmCredentials: LastFmCredentials = mockk {
        // Skip the discovery/Last.fm queueing branch entirely — irrelevant to
        // the materializeMix swap under test.
        coEvery { isConfigured } returns false
    }
    private val sessionPreference: LastFmSessionPreference = mockk {
        coEvery { session } returns flowOf(null)
    }
    private val blocklistGuard: BlocklistGuard = mockk {
        coEvery { isBlockedByTrackId(any()) } returns false
    }
    private val trackSkipEventDao: TrackSkipEventDao = mockk(relaxed = true)
    private val trackMatcher: TrackMatcher = mockk(relaxed = true)
    private val downloadNetworkPreference: DownloadNetworkPreference = mockk(relaxed = true)
    private val tagPoolBuilder = TagPoolBuilder(lastFmApiClient)

    private fun newWorker(recipeId: Long, generator: MixGenerator = mixGenerator) = worker(workDataOf(StashMixRefreshWorker.KEY_RECIPE_ID to recipeId), generator)

    private fun worker(data: Data, generator: MixGenerator = mixGenerator): StashMixRefreshWorker {
        val params: WorkerParameters = mockk(relaxed = true) { coEvery { inputData } returns data }
        return StashMixRefreshWorker(
            appContext, params,
            recipeDao, playlistDao, discoveryQueueDao, listeningEventDao,
            trackDao, generator, seedGenerator, lastFmApiClient,
            lastFmCredentials, sessionPreference, blocklistGuard,
            trackSkipEventDao, tagPoolBuilder, trackMatcher, downloadNetworkPreference, io.mockk.mockk(relaxed = true),
        )
    }

    @Test fun `materializeMix links downloaded AND stream-only discovery survivors`() = runTest {
        val recipe = recipe(id = 1L, name = "Daily Discover", playlistId = 100L)

        coEvery { recipeDao.getById(1L) } returns recipe
        coEvery { recipeDao.getActive() } returns listOf(recipe)

        // Library section empty — focus the assertion on the discovery
        // survivors pulled in via the new DAO query.
        coEvery { mixGenerator.generate(recipe, any()) } returns emptyList()

        // Existing playlist found (skips the create branch).
        coEvery { playlistDao.getById(100L) } returns PlaylistEntity(
            id = 100L,
            name = "Daily Discover",
            source = MusicSource.BOTH,
            sourceId = "stash_mix_1",
            type = PlaylistType.STASH_MIX,
            trackCount = 0,
            syncEnabled = true,
            isActive = true,
        )

        // The new query returns BOTH the downloaded survivor AND the
        // stream-only one. The legacy DAO would have filtered out the
        // stream-only id by `is_downloaded = 1` — this is the swap's
        // whole point.
        val downloadedTrackId = 555L
        val streamOnlyTrackId = 777L
        coEvery {
            playlistDao.getStreamableOrDoneTrackIdsForRecipe(1L)
        } returns listOf(downloadedTrackId, streamOnlyTrackId)

        // Membership is written atomically via replaceMixMembership (audit:
        // FK-787 torn-prefix guard) — assert on the ordered ids handed to that
        // transaction rather than on individual insertCrossRef calls, which now
        // live inside the @Transaction default method (invisible on a mock).
        val ordered = slot<List<Long>>()
        coEvery {
            playlistDao.replaceMixMembership(any(), capture(ordered), any(), any())
        } returns Unit

        newWorker(recipeId = 1L).doWork()

        // BOTH ids must have been linked to the Mix playlist (id=100L).
        coVerify(exactly = 1) {
            playlistDao.replaceMixMembership(eq(100L), any(), any(), any())
        }
        assertEquals(
            "materializeMix must link both downloaded and stream-only DONE survivors",
            setOf(downloadedTrackId, streamOnlyTrackId),
            ordered.captured.toSet(),
        )

        // Legacy DAO method MUST NOT be used as the survivor source — if it
        // is, stream-only stubs disappear from the Mix again. (This is the
        // core regression we'd silently introduce by reverting the swap.)
        coVerify(exactly = 0) {
            discoveryQueueDao.getDoneTrackIdsForRecipe(any(), any())
        }
    }

    @Test fun `each find takes the place of a fill-in, so the mix stays as long as asked`() = runTest {
        val recipe = recipe(id = 1L, name = "Mostly mine", playlistId = 100L).copy(isBuiltin = false, algo = 2, discoveryRatio = 0.25f, targetLength = 20)
        coEvery { recipeDao.getById(1L) } returns recipe
        coEvery { recipeDao.getActive() } returns listOf(recipe)
        coEvery { playlistDao.getById(100L) } returns PlaylistEntity(
            id = 100L, name = "Mostly mine", source = MusicSource.BOTH, sourceId = "stash_mix_1", type = PlaylistType.STASH_MIX, syncEnabled = true, isActive = true,
        )
        // The library filled the whole mix while nothing was found yet; since then three songs were.
        coEvery { mixGenerator.generate(any(), any()) } returns
            (1L..20L).map { com.stash.core.data.db.entity.TrackEntity(id = it, title = "t$it", artist = "a$it", isDownloaded = true) }
        coEvery { playlistDao.getStreamableOrDoneTrackIdsForRecipe(1L) } returns listOf(101L, 102L, 103L)
        val ordered = slot<List<Long>>()
        coEvery { playlistDao.replaceMixMembership(any(), capture(ordered), any(), any()) } returns Unit

        newWorker(recipeId = 1L).doWork()

        assertEquals(20, ordered.captured.size)
        assertEquals((1L..17L) + listOf(101L, 102L, 103L), ordered.captured)
    }

    // ── A mix from New mix is as long as it was asked to be ───────────────
    // On a phone: 15 songs asked for, half of them new, one artist left out. None of the listener's own songs fitted, the seven
    // places kept for them stayed empty, and the mix stopped at 8 although 45 new songs had been found.

    private fun newMix(length: Int = 15, ratio: Float = 0.5f) = recipe(id = 1L, name = "New mix", playlistId = 100L)
        .copy(isBuiltin = false, algo = 2, discoveryRatio = ratio, targetLength = length, seedStrategy = "NONE")

    /** What is linked for [recipe] with [own] of the listener's songs that fit, [finds] found, and [there] in it already. */
    private suspend fun linked(
        recipe: StashMixRecipeEntity, own: List<Long>, finds: List<Long>, there: List<Long> = emptyList(),
        data: Data = workDataOf(StashMixRefreshWorker.KEY_RECIPE_ID to 1L), online: Boolean = false,
    ): List<Long> {
        coEvery { recipeDao.getById(1L) } returns recipe
        coEvery { recipeDao.getActive() } returns listOf(recipe)
        coEvery { playlistDao.getById(100L) } returns PlaylistEntity(
            id = 100L, name = recipe.name, source = MusicSource.BOTH, sourceId = "stash_mix_1", type = PlaylistType.STASH_MIX, syncEnabled = true, isActive = true,
        )
        coEvery { mixGenerator.generate(any(), any()) } returns own.map { TrackEntity(id = it, title = "t$it", artist = "a$it", isDownloaded = true) }
        coEvery { playlistDao.getStreamableOrDoneTrackIdsForRecipe(1L) } returns finds
        coEvery { playlistDao.getOrderedTrackIdsForPlaylist(100L) } returns there
        val ordered = slot<List<Long>>()
        coEvery { playlistDao.replaceMixMembership(any(), capture(ordered), any(), any()) } returns Unit
        if (online) coEvery { lastFmCredentials.isConfigured } returns true
        worker(data).apply { networkAvailable = { online } }.doWork()
        return ordered.captured
    }

    @Test fun `with none of their songs that fit, finds take their places - 15 asked is 15`() = runTest {
        val finds = (100L until 145L).toList()
        val linked = linked(newMix(), own = emptyList(), finds = finds)
        assertEquals(15, linked.size)
        assertEquals(15, linked.toSet().size)
        assertTrue(finds.containsAll(linked))
    }

    @Test fun `with three of their songs that fit, twelve are finds`() = runTest {
        val linked = linked(newMix(), own = listOf(1L, 2L, 3L), finds = (100L until 145L).toList())
        assertEquals(15, linked.size)
        assertEquals(listOf(1L, 2L, 3L), linked.takeLast(3))
    }

    @Test fun `when the search is over and found three, their own songs take the places left`() = runTest {
        val linked = linked(newMix(), own = (1L..15L).toList(), finds = listOf(101L, 102L, 103L), data = workDataOf(StashMixRefreshWorker.KEY_MATERIALIZE_ONLY to true))
        assertEquals(setOf(101L, 102L, 103L), linked.take(3).toSet())
        assertEquals((1L..12L).toList(), linked.drop(3))
    }

    @Test fun `with enough of both it is split as it was asked`() = runTest {
        val linked = linked(newMix(), own = (1L..15L).toList(), finds = (100L until 145L).toList())
        assertEquals(8, linked.count { it >= 100L })
        assertEquals((1L..7L).toList(), linked.drop(8))
    }

    @Test fun `while its songs are looked for, the places for finds wait`() = runTest {
        // The page shows it being made: a song of theirs put there now would go again with the next find.
        assertEquals((1L..7L).toList(), linked(newMix(), own = (1L..15L).toList(), finds = emptyList(), online = true))
    }

    @Test fun `with no connection nothing is waited for`() = runTest {
        assertEquals((1L..15L).toList(), linked(newMix(), own = (1L..15L).toList(), finds = emptyList(), online = false))
    }

    @Test fun `while it is made, the finds it has stay where they are`() = runTest {
        val there = listOf(130L, 101L, 117L, 1L, 2L)
        val making = workDataOf(StashMixRefreshWorker.KEY_MATERIALIZE_ONLY to true, StashMixRefreshWorker.KEY_MAKING to 1L)
        val linked = linked(newMix(), own = listOf(1L, 2L), finds = (100L until 145L).toList(), there = there, data = making)
        assertEquals(15, linked.size)
        assertEquals(15, linked.toSet().size)
        assertEquals(listOf(130L, 101L, 117L), linked.take(3))
        assertEquals(listOf(1L, 2L), linked.takeLast(2))
    }

    /** On a phone, two of two new mixes lost some of the listener's first songs while they filled, and "Up next" still played them. */
    @Test fun `while it is made, the listener's own songs in it stay too, whatever is picked now`() = runTest {
        val making = workDataOf(StashMixRefreshWorker.KEY_MATERIALIZE_ONLY to true, StashMixRefreshWorker.KEY_MAKING to 1L)
        coEvery { trackDao.getByIds(any()) } answers {
            firstArg<List<Long>>().map { TrackEntity(id = it, title = "t$it", artist = "a$it", isDownloaded = true) }
        }
        val there = listOf(130L) + (1L..7L)
        val linked = linked(newMix(), own = listOf(9L, 2L, 8L, 11L, 12L, 13L, 14L), finds = (100L until 145L).toList(), there = there, data = making)
        assertEquals(15, linked.size)
        assertEquals(130L, linked.first())
        assertEquals((1L..7L).toList(), linked.takeLast(7))

        // Not while it is made: a refresh picks anew.
        val refreshed = linked(newMix(), own = listOf(9L, 2L, 8L, 11L, 12L, 13L, 14L), finds = (100L until 145L).toList(), there = there)
        assertEquals(listOf(9L, 2L, 8L, 11L, 12L, 13L, 14L), refreshed.takeLast(7))
    }

    @Test fun `an own song that is blocked or can't play leaves a mix that is made`() = runTest {
        val making = workDataOf(StashMixRefreshWorker.KEY_MATERIALIZE_ONLY to true, StashMixRefreshWorker.KEY_MAKING to 1L)
        coEvery { blocklistGuard.isBlockedByTrackId(3L) } returns true
        coEvery { trackDao.getByIds(any()) } answers {
            firstArg<List<Long>>().map { TrackEntity(id = it, title = "t$it", artist = "a$it", isDownloaded = it != 5L, isStreamable = false) }
        }
        val own = (21L..27L).toList()
        val linked = linked(newMix(), own = own, finds = (100L until 145L).toList(), there = (1L..7L).toList(), data = making)
        assertEquals(listOf(1L, 2L, 4L, 6L, 7L, 21L, 22L), linked.takeLast(7))
    }

    @Test fun `a find that is blocked leaves its place to the next one`() = runTest {
        coEvery { blocklistGuard.isBlockedByTrackId(match { it in 100L..104L }) } returns true
        val linked = linked(newMix(), own = emptyList(), finds = (100L until 120L).toList())
        assertEquals((105L until 120L).toSet(), linked.toSet())
        assertEquals(15, linked.size)
    }

    /** On a phone, a House mix held Stardust's song and its radio edit: two finds, from two searches. */
    @Test fun `a song is in once, whatever its version, and the next find takes the place`() = runTest {
        val song = "Music Sounds Better With You"
        val named = mapOf(100L to song, 101L to "$song - Radio Edit", 102L to "$song - Bob Sinclar Remix", 103L to "$song (2018 Remaster)")
        coEvery { trackDao.getMixSongs(any()) } answers {
            firstArg<List<Long>>().map { MixPoolTrack(it, named[it] ?: if (it == 104L) "t1 - Single Version" else "t$it", if (it in named) "Stardust" else if (it == 104L) "a1" else "a$it") }
        }

        val linked = linked(newMix(), own = listOf(1L), finds = (100L until 130L).toList())
        assertEquals(15, linked.size)
        assertEquals("one of the three versions", 1, linked.count { it in listOf(100L, 101L, 103L) })
        assertTrue("the listener has it", 104L !in linked)

        // A mix that has both from before loses the second, and keeps its other songs where they are.
        val making = workDataOf(StashMixRefreshWorker.KEY_MATERIALIZE_ONLY to true, StashMixRefreshWorker.KEY_MAKING to 1L)
        val again = linked(newMix(), own = listOf(1L), finds = (100L until 130L).toList(), there = listOf(110L, 101L, 102L, 100L, 111L, 1L), data = making)
        assertEquals(listOf(110L, 101L, 102L, 111L), again.take(4))
        assertEquals(15, again.size)
        assertEquals(1, again.count { it in listOf(100L, 101L, 103L) })
    }

    @Test fun `a built-in mix keeps its split, however few of their songs fit`() = runTest {
        val linked = linked(newMix(length = 40).copy(isBuiltin = true), own = listOf(1L), finds = (100L until 160L).toList())
        assertEquals(21, linked.size)
    }

    // ── v0.9.42 idempotency backstop ──────────────────────────────────────
    // materializeMix must skip the destructive clear + reinsert when the
    // playlist's CURRENT ordered membership already equals what it would
    // write — this prevents the visible "tracks vanish then repopulate"
    // flash on no-op refreshes (the backstop to the worker-loop gate).

    @Test fun `materializeMix skips clear and reinsert when membership is unchanged`() = runTest {
        val recipe = recipe(id = 1L, name = "Daily Discover", playlistId = 100L)
        coEvery { recipeDao.getById(1L) } returns recipe
        coEvery { recipeDao.getActive() } returns listOf(recipe)

        // Library section empty → final membership is exactly the discovery
        // survivors, in order.
        coEvery { mixGenerator.generate(recipe, any()) } returns emptyList()
        coEvery { playlistDao.getById(100L) } returns PlaylistEntity(
            id = 100L,
            name = "Daily Discover",
            source = MusicSource.BOTH,
            sourceId = "stash_mix_1",
            type = PlaylistType.STASH_MIX,
            trackCount = 2,
            syncEnabled = true,
            isActive = true,
        )
        coEvery {
            playlistDao.getStreamableOrDoneTrackIdsForRecipe(1L)
        } returns listOf(555L, 777L)
        // Current ordered membership EQUALS what we'd write (same ids, same order).
        coEvery { playlistDao.getOrderedTrackIdsForPlaylist(100L) } returns listOf(555L, 777L)

        newWorker(recipeId = 1L).doWork()

        // No destructive churn: the atomic membership swap must not run at all.
        // (clearPlaylistTracks/insertCrossRef now live inside the @Transaction
        // method, so they can't be observed on a relaxed mock — assert on the
        // txn boundary itself, or a removed short-circuit would pass silently.)
        coVerify(exactly = 0) { playlistDao.replaceMixMembership(any(), any(), any(), any()) }
        coVerify(exactly = 0) { playlistDao.createMixWithMembership(any(), any(), any()) }
        // The cover is still rebuilt: its songs may have got their art since it was last built.
        coVerify(exactly = 1) { playlistDao.refreshMixCover(100L) }
    }

    @Test fun `materializeMix re-materializes when membership order differs`() = runTest {
        val recipe = recipe(id = 1L, name = "Daily Discover", playlistId = 100L)
        coEvery { recipeDao.getById(1L) } returns recipe
        coEvery { recipeDao.getActive() } returns listOf(recipe)

        coEvery { mixGenerator.generate(recipe, any()) } returns emptyList()
        coEvery { playlistDao.getById(100L) } returns PlaylistEntity(
            id = 100L,
            name = "Daily Discover",
            source = MusicSource.BOTH,
            sourceId = "stash_mix_1",
            type = PlaylistType.STASH_MIX,
            trackCount = 2,
            syncEnabled = true,
            isActive = true,
        )
        coEvery {
            playlistDao.getStreamableOrDoneTrackIdsForRecipe(1L)
        } returns listOf(555L, 777L)
        // Same ids but DIFFERENT order → not equal → must re-materialize.
        coEvery { playlistDao.getOrderedTrackIdsForPlaylist(100L) } returns listOf(777L, 555L)

        val ordered = slot<List<Long>>()
        coEvery {
            playlistDao.replaceMixMembership(any(), capture(ordered), any(), any())
        } returns Unit

        newWorker(recipeId = 1L).doWork()

        // A differing order must trigger exactly one atomic re-materialize,
        // carrying the freshly-computed order.
        coVerify(exactly = 1) {
            playlistDao.replaceMixMembership(eq(100L), any(), any(), any())
        }
        assertEquals(
            "differing order must trigger a full re-materialize in the new order",
            listOf(555L, 777L),
            ordered.captured,
        )
    }

    // ── Loop-break: materialize-only re-kick ──────────────────────────────
    // The post-drain re-kick from StashDiscoveryWorker exists only to LINK
    // freshly-drained stream-only stubs into the playlists. It must NOT
    // re-queue discovery or re-kick the drain again — otherwise refresh⇄drain
    // form a runaway loop that continuously clears + reinserts every mix
    // (the user-visible "load 40, then repopulate" churn).

    private fun newWorkerMaterializeOnly(): StashMixRefreshWorker {
        val params: WorkerParameters = mockk(relaxed = true) {
            coEvery { inputData } returns workDataOf(
                StashMixRefreshWorker.KEY_MATERIALIZE_ONLY to true,
            )
        }
        return StashMixRefreshWorker(
            appContext, params,
            recipeDao, playlistDao, discoveryQueueDao, listeningEventDao,
            trackDao, mixGenerator, seedGenerator, lastFmApiClient,
            lastFmCredentials, sessionPreference, blocklistGuard,
            trackSkipEventDao, tagPoolBuilder, trackMatcher, downloadNetworkPreference, io.mockk.mockk(relaxed = true),
        )
    }

    @Test fun `materialize-only refresh does not re-kick the discovery drain`() = runTest {
        val recipe = recipe(id = 1L, name = "Daily Discover", playlistId = 100L)
        coEvery { recipeDao.getActive() } returns listOf(recipe)
        coEvery { mixGenerator.generate(recipe, any()) } returns emptyList()
        coEvery { playlistDao.getById(100L) } returns PlaylistEntity(
            id = 100L, name = "Daily Discover", source = MusicSource.BOTH,
            sourceId = "stash_mix_1", type = PlaylistType.STASH_MIX,
            trackCount = 0, syncEnabled = true, isActive = true,
        )
        coEvery { playlistDao.getStreamableOrDoneTrackIdsForRecipe(1L) } returns listOf(555L)
        // Force a materialize (current membership differs from what we'd write).
        coEvery { playlistDao.getOrderedTrackIdsForPlaylist(100L) } returns emptyList()

        newWorkerMaterializeOnly().doWork()

        // The end-of-refresh discovery-drain kick reads downloadNetworkPreference
        // .current() for its constraints — so a zero call count proves the kick
        // (the loop edge) was skipped.
        coVerify(exactly = 0) { downloadNetworkPreference.current() }
    }

    @Test fun `normal refresh still kicks the discovery drain`() = runTest {
        val recipe = recipe(id = 1L, name = "Daily Discover", playlistId = 100L)
        coEvery { recipeDao.getById(1L) } returns recipe
        coEvery { recipeDao.getActive() } returns listOf(recipe)
        coEvery { mixGenerator.generate(recipe, any()) } returns emptyList()
        coEvery { playlistDao.getById(100L) } returns PlaylistEntity(
            id = 100L, name = "Daily Discover", source = MusicSource.BOTH,
            sourceId = "stash_mix_1", type = PlaylistType.STASH_MIX,
            trackCount = 0, syncEnabled = true, isActive = true,
        )
        coEvery { playlistDao.getStreamableOrDoneTrackIdsForRecipe(1L) } returns listOf(555L)
        coEvery { playlistDao.getOrderedTrackIdsForPlaylist(100L) } returns emptyList()

        newWorker(recipeId = 1L).doWork()

        coVerify(atLeast = 1) { downloadNetworkPreference.current() }
    }

    // ── Daily Discover at 100% recommendations ────────────────────────────
    // The shipped recipe's ratio (StashMixDefaults) through the REAL generator:
    // it reads no downloads, and all 40 places come from the recipe's
    // recommendation backlog. A short backlog makes a shorter mix, never one
    // topped up with the user's own songs.

    private val libraryIds = (1L..10L).toList()

    private fun realGenerator(): MixGenerator {
        trackDao.stubLibrary(
            libraryIds.map {
                TrackEntity(
                    id = it, title = "Mine $it", artist = "Me",
                    canonicalTitle = "mine $it", canonicalArtist = "me", isDownloaded = true,
                )
            },
        )
        return MixGenerator(
            trackDao, mockk(relaxed = true), listeningEventDao, discoveryQueueDao,
            blocklistGuard, trackSkipEventDao,
            com.stash.core.data.mix.streamSwitch(),
        )
    }

    /** Refreshes Daily Discover with [finds] as its recommendation backlog; returns what was linked. */
    private suspend fun linkedFrom(finds: List<Long>): List<Long> {
        val recipe = recipe(id = 1L, name = "Daily Discover", playlistId = 100L)
        coEvery { recipeDao.getById(1L) } returns recipe
        coEvery { recipeDao.getActive() } returns listOf(recipe)
        coEvery { playlistDao.getById(100L) } returns PlaylistEntity(
            id = 100L, name = "Daily Discover", source = MusicSource.BOTH,
            sourceId = "stash_mix_1", type = PlaylistType.STASH_MIX,
            trackCount = 39, syncEnabled = true, isActive = true,
        )
        coEvery { playlistDao.getStreamableOrDoneTrackIdsForRecipe(1L) } returns finds
        coEvery { playlistDao.getOrderedTrackIdsForPlaylist(100L) } returns emptyList()
        val ordered = slot<List<Long>>()
        coEvery {
            playlistDao.replaceMixMembership(any(), capture(ordered), any(), any())
        } returns Unit

        newWorker(recipeId = 1L, generator = realGenerator()).doWork()

        return ordered.captured
    }

    @Test fun `all recommendations - 60 finds fill all 40 places, none of them a download`() = runTest {
        val finds = (1000L until 1060L).toList()

        val linked = linkedFrom(finds)

        assertEquals(40, linked.size)
        assertEquals(40, linked.toSet().size)
        assertTrue("every place is a find", linked.all { it in finds })
        assertTrue("no download is linked", linked.none { it in libraryIds })
        coVerify(exactly = 0) { trackDao.getMixPoolDownloaded() }
    }

    @Test fun `all recommendations - 12 finds make a 12-song mix, no downloads top it up`() = runTest {
        val finds = (1000L until 1012L).toList()

        val linked = linkedFrom(finds)

        assertEquals(12, linked.size)
        assertEquals(finds.toSet(), linked.toSet())
        coVerify(exactly = 0) { trackDao.getMixPoolDownloaded() }
    }

    // ── A song with several DONE queue rows ────────────────────────────────
    // The candidate query returns one row per DONE queue row, and a song can
    // have several for the recipe (on a phone: 1017 rows, 812 songs, 60 repeats
    // in the first 500). A repeat could be picked twice; the second insert was
    // dropped, leaving 39 rows, a gap at one position, and a count of 40.

    @Test fun `repeated finds are linked once - 45 rows of 35 songs make a 35-song mix`() = runTest {
        val finds = (1000L until 1035L).flatMap { if (it < 1010L) listOf(it, it) else listOf(it) }
        assertEquals(45, finds.size)

        val linked = linkedFrom(finds)

        assertEquals(35, linked.size)
        assertEquals("no song twice", linked.toSet().size, linked.size)
        assertEquals(finds.toSet(), linked.toSet())
    }

    @Test fun `repeated finds are linked once - with 60 songs among 80 rows all 40 places are distinct`() = runTest {
        val finds = (1000L until 1060L).flatMap { if (it % 3 == 0L) listOf(it, it) else listOf(it) }
        assertEquals(80, finds.size)

        val linked = linkedFrom(finds)

        // replaceMixMembership writes this list and counts its size: 40 rows, "40 tracks".
        assertEquals(40, linked.size)
        assertEquals("no song twice", 40, linked.toSet().size)
    }

    @Test fun `repeats don't use up the 500-row window - songs past it still fill the mix`() = runTest {
        // 500 rows of just 10 songs, then 40 more songs: cutting before removing the
        // repeats would leave 10 to choose from.
        val finds = List(500) { 1000L + it % 10 } + (2000L until 2040L)

        val linked = linkedFrom(finds)

        assertEquals(40, linked.size)
        assertEquals(40, linked.toSet().size)
    }

    /** The shipped Daily Discover: all recommendations, 40 places (StashMixDefaults). */
    private fun recipe(id: Long, name: String, playlistId: Long?) = StashMixRecipeEntity(
        id = id,
        name = name,
        discoveryRatio = 1.0f,
        targetLength = 40,
        playlistId = playlistId,
        isBuiltin = true,
        isActive = true,
    )
}
