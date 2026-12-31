package com.stash.feature.home

import com.stash.core.data.db.dao.StashMixRecipeDao
import com.stash.core.data.db.entity.StashMixRecipeEntity
import com.stash.core.data.discovery.HomeDiscoveryRepository
import com.stash.core.data.prefs.StreamingPreference
import com.stash.core.data.repository.MusicRepository
import com.stash.core.data.tipjar.TipJarRepository
import com.stash.core.data.tipjar.TipJarState
import com.stash.core.media.PlayerRepository
import com.stash.core.model.MusicSource
import com.stash.core.model.Playlist
import com.stash.core.model.PlaylistType
import com.stash.core.model.Track
import com.stash.data.download.backfill.MetadataBackfillState
import com.stash.data.download.lossless.LosslessSourcePreferences
import com.stash.data.ytmusic.model.AlbumSource
import com.stash.data.ytmusic.model.AlbumSummary
import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verifyBlocking

/**
 * Discovery-reshape contract for [HomeViewModel]: the Discover hero derives
 * from the builtin Daily Discover playlist, and [HomeUiState.isColdStart]
 * tracks its presence. [playHero] honours the Online/Offline toggle (offline
 * enqueues downloaded-only; streaming enqueues everything) — the gate that
 * used to live on the now-relocated `playPlaylist`.
 *
 * Same harness as :feature:library's LibraryViewModelMixTest —
 * mockito-kotlin, StandardTestDispatcher, mock collaborators.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class HomeViewModelTest {

    private val dispatcher = StandardTestDispatcher()

    /** The library of the last [buildVm]. */
    private lateinit var musicRepo: MusicRepository

    @Before fun setUp() { Dispatchers.setMain(dispatcher) }
    @After fun tearDown() { Dispatchers.resetMain() }

    private val downloaded = Track(
        id = 1L, title = "Local", artist = "A",
        isStreamable = true, isDownloaded = true,
        filePath = "/m/1.opus",
    )
    private val streamOnly = Track(
        id = 42L, title = "Cloud", artist = "A",
        isStreamable = true, isDownloaded = false, filePath = null,
    )

    // ------------------------------------------------------------------
    // Hero / cold-start
    // ------------------------------------------------------------------

    @Test
    fun `hero materializes when builtin Daily Discover has tracks`() = runTest {
        val daily = dailyDiscover(id = 7L, trackCount = 30, artUrl = "https://art/7")
        val vm = buildVm(playlists = listOf(daily), builtinIds = listOf(7L))

        val state = vm.uiState.first { !it.isLoading }

        val hero = state.hero
        assertThat(hero).isNotNull()
        assertThat(hero!!.title).isEqualTo("Daily Discover")
        assertThat(hero.subtitle).isEqualTo("30 tracks")
        assertThat(hero.artUrl).isEqualTo("https://art/7")
        assertThat(hero.playlistId).isEqualTo(7L)
        assertThat(state.isColdStart).isFalse()
        assertThat(state.heroBuilding).isFalse()
    }

    /** Offline mode plays only downloads, and Daily Discover is all streamed finds: no "30 tracks" promise. */
    @Test
    fun `in Offline mode the hero shows the Go Online hint`() = runTest {
        val daily = dailyDiscover(id = 7L, trackCount = 30)
        val vm = buildVm(playlists = listOf(daily), builtinIds = listOf(7L), streamingEnabled = false)

        val hero = vm.uiState.first { !it.isLoading }.hero

        assertThat(hero).isNotNull()
        assertThat(hero!!.offline).isTrue()
        // Still Daily Discover, still opens it: only the line under the title changes.
        assertThat(hero.playlistId).isEqualTo(7L)
    }

    @Test
    fun `in Online mode the hero shows its track count`() = runTest {
        val daily = dailyDiscover(id = 7L, trackCount = 30)
        val vm = buildVm(playlists = listOf(daily), builtinIds = listOf(7L), streamingEnabled = true)

        val hero = vm.uiState.first { !it.isLoading }.hero!!

        assertThat(hero.offline).isFalse()
        assertThat(hero.subtitle).isEqualTo("30 tracks")
    }

    @Test
    fun `daily discover's songs are published for home's other shelves while its hero shows`() = runTest {
        val daily = dailyDiscover(id = 7L, trackCount = 2)
        val songs = listOf(Track(id = 1L, title = "Africa", artist = "Toto"), Track(id = 2L, title = "Take On Me", artist = "a-ha"))
        val shown = com.stash.core.data.home.HomeShownSongs()
        val vm = buildVm(playlists = listOf(daily), builtinIds = listOf(7L), heroTracks = songs, shownSongs = shown)
        runCurrent()
        val keys = setOf(
            com.stash.core.data.home.BecauseYouLike.songKey("Africa", "Toto"),
            com.stash.core.data.home.BecauseYouLike.songKey("Take On Me", "a-ha"),
        )
        assertThat(shown.keys.value[com.stash.core.data.home.HomeShownSongs.DAILY_DISCOVER]).isEqualTo(keys)
        // Minimized, the hero isn't on Home: its songs are free for the other shelves again
        vm.setHeroMinimized(true)
        runCurrent()
        assertThat(shown.keys.value[com.stash.core.data.home.HomeShownSongs.DAILY_DISCOVER]).isEmpty()
        vm.setHeroMinimized(false)
        runCurrent()
        assertThat(shown.keys.value[com.stash.core.data.home.HomeShownSongs.DAILY_DISCOVER]).isEqualTo(keys)
    }

    @Test
    fun `with discover hidden, daily discover's songs aren't held back`() = runTest {
        val daily = dailyDiscover(id = 7L, trackCount = 1)
        val shown = com.stash.core.data.home.HomeShownSongs()
        buildVm(
            playlists = listOf(daily), builtinIds = listOf(7L),
            heroTracks = listOf(Track(id = 1L, title = "Africa", artist = "Toto")),
            shownSongs = shown,
            visibleSections = com.stash.core.data.prefs.HomeSection.entries - com.stash.core.data.prefs.HomeSection.DISCOVER,
        )
        runCurrent()
        assertThat(shown.keys.value[com.stash.core.data.home.HomeShownSongs.DAILY_DISCOVER].orEmpty()).isEmpty()
    }

    /**
     * Fresh install: Home subscribes before the first mix refresh writes Daily
     * Discover's playlist_id. The builtin ids were read once, so the hero never
     * appeared and Daily Discover sat in "Your mixes" until the process restarted.
     */
    @Test
    fun `hero appears when Daily Discover materializes after Home subscribed`() = runTest {
        val daily = dailyDiscover(id = 7L, trackCount = 30)
        val recipes = MutableStateFlow(listOf(builtinRecipe(id = 1L, playlistId = null)))
        val vm = buildVm(playlists = listOf(daily), recipes = recipes)
        val before = vm.uiState.first { !it.isLoading }
        assertThat(before.hero).isNull()

        recipes.value = listOf(builtinRecipe(id = 1L, playlistId = 7L))

        val after = vm.uiState.first { it.hero != null }
        assertThat(after.hero!!.playlistId).isEqualTo(7L)
        assertThat(after.yourMixes.map { it.id }).doesNotContain(7L)
    }

    @Test
    fun `the hero pager's cards follow the listener's order, and lead with Daily Discover until there is one`() = runTest {
        val playlists = listOf(
            dailyDiscover(id = 7L, trackCount = 30),
            dailyDiscover(id = 8L, trackCount = 5).copy(name = "Calm"),
            dailyDiscover(id = 9L, trackCount = 5).copy(name = "Run"),
        )
        val before = buildVm(playlists = playlists, builtinIds = listOf(7L)).uiState.first { !it.isLoading }
        assertThat(before.heroCards(minimized = false).map { it.key }).containsExactly("discover", "8", "9").inOrder()

        val after = buildVm(playlists = playlists, builtinIds = listOf(7L), cardOrder = listOf("9", "discover", "8")).uiState.first { !it.isLoading }
        assertThat(after.heroCards(minimized = false).map { it.key }).containsExactly("9", "discover", "8").inOrder()
        // Minimized for now, Daily Discover leaves the others' order as it is
        assertThat(after.heroCards(minimized = true).map { it.key }).containsExactly("9", "8").inOrder()
    }

    @Test
    fun `a mix of the listener's own shows its record, bent by its feels, unless they chose a picture or it has no song`() = runTest {
        fun own(id: Long, playlistId: Long, feels: String) = builtinRecipe(id = id, playlistId = playlistId).copy(name = "Mix $id", isBuiltin = false, moodKeysCsv = feels)
        val covers = listOf("http://c/1.jpg", "http://c/2.jpg")
        val chosen = "file:///data/files/playlist_covers/9.jpg"
        val vm = buildVm(
            playlists = listOf(
                dailyDiscover(id = 8L, trackCount = 20).copy(artUrl = covers.first(), artTileUrls = covers),
                dailyDiscover(id = 9L, trackCount = 20).copy(artUrl = chosen, artTileUrls = listOf(chosen)),
                dailyDiscover(id = 10L, trackCount = 1).copy(artUrl = null, artTileUrls = emptyList()),
            ),
            recipes = flowOf(listOf(own(2L, 8L, "chill,sleep"), own(3L, 9L, "party"), own(4L, 10L, "focus"))),
        )
        val mixes = vm.uiState.first { !it.isLoading }.yourMixes.associateBy { it.id }
        assertThat(mixes.getValue(8L).feels).containsExactly("chill", "sleep").inOrder()
        assertThat(mixes.getValue(8L).covers).isEqualTo(covers)
        assertThat(mixes.getValue(9L).feels).isNull()
        assertThat(mixes[10L]?.feels).isNull()
    }

    @Test
    fun `no hero when builtin Daily Discover is empty`() = runTest {
        val daily = dailyDiscover(id = 7L, trackCount = 0)
        val vm = buildVm(playlists = listOf(daily), builtinIds = listOf(7L))

        val state = vm.uiState.first { !it.isLoading }

        assertThat(state.hero).isNull()
        assertThat(state.isColdStart).isTrue()
        // Materialized, empty, and discovery owes it nothing: not "building".
        assertThat(state.heroBuilding).isFalse()
    }

    /** First run: the hero slot says Daily Discover is coming instead of sitting empty. */
    @Test
    fun `hero slot is building before Daily Discover materializes`() = runTest {
        val vm = buildVm(recipes = flowOf(listOf(builtinRecipe(id = 1L, playlistId = null))))

        val state = vm.uiState.first { !it.isLoading }

        assertThat(state.hero).isNull()
        assertThat(state.heroBuilding).isTrue()
    }

    @Test
    fun `hero slot is building while discovery still owes an empty Daily Discover tracks`() = runTest {
        val vm = buildVm(
            playlists = listOf(dailyDiscover(id = 7L, trackCount = 0)),
            builtinIds = listOf(7L),
            discoveryCounts = listOf(
                com.stash.core.data.db.dao.DiscoveryQueueDao.RecipeDiscoveryCount(recipeId = 1L, count = 8),
            ),
        )

        val state = vm.uiState.first { !it.isLoading }

        assertThat(state.hero).isNull()
        assertThat(state.heroBuilding).isTrue()
    }

    @Test
    fun `hero slot is not building with Stash Mixes turned off`() = runTest {
        val vm = buildVm(
            recipes = flowOf(listOf(builtinRecipe(id = 1L, playlistId = null).copy(isActive = false))),
        )

        val state = vm.uiState.first { !it.isLoading }

        assertThat(state.heroBuilding).isFalse()
    }

    // ------------------------------------------------------------------
    // "Your playlists" Liked card
    // ------------------------------------------------------------------

    @Test
    fun `liked card de-dupes the merged count across liked playlists`() = runTest {
        // getTracksByPlaylist(any()) returns the same list for BOTH liked
        // playlists: a naive sum would be 6, the de-duped union is 3.
        val liked = listOf(
            Track(id = 1L, title = "A", artist = "X"),
            Track(id = 2L, title = "B", artist = "X"),
            Track(id = 3L, title = "C", artist = "X"),
        )
        val vm = buildVm(
            heroTracks = liked,
            likedCardEnabled = true,
            likedPlaylists = listOf(
                Playlist(id = 91L, name = "Stash Liked", source = MusicSource.LOCAL, type = PlaylistType.STASH_LIKED),
                Playlist(id = 92L, name = "Liked Songs", source = MusicSource.SPOTIFY, type = PlaylistType.LIKED_SONGS),
            ),
        )

        val state = vm.uiState.first { it.likedCard != null }

        assertThat(state.likedCard?.trackCount).isEqualTo(3)
    }

    @Test
    fun `liked card stays null while the setting is off`() = runTest {
        val vm = buildVm(likedCardEnabled = false)

        val state = vm.uiState.first { !it.isLoading }

        assertThat(state.likedCard).isNull()
    }

    @Test
    fun `no hero when there is no builtin playlist`() = runTest {
        val vm = buildVm(playlists = emptyList(), builtinIds = emptyList())

        val state = vm.uiState.first { !it.isLoading }

        assertThat(state.hero).isNull()
        assertThat(state.isColdStart).isTrue()
    }

    // ------------------------------------------------------------------
    // playHero — Online/Offline gate
    // ------------------------------------------------------------------

    @Test
    fun `playHero in Download mode enqueues downloaded and stream-only alike`() = runTest {
        // The Download switch decides what sync writes to disk, never what
        // plays: a stream-only hero track is queued whichever way it is set.
        val playerRepo = mock<PlayerRepository>()
        val vm = buildVm(
            playlists = listOf(dailyDiscover(id = 7L, trackCount = 2)),
            builtinIds = listOf(7L),
            heroTracks = listOf(downloaded, streamOnly),
            streamingEnabled = false,
            playerRepository = playerRepo,
        )
        vm.uiState.first { !it.isLoading } // materialize the hero

        vm.playHero()
        runCurrent()

        val queueCaptor = argumentCaptor<List<Track>>()
        verifyBlocking(playerRepo) { setQueue(queueCaptor.capture(), any(), any()) }
        assertThat(queueCaptor.firstValue.map { it.id }).containsExactly(1L, 42L)
    }

    @Test
    fun `playHero streaming on enqueues downloaded and stream-only`() = runTest {
        val playerRepo = mock<PlayerRepository>()
        val vm = buildVm(
            playlists = listOf(dailyDiscover(id = 7L, trackCount = 2)),
            builtinIds = listOf(7L),
            heroTracks = listOf(downloaded, streamOnly),
            streamingEnabled = true,
            playerRepository = playerRepo,
        )
        vm.uiState.first { !it.isLoading } // materialize the hero

        vm.playHero()
        runCurrent()

        val queueCaptor = argumentCaptor<List<Track>>()
        verifyBlocking(playerRepo) { setQueue(queueCaptor.capture(), any(), any()) }
        assertThat(queueCaptor.firstValue.map { it.id }).containsExactly(1L, 42L)
    }

    // ------------------------------------------------------------------
    // Lossless-offline banner
    // ------------------------------------------------------------------

    /** qbdlx has missed enough consecutive resolves to read as down. */
    private fun downHealth() = com.stash.core.media.streaming.LosslessSourceHealth().apply {
        repeat(com.stash.core.media.streaming.LosslessSourceHealth.LOSSLESS_DOWN_THRESHOLD) {
            recordLosslessMiss()
        }
    }

    @Test
    fun `lossless offline shows when qbdlx looks dead and nothing is user-owned`() = runTest {
        val vm = buildVm(
            losslessEnabled = true,
            losslessSourceHealth = downHealth(),
            anyUserOwned = false,
        )

        val state = vm.uiState.first { !it.isLoading }

        assertThat(state.showLosslessOffline).isTrue()
    }

    /**
     * The regression this rewrite fixes: the old single-source check told a user
     * with their own Qobuz account connected to go connect a lossless source
     * they already have.
     */
    @Test
    fun `lossless offline hidden for a user who owns a lossless source`() = runTest {
        val vm = buildVm(
            losslessEnabled = true,
            losslessSourceHealth = downHealth(),
            anyUserOwned = true,
        )

        val state = vm.uiState.first { !it.isLoading }

        assertThat(state.showLosslessOffline).isFalse()
    }

    @Test
    fun `lossless offline hidden while qbdlx is healthy`() = runTest {
        val vm = buildVm(losslessEnabled = true, anyUserOwned = false)

        val state = vm.uiState.first { !it.isLoading }

        assertThat(state.showLosslessOffline).isFalse()
    }

    @Test
    fun `lossless offline hidden while lossless is switched off`() = runTest {
        val vm = buildVm(
            losslessEnabled = false,
            losslessSourceHealth = downHealth(),
            anyUserOwned = false,
        )

        val state = vm.uiState.first { !it.isLoading }

        assertThat(state.showLosslessOffline).isFalse()
    }

    @Test
    fun `lossless offline hidden once dismissed`() = runTest {
        val vm = buildVm(
            losslessEnabled = true,
            losslessSourceHealth = downHealth(),
            anyUserOwned = false,
            losslessOfflineDismissed = true,
        )

        val state = vm.uiState.first { !it.isLoading }

        assertThat(state.showLosslessOffline).isFalse()
    }

    @Test
    fun `dismissLosslessOffline writes its key`() = runTest {
        val prefs = losslessPrefsMock(losslessEnabled = true)
        val vm = buildVm(losslessPrefs = prefs)

        vm.dismissLosslessOffline()
        runCurrent()

        verifyBlocking(prefs) { setLosslessOfflineDismissed(true) }
    }

    // ------------------------------------------------------------------
    // Helpers
    // ------------------------------------------------------------------

    private fun dailyDiscover(id: Long, trackCount: Int, artUrl: String? = null) = Playlist(
        id = id,
        name = "Daily Discover",
        source = MusicSource.SPOTIFY,
        type = PlaylistType.STASH_MIX,
        trackCount = trackCount,
        artUrl = artUrl,
    )

    private fun builtinRecipe(id: Long, playlistId: Long?) = StashMixRecipeEntity(
        id = id,
        name = "Daily Discover",
        isBuiltin = true,
        playlistId = playlistId,
    )

    private fun albumSummary(id: String) = AlbumSummary(
        id = id, title = "T", artist = "A", thumbnailUrl = null, year = null,
        source = AlbumSource.QOBUZ,
    )

    private fun buildVm(
        playlists: List<Playlist> = emptyList(),
        builtinIds: List<Long> = emptyList(),
        heroTracks: List<Track> = emptyList(),
        // Named to avoid shadowing HomeSectionsPreference.showLikedOnHome
        // inside the `on { }` stubbing lambda (params outrank the receiver).
        likedCardEnabled: Boolean = false,
        cardOrder: List<String> = emptyList(),
        likedPlaylists: List<Playlist> = emptyList(),
        streamingEnabled: Boolean = true,
        playerRepository: PlayerRepository = mock(),
        discoveryAlbums: List<AlbumSummary> = emptyList(),
        homeDiscovery: HomeDiscoveryRepository? = null,
        losslessEnabled: Boolean = false,
        losslessSourceHealth: com.stash.core.media.streaming.LosslessSourceHealth =
            com.stash.core.media.streaming.LosslessSourceHealth(),
        anyUserOwned: Boolean = false,
        losslessOfflineDismissed: Boolean = false,
        losslessPrefs: LosslessSourcePreferences? = null,
        /** Overrides the recipes otherwise built from [builtinIds]. */
        recipes: kotlinx.coroutines.flow.Flow<List<StashMixRecipeEntity>>? = null,
        /** Non-failed discovery rows per recipe (builtin recipes get ids 1, 2, … from [builtinIds]). */
        discoveryCounts: List<com.stash.core.data.db.dao.DiscoveryQueueDao.RecipeDiscoveryCount> = emptyList(),
        shownSongs: com.stash.core.data.home.HomeShownSongs = com.stash.core.data.home.HomeShownSongs(),
        visibleSections: List<com.stash.core.data.prefs.HomeSection> = com.stash.core.data.prefs.HomeSection.entries.toList(),
    ): HomeViewModel {
        musicRepo = mock<MusicRepository> {
            on { getAllPlaylists() } doReturn flowOf(playlists)
            on { getTracksByPlaylist(any()) } doReturn flowOf(heroTracks)
            on { getShownTracksByPlaylist(any()) } doReturn flowOf(heroTracks)
            // Feeds likedCardFlow when showLikedOnHome is on — an unstubbed
            // (null) flow would NPE that combine (same trap as below).
            on { getPlaylistsByType(eq(PlaylistType.STASH_LIKED)) } doReturn
                flowOf(likedPlaylists.filter { it.type == PlaylistType.STASH_LIKED })
            on { getPlaylistsByType(eq(PlaylistType.LIKED_SONGS)) } doReturn
                flowOf(likedPlaylists.filter { it.type == PlaylistType.LIKED_SONGS })
        }
        val recipeDao = mock<StashMixRecipeDao> {
            // Feeds the homePlaylistFlow combine — an unstubbed (null) flow
            // NPEs the combine and uiState never emits (tests hang). The builtin
            // ids are derived from it.
            on { observeAll() } doReturn (
                recipes ?: flowOf(builtinIds.mapIndexed { i, id -> builtinRecipe(i + 1L, id) })
            )
        }
        val streamingPreference = mock<StreamingPreference> {
            on { enabled } doReturn flowOf(streamingEnabled)
            onBlocking { current() } doReturn streamingEnabled
        }
        val prefs = losslessPrefs ?: losslessPrefsMock(losslessEnabled, losslessOfflineDismissed)
        // init {} reads isStale() (suspend, primitive Boolean) — stub it so the
        // cold-start warm-up coroutine doesn't NPE on an unboxed null. `state`
        // feeds the uiState combine, so it must emit.
        val tipJar = mock<TipJarRepository> {
            on { state } doReturn MutableStateFlow(TipJarState.EMPTY)
            onBlocking { isStale() } doReturn false
        }
        val metadataBackfill = mock<MetadataBackfillState> {
            on { snapshot } doReturn flowOf(
                MetadataBackfillState.BackfillSnapshot(
                    MetadataBackfillState.State.IDLE, 0, 0, 0, null,
                ),
            )
        }
        val discovery = homeDiscovery ?: mock<HomeDiscoveryRepository> {
            onBlocking { newReleases(anyOrNull()) } doReturn discoveryAlbums
            onBlocking { topAlbums(anyOrNull()) } doReturn emptyList()
            onBlocking { communityPlaylists(anyOrNull()) } doReturn emptyList()
            on { reconnects } doReturn MutableStateFlow(0)
        }
        // Feeds the homePlaylistFlow combine — must emit or uiState never does.
        val discoveryQueueDao = mock<com.stash.core.data.db.dao.DiscoveryQueueDao> {
            on { observeNonFailedCountsByRecipe() } doReturn flowOf(discoveryCounts)
        }
        // Same deal: the rail-recency source is the 5th arm of that combine, and
        // an unstubbed Flow returns null, so combine never emits and every test
        // times out rather than failing on an assertion.
        val playlistDao = mock<com.stash.core.data.db.dao.PlaylistDao> {
            on { observeLatestAdditionPerPlaylist() } doReturn flowOf(emptyList())
        }
        return HomeViewModel(
            musicRepository = musicRepo,
            playerRepository = playerRepository,
            losslessPrefs = prefs,
            settingsDeepLinkController = mock(),
            libraryDeepLinkController = com.stash.core.data.navigation.LibraryDeepLinkController(),
            tipJarRepository = tipJar,
            recipeDao = recipeDao,
            discoveryQueueDao = discoveryQueueDao,
            playlistDao = playlistDao,
            downloadNetworkPreference = mock(),
            streamingPreference = streamingPreference,
            metadataBackfillState = metadataBackfill,
            homeDiscoveryRepository = discovery,
            // Discovery on + every section visible = rows fetch, matching the
            // pre-existing test expectations.
            homeDiscoveryPreference = mock {
                on { enabled } doReturn flowOf(true)
            },
            // Rotation off: the existing rail tests assert the freshest-first order.
            mixRotationPreference = mock {
                on { rotation } doReturn flowOf(com.stash.core.data.prefs.MixRotation.OFF)
                on { unplayedFirst } doReturn flowOf(false)
            },
            homeSectionsPreference = mock {
                on { this.visibleSections } doReturn flowOf(visibleSections)
                // Feeds likedCardFlow — an unstubbed (null) flow NPEs the
                // uiState pairing combine and every test hangs, not fails.
                on { showLikedOnHome } doReturn flowOf(likedCardEnabled)
                on { this.cardOrder } doReturn flowOf(cardOrder)
            },
            // Defaults: fresh health (starts healthy) + nothing user-owned, so
            // the lossless-offline banner stays out of existing tests.
            losslessSourceHealth = losslessSourceHealth,
            losslessAvailability = mock {
                on { this.anyUserOwned } doReturn flowOf(anyUserOwned)
            },
            shownSongs = shownSongs,
            context = mock(),
        )
    }

    /**
     * Every lossless pref the ViewModel's combines read. An unstubbed Flow is
     * null, which NPEs the combine and hangs the test instead of failing it.
     */
    private fun losslessPrefsMock(
        losslessEnabled: Boolean = false,
        losslessOfflineDismissed: Boolean = false,
    ) = mock<LosslessSourcePreferences> {
        on { enabled } doReturn flowOf(losslessEnabled)
        on { bannerDismissed } doReturn flowOf(false)
        on { this.losslessOfflineDismissed } doReturn flowOf(losslessOfflineDismissed)
    }

    // ------------------------------------------------------------------
    // Delete mix
    // ------------------------------------------------------------------

    @Test
    fun `Delete mix deletes the mix, never its songs`() = runTest {
        val mix = Playlist(id = 9L, name = "Night drive", source = MusicSource.BOTH, type = PlaylistType.STASH_MIX)
        val vm = buildVm(playlists = listOf(mix))

        vm.deleteCustomMix(9L)
        runCurrent()

        verifyBlocking(musicRepo) { deleteMix(9L) }
        verifyBlocking(musicRepo, never()) { deletePlaylistWithCascade(any(), any()) }
    }

    // ------------------------------------------------------------------
    // Qobuz discovery rows + genre filter
    // ------------------------------------------------------------------

    @Test
    fun `discovery rows load for All genre on init`() = runTest {
        val vm = buildVm(discoveryAlbums = listOf(albumSummary("a1")))

        val state = vm.uiState.first { it.newReleases.isNotEmpty() }

        assertThat(state.selectedGenre).isEqualTo("All")
        assertThat(state.newReleases.single().id).isEqualTo("a1")
    }

    @Test
    fun `onSelectGenre re-fetches rows with that genre id`() = runTest {
        val repo = mock<HomeDiscoveryRepository> {
            onBlocking { newReleases(anyOrNull()) } doReturn emptyList()
            onBlocking { topAlbums(anyOrNull()) } doReturn emptyList()
            onBlocking { communityPlaylists(anyOrNull()) } doReturn emptyList()
            on { reconnects } doReturn MutableStateFlow(0)
        }
        val vm = buildVm(homeDiscovery = repo)
        vm.uiState.first { !it.isLoading }

        vm.onSelectGenre("Pop/Rock")
        runCurrent()

        assertThat(vm.uiState.value.selectedGenre).isEqualTo("Pop/Rock")
        verifyBlocking(repo) { newReleases(eq(112)) }   // Pop/Rock genre_id
    }

    @Test
    fun `back online, the rows that couldn't load are asked for again`() = runTest {
        val online = MutableStateFlow(0)
        val repo = mock<HomeDiscoveryRepository> {
            onBlocking { newReleases(anyOrNull()) } doReturn emptyList<AlbumSummary>() doReturn listOf(albumSummary("a1"))
            onBlocking { topAlbums(anyOrNull()) } doReturn emptyList()
            onBlocking { communityPlaylists(anyOrNull()) } doReturn emptyList()
            on { reconnects } doReturn online
        }
        val vm = buildVm(homeDiscovery = repo)
        backgroundScope.launch { vm.uiState.collect {} }
        runCurrent()
        assertThat(vm.uiState.value.newReleases).isEmpty()

        online.value = 1
        runCurrent()

        assertThat(vm.uiState.value.newReleases.single().id).isEqualTo("a1")
    }
}
