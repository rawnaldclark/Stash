package com.stash.feature.library

import android.content.Context
import android.content.res.Resources
import androidx.lifecycle.SavedStateHandle
import dagger.hilt.android.qualifiers.ApplicationContext
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import android.net.Uri
import com.stash.core.data.db.dao.DiscoveryQueueDao
import com.stash.core.data.db.dao.DownloadQueueDao
import com.stash.core.data.db.dao.StashMixRecipeDao
import com.stash.core.data.mix.MixBuildState
import com.stash.core.data.mix.mixBuildState
import com.stash.core.data.repository.DownloadRequestResult
import com.stash.core.data.repository.MusicRepository
import com.stash.core.media.BulkPlayAction
import com.stash.core.media.PlayerRepository
import com.stash.core.media.streaming.ConnectivityMonitor
import com.stash.core.model.PlaybackSource
import com.stash.core.model.Playlist
import com.stash.core.model.PlaylistType
import com.stash.core.model.Track
import com.stash.core.ui.util.withSearchFilter
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.flow.shareIn
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import javax.inject.Inject

/**
 * UI state for the Playlist Detail screen.
 *
 * @property playlist              The playlist metadata, or null while loading.
 * @property tracks                The ordered list of tracks belonging to this playlist.
 * @property isLoading             True while the initial data load is in progress.
 * @property currentlyPlayingTrackId The ID of the track currently playing, used
 *                                   to highlight the active row in the list.
 */
data class PlaylistDetailUiState(
    val playlist: Playlist? = null,
    val tracks: List<Track> = emptyList(),
    val isLoading: Boolean = true,
    val currentlyPlayingTrackId: Long? = null,
    val searchQuery: String = "",
    val showSearch: Boolean = false,
    /** The order [tracks] are in ([SortList.PLAYLIST_PAGE]). */
    val sortOrder: SortOrder = SortOrder.PLAYLIST_ORDER,
    /** The playlist itself has no songs: not a search, or Download mode, that hides them all. */
    val noSongs: Boolean = false,
)

/**
 * The page's Download button (#474). [downloaded] of [total] counts the whole playlist, never the
 * search-filtered list, less the songs that won't download unless the user acts (failed, cancelled
 * on its own, match dismissed) and SoundCloud previews, which never do. [followed]: a read-only
 * followed mix, whose button sits in its follow block. [nothingQueued]: none of the playlist's
 * songs is waiting or running ([DownloadQueueDao.observeHasQueuedSongs]), and no tap is still
 * filing them. When [stalled], [total] is [downloaded] plus the songs a tap would really queue
 * ([MusicRepository.countSongsToQueue]).
 */
data class DownloadButtonState(
    val on: Boolean,
    val downloaded: Int,
    val total: Int,
    val followed: Boolean = false,
    val nothingQueued: Boolean = false,
) {
    /** On, and every song is on the phone. */
    val complete: Boolean get() = on && downloaded == total

    /**
     * On, songs missing, and none of them on its way: Clear queue stopped them, say. "Downloading"
     * would claim work that isn't happening, so the button offers the missing songs instead, and a
     * tap queues them with Download staying on (turning it off is a button of its own then). Only
     * songs a tap would queue count; with none, the playlist reads Downloaded.
     */
    val stalled: Boolean get() = on && !complete && nothingQueued

    fun label(resources: Resources): String = when {
        !on -> resources.getString(R.string.library_download)
        complete -> resources.getString(R.string.playlist_download_downloaded)
        stalled -> resources.getString(R.string.playlist_download_more, total - downloaded)
        else -> resources.getString(R.string.playlist_downloading_progress, downloaded, total)
    }
}

/**
 * ViewModel for the Playlist Detail screen.
 *
 * Loads the playlist metadata via a one-shot suspend call and its tracks
 * reactively from [MusicRepository]. Combines both with the current player
 * state from [PlayerRepository] to highlight the active track row.
 *
 * The `playlistId` is extracted from the navigation [SavedStateHandle].
 */
