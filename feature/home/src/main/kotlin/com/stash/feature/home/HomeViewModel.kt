package com.stash.feature.home

import android.content.Context
import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.workDataOf
import com.stash.core.data.db.PlaylistCoverFiles
import com.stash.core.data.db.dao.DiscoveryQueueDao
import com.stash.core.data.db.dao.StashMixRecipeDao
import com.stash.core.data.discovery.GenreCatalog
import com.stash.core.data.discovery.HomeDiscoveryRepository
import com.stash.core.data.home.HomeShownSongs
import com.stash.core.data.mix.MixBuildState
import com.stash.core.data.mix.feels
import com.stash.core.data.mix.mixBuildState
import com.stash.core.data.prefs.DownloadNetworkPreference
import com.stash.core.data.prefs.StreamingPreference
import com.stash.core.data.repository.MusicRepository
import com.stash.core.data.sync.workers.StashDiscoveryWorker
import com.stash.core.data.sync.workers.StashMixRefreshWorker
import com.stash.core.media.PlayerRepository
import com.stash.core.model.Playlist
import com.stash.data.download.lossless.LosslessSourcePreferences
import com.stash.data.download.backfill.MetadataBackfillState
import com.stash.data.ytmusic.model.AlbumSummary
import com.stash.data.ytmusic.model.PlaylistSummary
import com.stash.feature.home.R
import com.stash.feature.home.banner.MetadataBackfillBannerState
import com.stash.feature.home.banner.metadataBackfillBannerStateFor
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.scan
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

/**
 * ViewModel for the redesigned Home screen — a pure *discovery* surface.
 *
 * Home now carries only the **Discover hero** (the materialized builtin Daily
 * Discover playlist) plus the persistent "chrome": tip-jar pill, lossless
 * prompt, metadata-backfill banner, and the streaming toggle. All library
 * content (mixes, liked songs, recently-added, custom playlists) and its
 * flows/methods were relocated to the Library screen (`:feature:library`).
 *
 * Data sources are Flow-based so the hero updates automatically when the
 * Daily Discover playlist materializes after a discovery run.
 */
@HiltViewModel
class HomeViewModel @Inject constructor(
    private val musicRepository: MusicRepository,
    private val playerRepository: PlayerRepository,
    private val losslessPrefs: LosslessSourcePreferences,
    private val settingsDeepLinkController: com.stash.core.data.navigation.SettingsDeepLinkController,
    private val libraryDeepLinkController: com.stash.core.data.navigation.LibraryDeepLinkController,
    private val tipJarRepository: com.stash.core.data.tipjar.TipJarRepository,
    private val recipeDao: StashMixRecipeDao,
    private val discoveryQueueDao: DiscoveryQueueDao,
    private val playlistDao: com.stash.core.data.db.dao.PlaylistDao,
    private val downloadNetworkPreference: DownloadNetworkPreference,
    private val streamingPreference: StreamingPreference,
    private val homeDiscoveryPreference: com.stash.core.data.prefs.HomeDiscoveryPreference,
    private val homeSectionsPreference: com.stash.core.data.prefs.HomeSectionsPreference,
    private val mixRotationPreference: com.stash.core.data.prefs.HomeMixRotationPreference,
    private val metadataBackfillState: MetadataBackfillState,
    private val homeDiscoveryRepository: HomeDiscoveryRepository,
    private val losslessSourceHealth: com.stash.core.media.streaming.LosslessSourceHealth,
    private val losslessAvailability: com.stash.data.download.lossless.LosslessAvailability,
    private val shownSongs: HomeShownSongs,
    @param:ApplicationContext private val context: Context,
) : ViewModel() {

    /**
     * Master streaming-mode toggle observed by the Home `StreamingModeToggle`.
     * Mirrors [StreamingPreference.enabled] one-for-one — writes route
     * through `MusicRepository.applyStreamingMode` (currently just a pref
     * write — v0.9.30 Path A: Library is downloaded-only regardless).
     *
     * Gated for visibility by `StashConstants.STREAMING_ENGINE_ENABLED`
     * inside the composable — the StateFlow keeps emitting regardless,
     * so when the kill-switch is flipped on the Home toggle picks up the
     * current pref value immediately without a recompose cycle.
     */
    val streamingEnabled: StateFlow<Boolean> = streamingPreference.enabled
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5_000),
            initialValue = false,
        )

    /**
     * One-shot event: emit when the user is about to enable streaming for
     * the first time so the Home screen can show the privacy disclosure
     * dialog. The pref is already being flipped — the dialog is purely
     * informational ("here's what streaming means"), not a confirmation
     * gate.
     */
    private val _showStreamingDisclosure = MutableSharedFlow<Unit>(
        extraBufferCapacity = 1,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    val showStreamingDisclosure: SharedFlow<Unit> = _showStreamingDisclosure.asSharedFlow()

    /**
     * v0.9.30 Path A: simplified one-arg streaming toggle.
     *
     * Off→On: if the user has never seen the disclosure, emit a one-shot
     * event so the screen renders the AlertDialog after the pref flips.
     * On→Off: no prompt — flip the pref instantly.
     *
     * Library is always downloaded-only regardless of this toggle; the
     * pref gates only search-tap streaming and the Now Playing wifi
     * indicator. See `MusicRepository.applyStreamingMode` for the
     * (deliberately minimal) side-effects.
     */
    fun onStreamingToggle(enabled: Boolean) {
        viewModelScope.launch {
            musicRepository.applyStreamingMode(enabled = enabled)
            if (enabled) {
                val prefs = context.getSharedPreferences(
                    STREAMING_DISCLOSURE_PREFS,
                    Context.MODE_PRIVATE,
                )
                if (!prefs.getBoolean(STREAMING_DISCLOSURE_SEEN_KEY, false)) {
                    _showStreamingDisclosure.tryEmit(Unit)
                    prefs.edit().putBoolean(STREAMING_DISCLOSURE_SEEN_KEY, true).apply()
                }
            }
        }
    }

    private val _userMessages = MutableSharedFlow<String>(
        extraBufferCapacity = 8,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    /** One-shot snackbar messages. */
    val userMessages: SharedFlow<String> = _userMessages.asSharedFlow()

    init {
        // v0.9.13: warm the tip-jar cache on cold-start, then trigger a
        // network refresh if the cache is stale (>15 min). Failures are
        // silently absorbed by the repo — the pill always shows
        // something thanks to the bundled fallback.
        viewModelScope.launch {
            tipJarRepository.warmUp()
            if (tipJarRepository.isStale()) {
                tipJarRepository.refresh()
            }
        }
    }

    /** v0.9.13: callable from the screen on resume to keep the pill fresh. */
    fun refreshTipJarIfStale() {
        viewModelScope.launch {
            if (tipJarRepository.isStale()) tipJarRepository.refresh()
        }
    }

    /**
     * Session-scoped "minimize Daily Discover": long-press the hero →
     * "Minimize for now" drops the hero page until the next app launch.
     * Deliberately not persisted — it's "hide it for a bit", not a setting.
     */
    private val _heroMinimized = MutableStateFlow(false)
    val heroMinimized: StateFlow<Boolean> = _heroMinimized

    fun setHeroMinimized(minimized: Boolean) {
        _heroMinimized.value = minimized
    }

    /** Saves the hero pager's cards in the order of [keys], the ones on Home now ([HeroCard.key]). */
    fun setCardOrder(keys: List<String>) {
        viewModelScope.launch { homeSectionsPreference.setCardOrder(keys) }
    }

    init {
        publishDailyDiscoverSongs()
    }

    /**
     * Daily Discover's songs while its hero is on Home (Discover shown, the hero not minimized): "Because you like"
     * leaves them out of its rows as they're shown ([HomeShownSongs]), and has them back once it isn't. The playlist
     * is the hero's: the first built-in recipe's (homePlaylistFlow).
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    private fun publishDailyDiscoverSongs() {
        viewModelScope.launch {
            combine(
                recipeDao.observeAll().map { recipes ->
                    recipes.filter { it.isBuiltin }.sortedBy { it.id }.firstNotNullOfOrNull { it.playlistId }
                },
                homeSectionsPreference.visibleSections.map { com.stash.core.data.prefs.HomeSection.DISCOVER in it },
                _heroMinimized,
            ) { playlistId, discoverShown, minimized -> playlistId.takeIf { discoverShown && !minimized } }
                .distinctUntilChanged()
                .flatMapLatest { id -> if (id == null) flowOf(emptyList<com.stash.core.model.Track>()) else musicRepository.getTracksByPlaylist(id) }
                .map { tracks -> tracks.map { it.title to it.artist } }
                .distinctUntilChanged()
                .catch { e -> Log.w(TAG, "Daily Discover's songs for Home's other shelves didn't load: ${e.message}") }
                .collect { songs -> shownSongs.publish(HomeShownSongs.DAILY_DISCOVER, songs) }
        }
    }

    /** Everything derived from the playlists + recipe streams in one holder. */
    private data class HomePlaylistData(
        val hero: DiscoverHeroState?,
        val heroBuilding: Boolean,
        val madeForYou: List<HomeMix>,
        val radios: List<HomeMix>,
        val moodDecades: List<HomeMix>,
        val yourMixes: List<HomeMix>,
        val customMixPlaylistIds: Set<Long>,
        val yourPlaylists: List<HomeMix>,
        /** Rides along to [uiState]: the listener's order for the hero pager's cards. */
        val cardOrder: List<String> = emptyList(),
    )

    /** What the service rails' order depends on besides the playlists: see [rotated]. */
    private data class RotationInputs(
        val rotation: com.stash.core.data.prefs.MixRotation,
        /** Barely played mix ids, or null with "Unplayed mixes first" off. */
        val unplayed: Set<Long>?,
    )

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private val rotationInputs: Flow<RotationInputs> = combine(
        mixRotationPreference.rotation,
        mixRotationPreference.unplayedFirst.flatMapLatest { on ->
            // The play-share scan re-runs on every play, so it only runs while it's used.
            if (on) {
                playlistDao.observeMixPlayedShare().map { barelyPlayedMixIds(it) }.distinctUntilChanged()
            } else {
                flowOf(null)
            }
        },
    ) { rotation, unplayed -> RotationInputs(rotation, unplayed) }

    private val homePlaylistFlow: Flow<HomePlaylistData> = combine(
        musicRepository.getAllPlaylists(),
        recipeDao.observeAll(),
        discoveryQueueDao.observeNonFailedCountsByRecipe(),
        // Orders the rails by what actually changed — see freshestFirst.
        playlistDao.observeLatestAdditionPerPlaylist(),
        rotationInputs,
    ) { playlists, recipes, discoveryCounts, recency, rotationIn ->
        // Builtin ids come from the OBSERVED recipes. They used to be a one-shot
        // read, which on a fresh install ran before the first mix refresh wrote
        // Daily Discover's playlist_id: the read returned nothing and never
        // re-ran, so the hero never appeared and Daily Discover was filed under
        // "Your mixes" as if the user had built it, until the process restarted.
        // By id, the order the old `getBuiltinPlaylistIds` table scan returned.
        val builtinIdList = recipes.filter { it.isBuiltin }.sortedBy { it.id }.mapNotNull { it.playlistId }
        val builtinIds = builtinIdList.toSet()
        val customRecipes = recipes.filter { !it.isBuiltin && it.playlistId != null }
        val customMixPlaylistIds = customRecipes.mapNotNull { it.playlistId }.toSet()
        val feels = customRecipes.associate { it.playlistId to it.feels() }

        // Per-custom-mix build state (Building… / No tracks) — mirrors LibraryViewModel.
        val trackCounts = playlists.associate { it.id to it.trackCount }
        val discoveryByRecipe = discoveryCounts.associate { it.recipeId to it.count }
        val buildingMixIds = mutableSetOf<Long>()
        val emptyMixIds = mutableSetOf<Long>()
        for (recipe in customRecipes) {
            val playlistId = recipe.playlistId ?: continue
            when (
                mixBuildState(
                    recipe = recipe,
                    trackCount = trackCounts[playlistId] ?: 0,
                    nonFailedDiscoveryCount = discoveryByRecipe[recipe.id] ?: 0,
                )
            ) {
                MixBuildState.BUILDING -> buildingMixIds.add(playlistId)
                MixBuildState.EMPTY -> emptyMixIds.add(playlistId)
                MixBuildState.READY -> Unit
            }
        }

        // Hero: the builtin Daily Discover playlist, once it has materialized.
        val hero = playlists
            .firstOrNull { it.id == builtinIdList.firstOrNull() && it.trackCount > 0 }
            ?.let { playlist ->
                DiscoverHeroState(
                    title = playlist.name,
                    subtitle = runCatching {
                        context.resources.getQuantityString(
                            R.plurals.home_tracks_count,
                            playlist.trackCount,
                            playlist.trackCount,
                        )
                    }.getOrNull() ?: "${playlist.trackCount} tracks", // the card's eyebrow says "Updated daily"
                    artUrl = playlist.artUrl,
                    playlistId = playlist.id,
                )
            }

        // No hero yet, but Daily Discover is on its way (fresh install, before
        // its first tracks land): Home holds the slot with a "Building…" card
        // rather than nothing. The recipe is the same first builtin the hero reads.
        val dailyRecipe = recipes.filter { it.isBuiltin }.minByOrNull { it.id }
        val heroBuilding = hero == null && dailyRecipe != null && dailyDiscoverBuilding(
            active = dailyRecipe.isActive,
            materialized = dailyRecipe.playlistId != null,
            trackCount = dailyRecipe.playlistId?.let { trackCounts[it] } ?: 0,
            pendingDiscoveryCount = discoveryByRecipe[dailyRecipe.id] ?: 0,
        )

        // Classify each playlist into its Home rail. buildState only carries for
        // STASH_MIX (YOUR_MIXES); builtin Daily Discover is excluded from YOUR_MIXES.
        val madeForYou = mutableListOf<HomeMix>()
        val radios = mutableListOf<HomeMix>()
        val moodDecades = mutableListOf<HomeMix>()
        val yourMixes = mutableListOf<HomeMix>()
        for (p in playlists.filter { !it.hideFromHome }) {
            when (mixRail(p)) {
                MixRail.MADE_FOR_YOU -> madeForYou += p.toHomeMix()
                MixRail.RADIOS -> radios += p.toHomeMix()
                MixRail.MOOD_DECADES -> moodDecades += p.toHomeMix()
                MixRail.YOUR_MIXES -> if (p.id !in builtinIds) {
                    val state = when {
                        p.id in buildingMixIds -> MixBuildState.BUILDING
                        p.id in emptyMixIds -> MixBuildState.EMPTY
                        else -> MixBuildState.READY
                    }
                    // A picture the listener chose for it stays its picture, and one with no song yet has no record.
                    yourMixes += p.toHomeMix(state).copy(feels = feels[p.id].takeUnless { p.artUrl == null || PlaylistCoverFiles.isPicked(p.artUrl) }, covers = p.artTileUrls)
                }
                null -> Unit
            }
        }

        // Rails lead with whatever just changed. yourMixes is deliberately left
        // alone: it feeds the hero pager, where a stable position matters more
        // than freshness, and it's a handful of user-authored mixes anyway.
        val recencyById = recency.associate { it.playlistId to it.latestAddedAt }
        HomePlaylistData(
            hero = hero,
            heroBuilding = heroBuilding,
            // Made for you and Mood & decades rotate on the user's schedule (Home
            // layout settings); radios keep freshest-first.
            madeForYou = madeForYou.rotated(
                recencyById, rotationIn.rotation, today(), salt = MixRail.MADE_FOR_YOU.ordinal, rotationIn.unplayed,
            ),
            radios = radios.pinnedThenFreshest(recencyById),
            moodDecades = moodDecades.rotated(
                recencyById, rotationIn.rotation, today(), salt = MixRail.MOOD_DECADES.ordinal, rotationIn.unplayed,
            ),
            yourMixes = yourMixes,
            customMixPlaylistIds = customMixPlaylistIds,
            // Reads the raw `playlists` param, not the !hideFromHome loop
            // source above — pin-rail membership depends only on the stamp.
            yourPlaylists = yourPlaylistsRail(playlists).map { it.toHomeMix() },
        )
    }

    private fun Playlist.toHomeMix(buildState: MixBuildState = MixBuildState.READY) =
        HomeMix(
            id = id, title = name, artUrl = artUrl, source = source, sourceId = sourceId,
            buildState = buildState, trackCount = trackCount, pinnedToHomeAt = pinnedToHomeAt,
        )

    /**
     * Merged Liked Songs card: pref-gated; when on, the count is the
     * de-duped union across the STASH_LIKED + LIKED_SONGS playlists —
     * exactly what Library's Liked tab shows (its distinctBy { id } merge).
     * The type queries are subscribed only while the toggle is on, so the
     * card costs nothing when disabled.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    private val likedCardFlow: Flow<LikedCardState?> =
        homeSectionsPreference.showLikedOnHome.flatMapLatest { shown ->
            if (!shown) {
                flowOf(null)
            } else {
                combine(
                    musicRepository.getPlaylistsByType(com.stash.core.model.PlaylistType.STASH_LIKED),
                    musicRepository.getPlaylistsByType(com.stash.core.model.PlaylistType.LIKED_SONGS),
                ) { stash, external -> stash + external }
                    .flatMapLatest { likedPlaylists ->
                        if (likedPlaylists.isEmpty()) {
                            flowOf(LikedCardState(trackCount = 0))
                        } else {
                            combine(
                                likedPlaylists.map { musicRepository.getShownTracksByPlaylist(it.id) },
                            ) { arrays ->
                                LikedCardState(
                                    trackCount = arrays.flatMap { it }.distinctBy { it.id }.size,
                                )
                            }
                        }
                    }
            }
        }
            // Same rationale as the Liked tab's pipeline (LibraryViewModel):
            // the dedupe over every liked track is pure list work — off Main.
            .flowOn(Dispatchers.Default)

    /**
     * Lossless connect nudge: only visible when the user has not
     * enabled lossless AND has not dismissed the banner. Once dismissed,
     * the DataStore write makes the Flow re-emit null and the banner
     * disappears on its own.
     */
    private val losslessPromptFlow = combine(
        losslessPrefs.enabled,
        losslessPrefs.bannerDismissed,
    ) { enabled, dismissed ->
        if (!enabled && !dismissed) LosslessPromptState else null
    }

    /**
     * "No lossless right now" banner: shown exactly when it is both true and
     * actionable — lossless is ON, the shared path has missed enough
     * consecutive resolves to look dead, the user owns NO lossless source of
     * their own, and they haven't already declined. Every leg re-emits live,
     * so connecting an account or the source recovering retires it on its own.
     *
     * Keyed on [LosslessAvailability.anyUserOwned], deliberately not
     * `anySourceConfigured`: Stash's Tidal relay configured but failing is precisely
     * the outage this banner exists for, and its call to action — connect your own
     * account — is exactly what that user still needs to do.
     */
    private val losslessOfflineFlow = combine(
        losslessSourceHealth.losslessLooksDown,
        losslessAvailability.anyUserOwned,
        losslessPrefs.enabled,
        losslessPrefs.losslessOfflineDismissed,
    ) { down, userOwned, losslessOn, dismissed -> down && !userOwned && losslessOn && !dismissed }

    /**
     * The two lossless banners travel as a pair so [uiState]'s combine
     * stays within the 5-flow typed overload.
     */
    private val losslessBannersFlow = combine(
        losslessPromptFlow,
        losslessOfflineFlow,
    ) { prompt, losslessOffline -> prompt to losslessOffline }

    /**
     * v0.9.35: drives [HomeUiState.metadataBackfillBanner]. Pure-mapped
     * from [MetadataBackfillState.snapshot] so the banner sealed type
     * doesn't have to plumb through the raw DataStore record. Hidden in
     * the steady state (the dominant case post-backfill).
     */
    private val metadataBackfillBannerFlow: Flow<MetadataBackfillBannerState> =
        metadataBackfillState.snapshot.map { metadataBackfillBannerStateFor(it) }

    /** Selected genre chip label ("All" = no filter). Drives the discovery rows. */
    private val genreFilter = MutableStateFlow("All")

    private data class DiscoveryUi(
        val selectedGenre: String,
        val newReleases: List<AlbumSummary>,
        val topAlbums: List<AlbumSummary>,
        val playlists: List<PlaylistSummary>,
        val enabled: Boolean = true,
        // Rides this emission (instead of a 6th uiState combine source):
        // the user-arranged visible Home sections, which also gate the
        // fetches above — a hidden Qobuz section costs zero requests.
        val sections: List<com.stash.core.data.prefs.HomeSection> =
            com.stash.core.data.prefs.DEFAULT_HOME_SECTIONS,
    )

    /**
     * The three Qobuz discovery rows, re-fetched whenever the genre chip
     * changes ([flatMapLatest] cancels the previous fetch). The previous
     * genre's rows STAY on screen while the new fetch runs (the scan keeps
     * the last loaded state) — the rows sit directly under the hero, so
     * clearing them eagerly made the mix rails jump up for the fetch
     * duration on every chip tap. The chip highlight still updates
     * instantly via the loading emission (null rows = keep previous), and
     * the loaded emission replaces wholesale — even when empty — so stale
     * content never survives a completed fetch. Fail-soft as before.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    private val discoveryFlow: Flow<DiscoveryUi> = combine(
        homeDiscoveryPreference.enabled,
        homeSectionsPreference.visibleSections,
    ) { enabled, sections -> enabled to sections }
        .distinctUntilChanged()
        .flatMapLatest { (qobuzEnabled, sections) ->
            // Each Qobuz row fetches only when its section is actually on
            // Home — hiding a section in Settings > Home layout (or the
            // global Qobuz opt-out) costs zero catalog requests.
            val wantReleases = qobuzEnabled && com.stash.core.data.prefs.HomeSection.NEW_RELEASES in sections
            val wantPlaylists = qobuzEnabled && com.stash.core.data.prefs.HomeSection.QOBUZ_PLAYLISTS in sections
            val wantTop = qobuzEnabled && com.stash.core.data.prefs.HomeSection.TOP_ALBUMS in sections
            if (!wantReleases && !wantPlaylists && !wantTop) {
                kotlinx.coroutines.flow.flowOf(
                    DiscoveryUi(
                        "All", emptyList(), emptyList(), emptyList(),
                        enabled = qobuzEnabled, sections = sections,
                    ),
                )
            } else {
                genreFilter
                    .flatMapLatest { label ->
                        flow<Pair<String, DiscoveryUi?>> {
                            val genreId = GenreCatalog.idFor(label)
                            emit(label to null) // loading: re-label, keep previous rows
                            coroutineScope {
                                val newReleases = if (wantReleases) async { homeDiscoveryRepository.newReleases(genreId) } else null
                                val playlists = if (wantPlaylists) async { homeDiscoveryRepository.communityPlaylists(genreId) } else null
                                val topAlbums = if (wantTop) async { homeDiscoveryRepository.topAlbums(genreId) } else null
                                emit(
                                    label to DiscoveryUi(
                                        label,
                                        newReleases?.await() ?: emptyList(),
                                        topAlbums?.await() ?: emptyList(),
                                        playlists?.await() ?: emptyList(),
                                        sections = sections,
                                    ),
                                )
                            }
                        }
                    }
                    .scan(
                        DiscoveryUi("All", emptyList(), emptyList(), emptyList(), sections = sections),
                    ) { prev, (label, loaded) ->
                        loaded ?: prev.copy(selectedGenre = label)
                    }
            }
        }

    /** Select a genre chip; re-derives all three discovery rows. */
    fun onSelectGenre(label: String) { genreFilter.value = label }

    val uiState: StateFlow<HomeUiState> = combine(
        // Grouped so uiState stays within the 5-flow typed combine overload.
        combine(homePlaylistFlow, likedCardFlow, streamingPreference.enabled, homeSectionsPreference.cardOrder) { home, liked, online, cardOrder ->
            Triple(home.copy(cardOrder = cardOrder), liked, online)
        },
        losslessBannersFlow,
        tipJarRepository.state,
        metadataBackfillBannerFlow,
        discoveryFlow,
    ) { (home, likedCard, online), (losslessPrompt, showLosslessOffline), tipJar, metadataBackfillBanner, discovery ->
        HomeUiState(
            // Offline mode plays only downloads, and Daily Discover is all streamed finds: the card says so.
            hero = home.hero?.let { if (online) it else it.copy(offline = true) },
            heroBuilding = home.heroBuilding,
            isLoading = false,
            losslessPrompt = losslessPrompt,
            showLosslessOffline = showLosslessOffline,
            tipJar = tipJar,
            metadataBackfillBanner = metadataBackfillBanner,
            selectedGenre = discovery.selectedGenre,
            qobuzDiscoveryEnabled = discovery.enabled,
            sections = discovery.sections,
            newReleases = discovery.newReleases,
            topAlbums = discovery.topAlbums,
            playlists = discovery.playlists,
            madeForYou = home.madeForYou,
            radios = home.radios,
            moodDecades = home.moodDecades,
            yourMixes = home.yourMixes,
            customMixPlaylistIds = home.customMixPlaylistIds,
            cardOrder = home.cardOrder,
            yourPlaylists = home.yourPlaylists,
            likedCard = likedCard,
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = HomeUiState(),
    )

    /**
     * Hide the "Try lossless audio" Home banner forever. Writes
     * through to DataStore; the prompt Flow re-emits null on the
     * next tick and the banner disappears.
     */
    /** Hide the "No lossless right now" banner forever (user declined the offer). */
    fun dismissLosslessOffline() {
        viewModelScope.launch {
            losslessPrefs.setLosslessOfflineDismissed(true)
        }
    }

    fun dismissLosslessBanner() {
        viewModelScope.launch {
            losslessPrefs.setBannerDismissed(true)
        }
    }

    /**
     * v0.9.35: called by the Home re-tagging banner's `LaunchedEffect`
     * after the 2-second "Done" pulse expires. Flips
     * [MetadataBackfillState] back to IDLE, which causes the snapshot
     * Flow to emit a [MetadataBackfillBannerState.Hidden] mapping and
     * the banner vanishes from the screen.
     */
    fun onMetadataBackfillFinishedAcknowledged() {
        viewModelScope.launch { metadataBackfillState.markFinishedAcknowledged() }
    }

    /**
     * v0.9.13: Queue a Settings deep-link to the Lossless / Audio Quality
     * card. The Settings screen reads + clears this on entry and scrolls
     * the targeted card into view. Called by [LosslessConnectBanner]'s
     * tap handler immediately before navigation, so the read happens
     * after the navigation has actually started.
     */
    fun requestSettingsLosslessFocus() {
        settingsDeepLinkController.request(com.stash.core.data.navigation.SettingsFocus.LOSSLESS)
    }

    /**
     * Play the Discover hero: load the builtin Daily Discover playlist's
     * tracks and start playback from the top. In streaming mode every
     * member is playable; offline, only on-disk tracks are queued (the
     * player's offline gate would skip stream-only rows anyway).
     */
    fun playHero() {
        val heroPlaylistId = uiState.value.hero?.playlistId ?: return
        playMix(heroPlaylistId)
    }

    /** Play any mix playlist from the hero pager (same gate as [playHero]). */
    fun playMix(playlistId: Long) {
        viewModelScope.launch {
            val tracks = musicRepository.getTracksByPlaylist(playlistId).first()
            if (tracks.isEmpty()) return@launch
            // Played from the mix: Now Playing names it, Home's "Your listening" shows it as one card.
            val name = playlistDao.getById(playlistId)?.name.orEmpty()
            playerRepository.setQueue(tracks, startIndex = 0, source = com.stash.core.model.PlaybackSource.Playlist(playlistId, name))
        }
    }

    // ── Stash-mix actions (moved from LibraryViewModel; Library's copies are
    //    removed in Task 8 when the Library mixes shelf goes away) ────────────

    /**
     * Manually re-run the Stash Mix refresh worker for a single recipe (the
     * one whose materialized playlist is [playlistId]). Used by the "Refresh
     * this mix" action on Stash Mix cards.
     *
     * Emits snackbar lifecycle messages via [userMessages]: "Refreshing X…"
     * on enqueue, then "Refreshed X" or "Refresh failed" on the worker's
     * terminal WorkInfo state. If the playlist is tagged `STASH_MIX` but no
     * recipe back-links it (data-integrity bug — menu shouldn't have
     * appeared), logs a warning and surfaces a "not linked to a recipe"
     * message instead of silently no-opping.
     */
    fun refreshMix(playlistId: Long) {
        viewModelScope.launch {
            val recipe = recipeDao.findByPlaylistId(playlistId)
            if (recipe == null) {
                // Data-integrity bug: playlist.type == STASH_MIX but no recipe
                // back-links it. Menu shouldn't have appeared. Log + soft-fail.
                Log.w(TAG, "refreshMix: no recipe back-links playlistId=$playlistId")
                val msg = runCatching {
                    context.getString(R.string.home_msg_cant_refresh_no_recipe)
                }.getOrNull() ?: "Couldn't refresh — this mix isn't linked to a recipe"
                _userMessages.tryEmit(msg)
                return@launch
            }

            val refreshingMsg = runCatching {
                context.getString(R.string.home_msg_refreshing, recipe.name)
            }.getOrNull() ?: "Refreshing ${recipe.name}…"
            _userMessages.tryEmit(refreshingMsg)

            // Build the request ourselves so we can capture its id for exact-
            // match WorkInfo filtering below. enqueueUniqueWork uses the same
            // unique name + REPLACE policy as StashMixRefreshWorker.enqueueOneTime,
            // mirroring lines 154-168 of that worker.
            val request = OneTimeWorkRequestBuilder<StashMixRefreshWorker>()
                .setConstraints(
                    Constraints.Builder()
                        .setRequiredNetworkType(NetworkType.CONNECTED)
                        .build(),
                )
                .setInputData(workDataOf(StashMixRefreshWorker.KEY_RECIPE_ID to recipe.id))
                .build()
            val uniqueName = "${StashMixRefreshWorker.ONE_SHOT_WORK_NAME}_${recipe.id}"
            WorkManager.getInstance(context)
                .enqueueUniqueWork(uniqueName, ExistingWorkPolicy.REPLACE, request)
            // A mix made offline still has its search waiting for a connection: this refresh does it.
            WorkManager.getInstance(context).cancelUniqueWork(StashMixRefreshWorker.laterWorkName(recipe.id))

            // v0.9.20: fire the full discovery pipeline. queueDiscoveryForRecipe
            // inside the mix refresh worker enqueues new Last.fm candidates into
            // discovery_queue PENDING; this trigger processes them right now (subject
            // to user's DownloadNetworkMode pref) instead of waiting up to 24h for
            // the periodic schedule. StashDiscoveryWorker turns them into
            // stream-only tracks and, when it made any, re-links the mix with a
            // materialize-only refresh — nothing downloads, and the user doesn't
            // lift another finger.
            val mode = downloadNetworkPreference.current()
            StashDiscoveryWorker.enqueueOneTime(context, mode)

            // Observe the unique-work Flow; filter to OUR enqueued request's id
            // so historical entries from earlier taps (or earlier sessions)
            // don't fire stale "Refreshed" Toasts.
            WorkManager.getInstance(context)
                .getWorkInfosForUniqueWorkFlow(uniqueName)
                .firstOrNull { infos ->
                    val ours = infos.firstOrNull { it.id == request.id } ?: return@firstOrNull false
                    when (ours.state) {
                        WorkInfo.State.SUCCEEDED -> {
                            val msg = runCatching {
                                context.getString(R.string.home_msg_refreshed, recipe.name)
                            }.getOrNull() ?: "Refreshed ${recipe.name}"
                            _userMessages.tryEmit(msg)
                            true
                        }
                        WorkInfo.State.FAILED, WorkInfo.State.CANCELLED -> {
                            val msg = runCatching {
                                context.getString(R.string.home_msg_refresh_failed)
                            }.getOrNull() ?: "Refresh failed — try again later"
                            _userMessages.tryEmit(msg)
                            true
                        }
                        else -> false
                    }
                }
        }
    }

    /**
     * Delete a user-built Stash Mix: removes the materialized playlist (via
     * the protected-playlist cascade, NOT blacklisting), then deletes the
     * backing recipe row.
     *
     * Order matters: capture the recipe BEFORE the cascade runs, because
     * `deletePlaylistWithCascade` nulls the recipe's `playlist_id` FK
     * (SET_NULL), after which `findByPlaylistId` would no longer resolve it.
     */
    fun deleteCustomMix(playlist: Playlist) {
        viewModelScope.launch {
            val recipe = recipeDao.findByPlaylistId(playlist.id) // capture BEFORE cascade nulls the FK
            musicRepository.deletePlaylistWithCascade(playlist.id, alsoBlacklist = false)
            recipe?.let { recipeDao.deleteCustom(it.id) }
            val msg = runCatching {
                context.getString(R.string.home_msg_deleted, playlist.name)
            }.getOrNull() ?: "Deleted “${playlist.name}”"
            _userMessages.tryEmit(msg)
        }
    }

    /**
     * Home cards carry only a [HomeMix] (id), not the full [Playlist]. Resolve
     * the playlist from the current stream and delegate to [deleteCustomMix].
     * No-ops if it's already gone.
     */
    fun deleteCustomMix(playlistId: Long) {
        viewModelScope.launch {
            val playlist = musicRepository.getAllPlaylists().first()
                .firstOrNull { it.id == playlistId } ?: return@launch
            deleteCustomMix(playlist)
        }
    }

    /**
     * If [playlistId] backs a user (non-builtin) recipe whose last refresh
     * is older than [STALE_MIX_MS], kick a refresh. Fire-and-forget from the
     * mix-card tap so opening a stale custom mix transparently freshens it.
     * No-ops for builtin recipes (those refresh on the periodic schedule)
     * and for playlists with no backing recipe.
     */
    fun refreshMixIfStale(playlistId: Long) {
        viewModelScope.launch {
            val r = recipeDao.findByPlaylistId(playlistId) ?: return@launch
            val stale = (r.lastRefreshedAt ?: 0L) < System.currentTimeMillis() - STALE_MIX_MS
            if (!r.isBuiltin && stale) refreshMix(playlistId)
        }
    }

    /**
     * Resolve the recipe id backing [playlistId] asynchronously, invoking
     * [onResult] with the id (or null if no recipe back-links it). Used by
     * the context-sheet Edit action to build the MixBuilder nav arg, since
     * the playlist→recipe mapping isn't carried synchronously in uiState.
     */
    fun editRecipeId(playlistId: Long, onResult: (Long?) -> Unit) {
        viewModelScope.launch {
            onResult(recipeDao.findByPlaylistId(playlistId)?.id)
        }
    }

    /** Today in the phone's time zone: a rotation flips at local midnight. */
    private fun today(): Long = java.time.LocalDate.now().toEpochDay()

    /**
     * Favorite a mix: it leads its rail and is never rotated out (the Home pin,
     * `pinned_to_home_at`). Unfavoriting drops the pin and leaves it shown.
     */
    fun setFavorite(playlistId: Long, favorite: Boolean) {
        viewModelScope.launch {
            playlistDao.setHomeVisibility(playlistId, hidden = false, pinnedAt = if (favorite) System.currentTimeMillis() else null)
        }
    }

    /** Hide a mix's playlist from the Home rails; it drops its favorite (the pin) too. */
    fun hideFromHome(playlistId: Long) {
        viewModelScope.launch {
            playlistDao.setHomeVisibility(playlistId, hidden = true, pinnedAt = null)
        }
    }

    /**
     * Pin/unpin a playlist on the "Your playlists" rail (Home-side unpin
     * sheet). Goes through the repository — deliberately unlike
     * [hideFromHome]'s DAO-direct write above — because Library's sheet
     * shares the same repository write path (it can't reach the DAO).
     */
    fun setPinnedToHome(playlistId: Long, pinned: Boolean) {
        viewModelScope.launch {
            musicRepository.setPlaylistPinnedToHome(
                playlistId,
                if (pinned) System.currentTimeMillis() else null,
            )
        }
    }

    /** Queue the Liked focus, then the caller performs the Library tab switch. */
    fun requestLibraryLikedFocus() {
        libraryDeepLinkController.request(com.stash.core.data.navigation.LibraryFocus.LIKED)
    }

    companion object {
        private const val TAG = "HomeViewModel"
        /** A custom mix older than this (24h) is refreshed on open. */
        private const val STALE_MIX_MS = 24L * 60 * 60 * 1000

        /** SharedPreferences file backing the one-time streaming disclosure flag. */
        private const val STREAMING_DISCLOSURE_PREFS = "streaming_disclosure"
        /** Boolean flag — true once the user has dismissed the disclosure dialog. */
        private const val STREAMING_DISCLOSURE_SEEN_KEY = "streaming_disclosure_seen"
    }
}