@OptIn(FlowPreview::class, ExperimentalCoroutinesApi::class)
@HiltViewModel
class PlaylistDetailViewModel @Inject constructor(
    savedStateHandle: SavedStateHandle,
    @param:ApplicationContext private val context: Context,
    private val musicRepository: MusicRepository,
    private val playerRepository: PlayerRepository,
    private val playlistImageHelper: PlaylistImageHelper,
    private val streamingPreference: com.stash.core.data.prefs.StreamingPreference,
    private val connectivityMonitor: ConnectivityMonitor,
    private val recipeDao: StashMixRecipeDao,
    private val discoveryQueueDao: DiscoveryQueueDao,
    private val sharedMixRepository: com.stash.core.data.share.SharedMixRepository,
    private val downloadQueueDao: DownloadQueueDao,
    private val orderDao: com.stash.core.data.db.dao.PlaylistOrderDao,
    /** Start radio from a song's menu (null in tests that don't need it). */
    private val radioStarter: com.stash.core.media.RadioStarter? = null,
    /** "Play my own files first" (null in tests that don't need it). */
    private val ownFiles: com.stash.core.data.library.OwnFiles? = null,
    /** Where each playlist's sort is saved (null in tests that don't need it: the playlist's own order, never saved). */
    private val libraryPreferencesStore: LibraryPreferencesStore? = null,
) : ViewModel() {

    /** The playlist ID extracted from the navigation route arguments. */
    private val playlistId: Long = checkNotNull(savedStateHandle.get<Long>("playlistId")) {
        "playlistId is required but was not found in SavedStateHandle"
    }

    /** Home's "Share mix" opens this screen with the share sheet already up. */
    val openShare: Boolean = savedStateHandle.get<Boolean>("openShare") ?: false

    private val _searchQuery = MutableStateFlow("")
    private val _showSearch = MutableStateFlow(false)

    private val _tappedTrackId = MutableStateFlow<Long?>(null)
    val tappedTrackId: StateFlow<Long?> = _tappedTrackId.asStateFlow()

    private val _bulkPlayInFlight = MutableStateFlow<BulkPlayAction?>(null)
    val bulkPlayInFlight: StateFlow<BulkPlayAction?> = _bulkPlayInFlight.asStateFlow()

    private val _editingOrder = MutableStateFlow(false)

    /** Edit order: rows show drag handles, taps don't play. */
    val editingOrder: StateFlow<Boolean> = _editingOrder.asStateFlow()

    /** The playlist is in the listener's own order (so its Use … order button shows). */
    val customOrder: StateFlow<Boolean> = orderDao.observeIsCustom(playlistId)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), false)

    /**
     * The page's sort; null until the saved one is read, so the songs are never shown in one order and then jump to
     * another. A pick made before the read lands wins over it.
     */
    private val _sortOrder = MutableStateFlow(
        if (libraryPreferencesStore == null) SortOrder.PLAYLIST_ORDER else null,
    )

    /** Show, and play, this playlist's songs by [order]. Its own order stays as it is, to come back to. */
    fun setSortOrder(order: SortOrder) {
        _sortOrder.value = order
        val store = libraryPreferencesStore ?: return
        val sourceId = _playlist.value?.sourceId ?: return
        viewModelScope.launch { store.setPlaylistSort(sourceId, order) }
    }

    /** The sort saved for [playlist]; its own order when none is, or the file can't be read. A saved album has only that one. */
    private suspend fun savedSort(playlist: Playlist?): SortOrder {
        if (playlist == null || com.stash.core.data.album.SavedAlbums.isSavedAlbum(playlist)) return SortOrder.PLAYLIST_ORDER
        val saved = try {
            libraryPreferencesStore?.getPlaylistSort(playlist.sourceId)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        }
        return SortList.PLAYLIST_PAGE.resolve(saved)
    }

    /**
     * Edit order starts on the whole list, in the playlist's own order, which is what it changes: the search closes, and a
     * sort goes.
     */
    fun startEditOrder() {
        if (_sortOrder.value != SortOrder.PLAYLIST_ORDER) setSortOrder(SortOrder.PLAYLIST_ORDER)
        _searchQuery.value = ""
        _showSearch.value = false
        _editingOrder.value = true
    }

    fun stopEditOrder() { _editingOrder.value = false }

    /**
     * [trackId] dropped between [afterTrackId] (above it now) and [beforeTrackId] (below it). Each drop is saved
     * as it lands; Done only leaves editing.
     */
    fun moveTrack(trackId: Long, beforeTrackId: Long?, afterTrackId: Long?) {
        viewModelScope.launch {
            val moved = runCatching { orderDao.move(playlistId, trackId, beforeTrackId, afterTrackId) }
                .onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }
            when {
                moved.isFailure -> _userMessages.tryEmit(context.getString(R.string.playlist_err_reorder))
                moved.getOrNull() == false -> _userMessages.tryEmit(context.getString(R.string.playlist_err_song_missing))
            }
        }
    }

    /** Back to the service's order: the listener's order is forgotten. */
    fun resetOrder() {
        viewModelScope.launch { orderDao.reset(playlistId) }
    }

    fun onSearchQueryChanged(query: String) { _searchQuery.value = query }
    fun clearSearch() { _searchQuery.value = "" }
    fun toggleSearch() {
        _showSearch.value = !_showSearch.value
        if (!_showSearch.value) _searchQuery.value = ""
    }

    /** Holds the one-shot playlist metadata fetched in [init]. */
    private val _playlist = MutableStateFlow<Playlist?>(null)

    /**
     * This playlist's tracks, observed ONCE and shared by [downloadButton], [uiState] and
     * [buildState]. Each used to subscribe on its own: three Room observers, and three full
     * entity-to-Track conversions of a 5K-song Liked playlist on every `tracks` write (each
     * finished download while it downloads). Each song once ([MusicRepository.getSongsByPlaylist]):
     * a saved album's copy of a song already on the phone is the song, so its Download button
     * reaches "every song" instead of waiting on the song's own row forever.
     */
    private val playlistTracks = musicRepository.getSongsByPlaylist(playlistId)
        .shareIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), replay = 1)

    /**
     * The songs here that play from the listener's own files ("Play my own files first"): on the phone, though Stash
     * downloaded none of them. Empty while the switch is off. Matched off the main thread: a playlist can be long.
     */
    private val playsFromOwnFile: Flow<Set<Long>> = ownFiles?.let { own ->
        combine(playlistTracks, own.index) { tracks, index ->
            if (index.isEmpty) emptySet<Long>() else tracks.filter { index.standInFor(it) != null }.mapTo(HashSet()) { it.id }
        }.flowOn(Dispatchers.Default).distinctUntilChanged()
    } ?: flowOf(emptySet())

    /** Non-null when this playlist is a followed mix (spec §6). */
    data class FollowUi(val readOnly: Boolean, val sharedBy: String?)

    val follow: StateFlow<FollowUi?> = sharedMixRepository.observe(playlistId).map { row ->
        row?.takeIf { it.role == com.stash.core.data.db.entity.SharedMixEntity.ROLE_FOLLOWER }?.let {
            // A REMOVED follow (owner stopped sharing) is an ordinary editable playlist.
            FollowUi(readOnly = it.status == com.stash.core.data.db.entity.SharedMixEntity.STATUS_ACTIVE, sharedBy = it.sharedBy)
        }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    /**
     * Taps turning Download on that are still filing their rows. The switch lands first and the rows
     * up to a second later (a query per song), and meanwhile the button would read stalled, with
     * "Turn off" beside it, a tap away. So it reads as queued until the rows show in the queue.
     */
    private val queueingTaps = MutableStateFlow(0)

    /**
     * The page's Download button (#474); null = this page has none. Imported mixes and playlists,
     * the user's own included, get one. Stash Mixes, Your Downloads and Liked Songs don't. A
     * read-only followed mix gets it in its follow block, where it is "Download this mix" (its
     * sync_enabled). Elsewhere on = kept on the phone, or, in Download mode, already downloading
     * through the Sync tab. The button follows the playlist row (see init), so a tap needs no local
     * copy. Reads the raw follow row, not [follow]: that one can land a frame later, and the button
     * would flash in the wrong place. A song that won't download unless the user acts (failed,
     * cancelled on its own, match dismissed; [DownloadQueueDao.observeGivenUpTrackIds]) is left out
     * of the count, so the button never sits at "Downloading 11 of 12" forever. So is a SoundCloud
     * preview. A song Clear queue cancelled still counts: it isn't on the phone. With none of the
     * songs queued the button says "Download N more", N counted by the tap's own rule, and a tap
     * queues them ([DownloadButtonState.stalled]).
     */
    val downloadButton: StateFlow<DownloadButtonState?> = combine(
        combine(_playlist, streamingPreference.enabled, sharedMixRepository.observe(playlistId), ::Triple),
        combine(playlistTracks, playsFromOwnFile, ::Pair),
        downloadQueueDao.observeGivenUpTrackIds(playlistId),
        downloadQueueDao.observeHasQueuedSongs(playlistId),
        queueingTaps,
    ) { (playlist, streamOnly, shared), (tracks, own), givenUpIds, queued, queueing ->
        val followed = shared?.role == com.stash.core.data.db.entity.SharedMixEntity.ROLE_FOLLOWER &&
            shared.status == com.stash.core.data.db.entity.SharedMixEntity.STATUS_ACTIVE
        val on = when {
            playlist == null -> null
            followed -> playlist.syncEnabled
            playlist.type in DOWNLOAD_BUTTON_TYPES -> playlist.keepOffline || (!streamOnly && playlist.syncEnabled)
            else -> null
        }
        // A downloaded song always counts, even if a stale emission still lists it as given up.
        val givenUp = givenUpIds.toSet()
        on?.let {
            // A song that plays from the listener's own file is on the phone: no Download fetches it.
            val onPhone = tracks.filter { t -> t.isDownloaded || t.id in own }.mapTo(HashSet()) { t -> t.id }
            DownloadButtonState(
                on = it,
                downloaded = tracks.count { t -> t.id in onPhone },
                total = tracks.count { t -> t.id in onPhone || (t.id !in givenUp && !t.soundCloudPreview) },
                followed = followed,
                nothingQueued = !queued && queueing == 0,
            )
        }
    }.distinctUntilChanged().mapLatest { state ->
        // Stalled, the button offers what a tap would really queue: not a song whose copy on the
        // phone a tap links instead, say. Nothing to queue reads Downloaded, not an offer.
        if (state?.stalled == true) state.copy(total = state.downloaded + songsATapQueues(state)) else state
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    /** [MusicRepository.countSongsToQueue]; a failed read falls back to every missing song. */
    private suspend fun songsATapQueues(state: DownloadButtonState): Int = try {
        musicRepository.countSongsToQueue(playlistId)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        android.util.Log.w("PlaylistDetailVM", "counting the songs to download failed", e)
        state.total - state.downloaded
    }

    /**
     * A tap on the Download button. Off → on queues what's missing; on → off cancels the songs
     * still waiting and keeps the downloaded ones (owner's rule). A short message says which.
     * Stalled ("Download N more": on, nothing queued) queues the missing songs and stays on. Off
     * there would have been the only way to get them back (off, then on), and in Download mode off
     * also switches the playlist's sync off. A followed mix's Download queues them the same way;
     * on a playlist, a synced one stays synced and is kept on the phone too, so they download now.
     */
    fun toggleDownload() {
        val button = downloadButton.value ?: return
        setDownload(on = !button.on || button.stalled, button)
    }

    /** "Turn off", the stalled button's own way out: on → off, as a tap does while songs download. */
    fun turnDownloadOff() {
        val button = downloadButton.value?.takeIf { it.on } ?: return
        setDownload(on = false, button)
    }

    /** The message says what the tap really queued, never what the button promised. */
    private fun setDownload(on: Boolean, button: DownloadButtonState) {
        viewModelScope.launch {
            if (on) queueingTaps.update { it + 1 }
            try {
                var queued = 0
                val changed = followAction("change download for") {
                    queued = if (button.followed) sharedMixRepository.setDownload(playlistId, on)
                    else musicRepository.setPlaylistDownload(playlistId, on)
                }
                _userMessages.tryEmit(
                    when {
                        !changed -> context.getString(R.string.playlist_err_change_download)
                        !on -> context.getString(R.string.playlist_download_stopped)
                        queued > 0 -> context.resources.getQuantityString(R.plurals.playlist_downloading_count, queued, queued)
                        button.downloaded >= button.total -> context.getString(R.string.playlist_download_all_on_phone)
                        else -> context.getString(R.string.playlist_download_nothing_more)
                    },
                )
                if (on && queued > 0) {
                    withTimeoutOrNull(QUEUED_SHOWS_MS) { downloadQueueDao.observeHasQueuedSongs(playlistId).firstOrNull { it } }
                }
            } finally {
                if (on) queueingTaps.update { it - 1 }
            }
        }
    }

    /** [onDone] runs only once the follow is really gone. */
    fun unfollow(onDone: () -> Unit) = viewModelScope.launch {
        if (followAction("unfollow") { sharedMixRepository.unfollow(playlistId) }) onDone()
        else _userMessages.tryEmit(context.getString(R.string.playlist_err_unfollow))
    }

    /** A failed DB/IO call becomes false (and a log line), never a crash. */
    private suspend fun followAction(action: String, block: suspend () -> Unit): Boolean = try {
        block(); true
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        android.util.Log.w("PlaylistDetailVM", "$action $playlistId failed", e)
        false
    }

    /** The page's sort, with what Recently added reads: together, so the list never shows that order without the dates. */
    private class PageSort(val order: SortOrder, val added: List<com.stash.core.data.db.dao.PlaylistSongAdded> = emptyList())

    /** The songs the page lists, in [order]. [none]: the playlist has no songs at all. */
    private class PageSongs(val tracks: List<Track>, val order: SortOrder, val none: Boolean)

    /** Where a big playlist is sorted: off the main thread, since every finished download sorts it again. Tests set their own. */
    @androidx.annotation.VisibleForTesting
    internal var sortDispatcher: kotlinx.coroutines.CoroutineDispatcher = kotlinx.coroutines.Dispatchers.Default

    private val pageSort = _sortOrder.filterNotNull().flatMapLatest { order ->
        if (order == SortOrder.RECENT) orderDao.observeWhenAdded(playlistId).distinctUntilChanged().map { PageSort(order, it) }
        else flowOf(PageSort(order))
    }

    /** Sorted here, upstream of the player state: a player event doesn't sort again. */
    private val pageSongs = combine(
        // Download mode lists only what it plays: the downloaded songs (as getShownTracksByPlaylist),
        // from the one shared tracks query.
        combine(playlistTracks, streamingPreference.enabled, playsFromOwnFile) { tracks, streamOnly, own ->
            if (streamOnly) tracks else tracks.filter { it.isDownloaded || it.id in own }
        }.withSearchFilter(_searchQuery),
        pageSort,
        playlistTracks.map { it.isEmpty() }.distinctUntilChanged(),
        ::Triple,
    ).mapLatest { (tracks, sort, none) ->
        val sorted = if (sort.order == SortOrder.PLAYLIST_ORDER) tracks else withContext(sortDispatcher) {
            sortPlaylistPage(tracks, sort.order, sort.added, _playlist.value?.type ?: PlaylistType.CUSTOM)
        }
        PageSongs(sorted, sort.order, none)
    }

    /**
     * Combined UI state that reacts to:
     * 1. Playlist metadata (one-shot load into [_playlist])
     * 2. Track list changes (reactive Flow from [MusicRepository]), in the page's sort ([pageSongs])
     * 3. Player state changes (to highlight the currently-playing track)
     *
     * Uses [SharingStarted.WhileSubscribed] with a 5-second stop timeout to keep
     * the flow alive across configuration changes without leaking resources.
     */
    val uiState: StateFlow<PlaylistDetailUiState> = combine(
        _playlist,
        pageSongs,
        playerRepository.shownState,
        _searchQuery,
        _showSearch,
    ) { playlist, songs, playerState, query, showSearch ->
        PlaylistDetailUiState(
            playlist = playlist,
            tracks = songs.tracks,
            sortOrder = songs.order,
            noSongs = songs.none,
            isLoading = playlist == null,
            currentlyPlayingTrackId = playerState.currentTrack?.id,
            searchQuery = query,
            showSearch = showSearch,
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = PlaylistDetailUiState(),
    )

    /**
     * Build state for THIS playlist if it's a custom Stash Mix — drives the
     * "Building your mix…" / "Couldn't find tracks" states while a freshly
     * created mix populates. READY for non-mix playlists and built-ins.
     */
    val buildState: StateFlow<MixBuildState> = combine(
        recipeDao.observeAll(),
        discoveryQueueDao.observeNonFailedCountsByRecipe(),
        playlistTracks,
    ) { recipes, counts, tracks ->
        val recipe = recipes.firstOrNull { it.playlistId == playlistId }
            ?: return@combine MixBuildState.READY
        val count = counts.firstOrNull { it.recipeId == recipe.id }?.count ?: 0
        mixBuildState(recipe, trackCount = tracks.size, nonFailedDiscoveryCount = count)
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = MixBuildState.READY,
    )

    init {
        loadPlaylistMetadata()
        // The page follows the row: a followed mix renamed by its owner's update, the Download button.
        viewModelScope.launch {
            musicRepository.observePlaylist(playlistId).collect { live ->
                if (live != null) {
                    _playlist.value = _playlist.value?.copy(
                        name = live.name,
                        syncEnabled = live.syncEnabled,
                        keepOffline = live.keepOffline,
                        // A cover taken from, or removed by, the web account while the page is open.
                        artUrl = live.artUrl,
                        artTileUrls = live.artTileUrls,
                    )
                }
            }
        }
    }

    // ── Data loading ────────────────────────────────────────────────────

    /**
     * Loads the playlist metadata (name, art, source, etc.) once.
     * The tracks are loaded reactively via the Flow in [uiState],
     * so only the metadata needs a one-shot fetch.
     */
    private fun loadPlaylistMetadata() {
        viewModelScope.launch {
            val playlist = musicRepository.getPlaylistWithTracks(playlistId)
            _playlist.value = playlist
            _sortOrder.compareAndSet(null, savedSort(playlist))
        }
    }

    // ── Playback actions ────────────────────────────────────────────────

    /**
     * Sets the playback queue to this playlist and begins playback from the
     * track matching [trackId]. Keyed by id rather than position so the
     * caller never depends on the queue and the list being the same shape.
     */
    fun playTrack(trackId: Long) {
        // ── Stream-only tap guard ──
        // A track with no local audio needs a live connection; without one the
        // player would fail it silently, so bail out early with a Snackbar so
        // the user knows *why* nothing happened. Downloaded tracks always play.
        // (In Download mode such a track isn't listed, and the player refuses it.)
        viewModelScope.launch {
            val tapped = uiState.value.tracks.firstOrNull { it.id == trackId }
            if (tapped != null && tapped.isStreamable && !tapped.isDownloaded && ownFiles?.standInFor(tapped) == null) {
                if (!connectivityMonitor.isConnected()) {
                    _userMessages.tryEmit(context.getString(SONG_NEEDS_CONNECTION))
                    return@launch
                }
            }

            _tappedTrackId.value = trackId
            try {
                val playable = playableTracks()
                if (playable.isEmpty()) return@launch
                val index = playable.indexOfFirst { it.id == trackId }.coerceAtLeast(0)
                playerRepository.setQueue(playable, index, playingFrom())
            } finally {
                _tappedTrackId.value = null
            }
        }
    }

    /**
     * The tracks to enqueue: the list shown. In Stream only a track that is not
     * downloaded resolves when it is reached (a `stash-resolve://` placeholder inside
     * [PlayerRepository.setQueue]); in Download mode the list holds downloads only.
     */
    private suspend fun playableTracks(): List<Track> = uiState.value.tracks

    /**
     * What a queue started here plays from, as Now Playing names it and as Home's "Your listening" shows it (one
     * card for it): this playlist (a mix too) by its id, or, for a saved album (Library › Albums), that album,
     * by the artist its page header names, as its Library card plays it ([LibraryViewModel.playAlbum]).
     */
    private fun playingFrom(): PlaybackSource {
        val playlist = _playlist.value
        val name = playlist?.name.orEmpty()
        if (playlist != null && com.stash.core.data.album.SavedAlbums.isSavedAlbum(playlist)) {
            val artist = com.stash.core.data.album.SavedAlbums.leadArtist(uiState.value.tracks.map { it.artist })
            return PlaybackSource.Album(name, artist, PlaybackSource.savedAlbumId(playlistId))
        }
        return PlaybackSource.Playlist(playlistId, name)
    }

    /** Shuffles the whole playlist and begins playback. */
    fun shuffleAll() {
        viewModelScope.launch {
            val playable = playableTracks()
            if (playable.isEmpty()) return@launch
            val shuffled = playable.shuffled()
            _tappedTrackId.value = shuffled[0].id
            _bulkPlayInFlight.value = BulkPlayAction.SHUFFLE_ALL
            try {
                playerRepository.setQueue(shuffled, 0, playingFrom())
            } finally {
                _tappedTrackId.value = null
                _bulkPlayInFlight.compareAndSet(BulkPlayAction.SHUFFLE_ALL, null)
            }
        }
    }

    /**
     * Plays the playlist in order starting at the first track. Streaming-mode
     * aware — same filter as [shuffleAll].
     */
    fun playAll() {
        viewModelScope.launch {
            val playable = playableTracks()
            if (playable.isEmpty()) return@launch
            _tappedTrackId.value = playable[0].id
            _bulkPlayInFlight.value = BulkPlayAction.PLAY_ALL
            try {
                playerRepository.setQueue(playable, 0, playingFrom())
            } finally {
                _tappedTrackId.value = null
                _bulkPlayInFlight.compareAndSet(BulkPlayAction.PLAY_ALL, null)
            }
        }
    }

    /**
     * Inserts [track] immediately after the currently-playing track in
     * the playback queue.
     */
    fun playNext(track: Track) {
        viewModelScope.launch {
            playerRepository.addNext(track)
        }
    }

    /** Start radio on a song's menu: a song radio seeded from [track], as every other song menu starts. */
    fun startRadio(track: Track) {
        val starter = radioStarter ?: return
        viewModelScope.launch { starter.fromSong(track)?.let { _userMessages.tryEmit(it) } }
    }

    /**
     * Appends [track] to the end of the current playback queue.
     */
    fun addToQueue(track: Track) {
        viewModelScope.launch {
            playerRepository.addToQueue(track)
        }
    }

    /**
     * Delete a track using the protected-playlist cascade against the
     * currently-open playlist. If the track is also in Liked Songs or an
     * in-app custom playlist (other than this one), only the membership
     * in THIS playlist is removed — the file stays so the other lists
     * still play. If [alsoBlacklist] is set, destroyed tracks are also
     * marked never-download-again.
     *
     * The returned cascade summary is emitted on [userMessages] as a
     * human-readable string so the detail screen can show a Snackbar.
     */
    /**
     * Queue [trackId] for download. Inserts a row into `download_queue`
     * and kicks the discovery worker — see [MusicRepository.queueDownload].
     */
    fun queueDownload(trackId: Long) {
        viewModelScope.launch {
            _userMessages.tryEmit(
                context.getString(
                    when (musicRepository.requestDownload(trackId)) {
                        DownloadRequestResult.QUEUED -> R.string.library_queued_for_download
                        DownloadRequestResult.ALREADY_ON_PHONE -> R.string.library_already_on_phone
                        DownloadRequestResult.NOT_QUEUED -> R.string.playlist_err_queue_download
                    },
                ),
            )
        }
    }

    /**
     * Delete the on-disk file but keep the streamable row. ExoPlayer's
     * open FD keeps any currently-playing audio alive until track end.
     */
    fun removeDownload(trackId: Long) {
        viewModelScope.launch {
            musicRepository.removeDownload(trackId)
            _userMessages.tryEmit(context.getString(R.string.library_download_removed))
        }
    }

    fun deleteTrackFromPlaylist(track: Track, alsoBlacklist: Boolean) {
        viewModelScope.launch {
            val isDownloadsMix = uiState.value.playlist?.type == PlaylistType.DOWNLOADS_MIX
            val summary = musicRepository.removeTrackFromPlaylistAndMaybeDelete(
                trackId = track.id,
                fromPlaylistId = playlistId,
                alsoBlacklist = alsoBlacklist,
            )
            val msg = if (isDownloadsMix) {
                downloadsDeletedMessage(
                    deleted = summary.deleted,
                    kept = summary.keptProtected + summary.keptElsewhere,
                    resources = context.resources,
                )
            } else {
                context.getString(
                    when {
                        summary.keptProtected > 0 -> R.string.playlist_removed_kept_protected_single
                        summary.keptElsewhere > 0 -> R.string.playlist_removed_kept_elsewhere_single
                        summary.blacklisted > 0 -> R.string.playlist_deleted_and_blocked_single
                        summary.deleted > 0 -> R.string.playlist_deleted_from_device_single
                        else -> R.string.playlist_removed_single
                    },
                )
            }
            _userMessages.tryEmit(msg)
        }
    }

    // ── Batch (multi-select) actions ─────────────────────────────────────
    // Each wraps the existing single-track path for the multi-select toolbar.
    // Queue uses the batch addToQueue(List) overload (single call); Play Next
    // loops addNext; download/remove/save/delete loop the per-id repo calls.
    //
    // Looped batches isolate per-item failures (one bad item must not abort
    // the rest) and emit a SINGLE roll-up Snackbar mirroring the single-track
    // wording. CancellationException is always re-thrown so structured-
    // concurrency cancellation still propagates (project rule).

    /**
     * Insert each of [tracks] after the currently-playing track, in order.
     * Silent — the single-track [playNext] emits no message, so neither does
     * the batch (the toolbar dismissing is feedback enough).
     */
    fun playSelectedNext(tracks: List<Track>) {
        viewModelScope.launch {
            tracks.forEach {
                runCatching { playerRepository.addNext(it) }
                    .onFailure { e -> if (e is CancellationException) throw e }
            }
        }
    }

    /**
     * Append [tracks] to the queue via the batch overload (single call).
     * Silent — the single-track [addToQueue] emits no message.
     */
    fun addSelectedToQueue(tracks: List<Track>) {
        viewModelScope.launch {
            playerRepository.addToQueue(tracks)
        }
    }

    /** Queue each of [trackIds] for download. Emits one roll-up Snackbar. */
    fun downloadSelected(trackIds: List<Long>) {
        viewModelScope.launch {
            var succeeded = 0
            trackIds.forEach { id ->
                runCatching { musicRepository.queueDownload(id) }
                    .onSuccess { queued -> if (queued) succeeded++ }
                    .onFailure { e -> if (e is CancellationException) throw e }
            }
            if (succeeded > 0) {
                _userMessages.tryEmit(context.resources.getQuantityString(R.plurals.library_queued_songs_for_download, succeeded, succeeded))
            }
        }
    }

    /**
     * Remove the on-disk file for each of [trackIds], keeping streamable rows.
     * Emits one roll-up Snackbar.
     */
    fun removeDownloadsForSelected(trackIds: List<Long>) {
        viewModelScope.launch {
            var succeeded = 0
            trackIds.forEach { id ->
                runCatching { musicRepository.removeDownload(id) }
                    .onSuccess { succeeded++ }
                    .onFailure { e -> if (e is CancellationException) throw e }
            }
            if (succeeded > 0) {
                _userMessages.tryEmit(context.resources.getQuantityString(R.plurals.library_removed_downloads_for_songs, succeeded, succeeded))
            }
        }
    }

    /** Add each of [trackIds] to the playlist identified by [playlistId]. */
    fun saveSelectedToPlaylist(trackIds: List<Long>, playlistId: Long) {
        viewModelScope.launch {
            musicRepository.addTracksToPlaylist(trackIds, playlistId)
        }
    }

    /**
     * Delete each of [tracks] from this playlist via the protected-playlist
     * cascade. If [alsoBlacklist] is set, destroyed tracks are marked
     * never-download-again.
     *
     * Aggregates each track's [MusicRepository.CascadeRemovalSummary] into one
     * roll-up Snackbar, mirroring the single-track [deleteTrackFromPlaylist]
     * wording (including the DOWNLOADS_MIX special-case). Per-item failures are
     * isolated so one bad track doesn't abort the rest.
     */
    fun deleteSelected(tracks: List<Track>, alsoBlacklist: Boolean) {
        viewModelScope.launch {
            val isDownloadsMix = uiState.value.playlist?.type == PlaylistType.DOWNLOADS_MIX
            var removed = 0
            var deleted = 0
            var keptProtected = 0
            var keptElsewhere = 0
            var blacklisted = 0
            tracks.forEach { track ->
                runCatching {
                    musicRepository.removeTrackFromPlaylistAndMaybeDelete(
                        trackId = track.id,
                        fromPlaylistId = playlistId,
                        alsoBlacklist = alsoBlacklist,
                    )
                }.onSuccess { summary ->
                    removed++
                    deleted += summary.deleted
                    keptProtected += summary.keptProtected
                    keptElsewhere += summary.keptElsewhere
                    blacklisted += summary.blacklisted
                }.onFailure { e -> if (e is CancellationException) throw e }
            }
            if (removed == 0) return@launch
            if (isDownloadsMix) {
                _userMessages.tryEmit(downloadsDeletedMessage(deleted, kept = keptProtected + keptElsewhere, context.resources))
                return@launch
            }
            val msgRes = when {
                keptProtected > 0 -> R.plurals.playlist_removed_kept_protected_count
                keptElsewhere > 0 -> R.plurals.playlist_removed_kept_elsewhere_count
                blacklisted > 0 -> R.plurals.playlist_removed_blocked_count
                deleted > 0 -> R.plurals.playlist_deleted_from_device_count
                else -> R.plurals.playlist_removed_count
            }
            _userMessages.tryEmit(context.resources.getQuantityString(msgRes, removed, removed))
        }
    }

    private val _userMessages = kotlinx.coroutines.flow.MutableSharedFlow<String>(
        extraBufferCapacity = 1,
        onBufferOverflow = kotlinx.coroutines.channels.BufferOverflow.DROP_OLDEST,
    )
    /** Snackbar-targeted messages (delete confirmation, errors). */
    val userMessages: kotlinx.coroutines.flow.SharedFlow<String> =
        _userMessages.asSharedFlow()

    // The one-time "stopped sharing" notice (spec §6), driven by the live row so it also fires when the
    // follow flips to REMOVED while this screen is open or restored from the back stack. It fires on each
    // rise of notice_pending (distinctUntilChanged drops Room's same-value re-emits); collect is sequential,
    // so a consume in flight is never re-entered, and consumeRemovedNotice clears the flag (null once cleared).
    // Each consume waits for the Snackbar's collector: the flow has no replay, so an emit before it
    // subscribes would be lost after the flag was already cleared. This init sits after [_userMessages].
    init {
        viewModelScope.launch {
            sharedMixRepository.observe(playlistId)
                .map { it?.noticePending == true }
                .distinctUntilChanged()
                .filter { it }
                .collect {
                    _userMessages.subscriptionCount.first { it > 0 }
                    followAction("read the stopped-sharing notice for") {
                        sharedMixRepository.consumeRemovedNotice(playlistId)?.let { _userMessages.tryEmit(it) }
                    }
                }
        }
    }

    /** User-created playlists for the Save to Playlist picker. */
    val userPlaylists = musicRepository.getPickablePlaylists()

    /** Save a track to an existing playlist. */
    fun saveTrackToPlaylist(trackId: Long, playlistId: Long) {
        viewModelScope.launch {
            musicRepository.addTrackToPlaylist(trackId, playlistId)
        }
    }

    /** Create a new playlist and immediately add the track to it. */
    fun createPlaylistAndAddTrack(name: String, trackId: Long) {
        viewModelScope.launch {
            val playlistId = musicRepository.createPlaylist(name)
            musicRepository.addTrackToPlaylist(trackId, playlistId)
        }
    }

    /** Create a new playlist and add the whole batch of [trackIds] to it. */
    fun createPlaylistAndAddTracks(name: String, trackIds: List<Long>) {
        viewModelScope.launch {
            musicRepository.createPlaylistWithTracks(name, trackIds)
        }
    }

    // ── Playlist name ──────────────────────────────────────────────────

    /** Give this playlist a new name. The header follows the row (see init), so it changes once it is saved. */
    fun renamePlaylist(name: String) {
        viewModelScope.launch {
            var renamed = false
            followAction("rename") { renamed = musicRepository.renamePlaylist(playlistId, name) }
            if (!renamed) _userMessages.tryEmit(context.getString(R.string.playlist_err_rename))
        }
    }

    // ── Playlist cover image ───────────────────────────────────────────

    /**
     * Save a user-picked image as the playlist's cover art.
     *
     * After persisting to the DB, also re-emits [_playlist] with the new
     * [artUrl]. The playlist metadata is loaded once via a suspend call
     * (see [loadPlaylistMetadata]) and is not backed by a reactive Flow,
     * so the detail screen would otherwise keep showing the stale artUrl
     * until the user navigates away and back.
     */
    fun setPlaylistImage(playlistId: Long, imageUri: Uri) {
        viewModelScope.launch {
            val artUrl = playlistImageHelper.savePlaylistCoverImage(playlistId, imageUri)
            if (artUrl != null) {
                musicRepository.updatePlaylistArtUrl(playlistId, artUrl)
                _playlist.value = _playlist.value?.copy(artUrl = artUrl)
            }
        }
    }

    /** Remove the custom cover image, reverting to the default placeholder. */
    fun removePlaylistImage(playlistId: Long) {
        viewModelScope.launch {
            musicRepository.updatePlaylistArtUrl(playlistId, null) // deletes the picture file the cover named
            _playlist.value = _playlist.value?.copy(artUrl = null)
        }
    }

    private companion object {
        /** Playlist types whose page has a Download button (#474). */
        val DOWNLOAD_BUTTON_TYPES = setOf(PlaylistType.DAILY_MIX, PlaylistType.CUSTOM)

        /** How long a tap waits for its rows to show in the queue before the button may read stalled again. */
        const val QUEUED_SHOWS_MS = 2_000L
    }
}
