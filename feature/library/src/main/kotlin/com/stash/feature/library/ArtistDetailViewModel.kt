package com.stash.feature.library

import android.content.Context
import androidx.lifecycle.SavedStateHandle
import dagger.hilt.android.qualifiers.ApplicationContext
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.stash.core.common.primaryArtist
import com.stash.core.data.db.dao.ArtistImageDao
import com.stash.core.data.repository.DownloadRequestResult
import com.stash.core.data.repository.MusicRepository
import com.stash.core.media.BulkPlayAction
import com.stash.core.media.PlayerRepository
import com.stash.core.media.streaming.ConnectivityMonitor
import com.stash.core.model.PlaybackSource
import com.stash.core.model.Track
import com.stash.core.ui.util.withSearchFilter
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

/**
 * UI state for the Artist Detail screen.
 *
 * @property artistName             The artist whose tracks are displayed.
 * @property tracks                 The artist's songs (every one in Stream only, the
 *                                  downloaded ones in Download; see
 *                                  [MusicRepository.getTracksByArtist]), filtered by
 *                                  [searchQuery] when non-empty, in [sortOrder]: the
 *                                  order a tapped song's queue follows too.
 * @property isLoading              True while the initial data load is in progress.
 * @property currentlyPlayingTrackId The ID of the currently-playing track, used
 *                                   to highlight the active row.
 * @property searchQuery            The active search/filter string.
 * @property showSearch             Whether the search bar is currently visible.
 * @property photoUrl               The artist's cached official photo
 *                                  (`artist_images`), or null to fall back to
 *                                  the gradient initial header.
 * @property sortOrder              The order [tracks] are in ([SortList.ARTIST_PAGE]): one
 *                                  saved choice for every artist page.
 */
data class ArtistDetailUiState(
    val artistName: String = "",
    val tracks: List<Track> = emptyList(),
    val isLoading: Boolean = true,
    val currentlyPlayingTrackId: Long? = null,
    val searchQuery: String = "",
    val showSearch: Boolean = false,
    val photoUrl: String? = null,
    val sortOrder: SortOrder = SortList.ARTIST_PAGE.default,
)

/**
 * ViewModel for the Artist Detail screen.
 *
 * Loads tracks by artist name reactively from [MusicRepository] and combines
 * with the current player state from [PlayerRepository] to highlight the
 * active track row.
 *
 * The `artistName` is extracted from the navigation [SavedStateHandle].
 */
@OptIn(FlowPreview::class)
@HiltViewModel
class ArtistDetailViewModel @Inject constructor(
    savedStateHandle: SavedStateHandle,
    @param:ApplicationContext private val context: Context,
    private val musicRepository: MusicRepository,
    private val playerRepository: PlayerRepository,
    private val artistImageDao: ArtistImageDao,
    private val connectivityMonitor: ConnectivityMonitor,
    /** Start radio from a song's menu, and the artist page's radio (null in tests that don't need it). */
    private val radioStarter: com.stash.core.media.RadioStarter? = null,
    /** Where the page's sort is saved (null in tests that don't need it: Album, never saved). */
    private val libraryPreferencesStore: LibraryPreferencesStore? = null,
) : ViewModel() {

    /** The artist name extracted from the navigation route arguments. */
    private val artistName: String = checkNotNull(savedStateHandle.get<String>("artistName")) {
        "artistName is required but was not found in SavedStateHandle"
    }

    private val _searchQuery = MutableStateFlow("")
    private val _showSearch = MutableStateFlow(false)

    /**
     * The page's sort; null until the saved one is read, so the songs are never shown in one order
     * and then jump to another. A pick made before the read lands wins over it.
     */
    private val _sortOrder = MutableStateFlow(
        if (libraryPreferencesStore == null) SortList.ARTIST_PAGE.default else null,
    )

    init {
        libraryPreferencesStore?.let { store ->
            viewModelScope.launch {
                val saved = try {
                    store.getSortOrder(SortList.ARTIST_PAGE)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    null // An unreadable preferences file: the page's own order, not a page stuck loading.
                }
                _sortOrder.compareAndSet(null, SortList.ARTIST_PAGE.resolve(saved))
            }
        }
    }

    /** Sort the page (and every artist page after it) by [order]. */
    fun setSortOrder(order: SortOrder) {
        _sortOrder.value = order
        libraryPreferencesStore?.let { store ->
            viewModelScope.launch { store.setSortOrder(SortList.ARTIST_PAGE, order) }
        }
    }

    private val _tappedTrackId = MutableStateFlow<Long?>(null)
    val tappedTrackId: StateFlow<Long?> = _tappedTrackId.asStateFlow()

    private val _bulkPlayInFlight = MutableStateFlow<BulkPlayAction?>(null)
    val bulkPlayInFlight: StateFlow<BulkPlayAction?> = _bulkPlayInFlight.asStateFlow()

    /** A Library radio is being built: the artist page's radio button shows it and takes no taps. */
    val radioTuning: StateFlow<Boolean> = radioStarter?.tuning ?: MutableStateFlow(false).asStateFlow()

    /** Update the live search query; results filter immediately with debounce. */
    fun onSearchQueryChanged(query: String) { _searchQuery.value = query }

    /** Clear the search query without closing the search bar. */
    fun clearSearch() { _searchQuery.value = "" }

    /**
     * Toggle the search bar visibility.
     * Hiding the bar also clears the query so the full track list is restored.
     */
    fun toggleSearch() {
        _showSearch.value = !_showSearch.value
        if (!_showSearch.value) _searchQuery.value = ""
    }

    /**
     * Combined UI state reacting to:
     * 1. Track list changes for this artist (reactive Flow from [MusicRepository]),
     *    filtered through [withSearchFilter] for live search.
     * 2. Player state changes (to highlight the currently-playing track)
     * 3. Search query and visibility state
     * 4. The page's sort, applied here, upstream of the player state: a player event doesn't re-sort.
     */
    val uiState: StateFlow<ArtistDetailUiState> = combine(
        musicRepository.getTracksByArtist(artistName).withSearchFilter(_searchQuery)
            .combine(_sortOrder.filterNotNull()) { tracks, order -> sortArtistPage(tracks, order) to order },
        playerRepository.shownState,
        _searchQuery,
        _showSearch,
        artistImageDao.observeByName(artistName.primaryArtist()),
    ) { (tracks, order), playerState, query, showSearch, photo ->
        ArtistDetailUiState(
            artistName = artistName,
            tracks = tracks,
            sortOrder = order,
            isLoading = false,
            currentlyPlayingTrackId = playerState.currentTrack?.id,
            searchQuery = query,
            showSearch = showSearch,
            // Photo cache is keyed by the SAME primary-artist name the Library
            // Artists tab groups by, and the lookup is COLLATE NOCASE — a case
            // variant of the name still lines up, whichever entry point (grid,
            // album hero, Now Playing) navigated here.
            photoUrl = photo?.imageUrl,
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = ArtistDetailUiState(artistName = artistName),
    )

    // ── Playback actions ────────────────────────────────────────────────

    /**
     * Plays [trackId] with the artist's other songs queued around it, the way a playlist does:
     * songs that aren't downloaded stream. It used to queue only the downloaded ones, so tapping
     * any other song (most of an artist's page) silently played the first downloaded one instead.
     *
     * Offline, a song that isn't downloaded can't play, so the tap says why instead. A downloaded
     * song then gets only the downloaded ones around it: a queue mixing in songs that can't be
     * reached stops after a few failures.
     */
    fun playTrack(trackId: Long) {
        viewModelScope.launch {
            val tracks = uiState.value.tracks
            val tapped = tracks.firstOrNull { it.id == trackId } ?: return@launch
            val online = connectivityMonitor.isConnected()
            if (!tapped.isOnPhone() && !online) {
                _userMessages.tryEmit(context.getString(SONG_NEEDS_CONNECTION))
                return@launch
            }
            _tappedTrackId.value = trackId
            try {
                val queue = playableNow(tracks, online)
                val index = queue.indexOfFirst { it.id == trackId }
                if (index < 0) return@launch
                playerRepository.setQueue(queue, index, PlaybackSource.Artist(artistName))
            } finally {
                _tappedTrackId.value = null
            }
        }
    }

    /**
     * Shuffles the artist's songs and begins playback: every song when online, the downloaded
     * ones when offline (the same rule as [playTrack]). Shuffles the list itself, not just the
     * start index.
     */
    fun shuffleAll() {
        viewModelScope.launch {
            val listed = uiState.value.tracks
            val playable = playableNow(listed, connectivityMonitor.isConnected())
            if (playable.isEmpty()) {
                // Songs listed, none playable: offline with nothing downloaded.
                if (listed.isNotEmpty()) _userMessages.tryEmit(context.getString(ARTIST_NEEDS_CONNECTION))
                return@launch
            }
            val shuffled = playable.shuffled()
            _tappedTrackId.value = shuffled[0].id
            _bulkPlayInFlight.value = BulkPlayAction.SHUFFLE_ALL
            try {
                playerRepository.setQueue(shuffled, 0, PlaybackSource.Artist(artistName))
            } finally {
                _tappedTrackId.value = null
                _bulkPlayInFlight.compareAndSet(BulkPlayAction.SHUFFLE_ALL, null)
            }
        }
    }

    /** Inserts [track] immediately after the currently-playing track in the queue. */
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

    /** The artist page's radio button: an artist radio, the one Search's artist page starts. */
    fun startArtistRadio() {
        val starter = radioStarter ?: return
        viewModelScope.launch { starter.fromArtist(artistName)?.let { _userMessages.tryEmit(it) } }
    }

    /** Appends [track] to the end of the current playback queue. */
    fun addToQueue(track: Track) {
        viewModelScope.launch {
            playerRepository.addToQueue(track)
        }
    }

    /** Delete a track from the library (file + DB entry). */
    fun deleteTrack(track: Track) {
        viewModelScope.launch {
            musicRepository.deleteTrack(track)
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

    // ── Batch (multi-select) actions ─────────────────────────────────────
    // Mirrors LikedSongsDetailViewModel / PlaylistDetailViewModel: each batch
    // wraps the existing single-track repo path for the multi-select toolbar.
    // Queue uses the batch addToQueue(List) overload (single call); Play Next
    // loops addNext; download/remove/save loop the per-id repo calls.
    //
    // Artist detail has NO delete batch (no deleteSelected) — the toolbar shows
    // only Play next / Add to queue / Add to playlist / Download.
    //
    // Looped batches isolate per-item failures (one bad item must not abort
    // the rest) and emit a SINGLE roll-up Snackbar. CancellationException is
    // always re-thrown so structured-concurrency cancellation still propagates.

    /**
     * Insert each of [tracks] after the currently-playing track, in order.
     * Silent — the single-track [playNext] emits no message.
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

    /** Queue a single track for download (artist-detail ⋮ menu). */
    fun queueDownload(trackId: Long) {
        viewModelScope.launch {
            // Unchanged for a song that couldn't be queued (as before); a song already on the
            // phone as another row says so instead of claiming a download.
            val result = musicRepository.requestDownload(trackId)
            _userMessages.tryEmit(
                context.getString(
                    if (result == DownloadRequestResult.ALREADY_ON_PHONE) R.string.library_already_on_phone
                    else R.string.library_queued_for_download,
                ),
            )
        }
    }

    /** Remove a single track's on-disk file, keeping the streamable row. */
    fun removeDownload(trackId: Long) {
        viewModelScope.launch {
            musicRepository.removeDownload(trackId)
            _userMessages.tryEmit(context.getString(R.string.library_download_removed))
        }
    }

    /** Add each of [trackIds] to the playlist identified by [playlistId]. */
    fun saveSelectedToPlaylist(trackIds: List<Long>, playlistId: Long) {
        viewModelScope.launch {
            musicRepository.addTracksToPlaylist(trackIds, playlistId)
        }
    }

    /** Create a new playlist and add the whole batch of [trackIds] to it. */
    fun createPlaylistAndAddTracks(name: String, trackIds: List<Long>) {
        viewModelScope.launch {
            musicRepository.createPlaylistWithTracks(name, trackIds)
        }
    }

    private val _userMessages = kotlinx.coroutines.flow.MutableSharedFlow<String>(
        extraBufferCapacity = 1,
        onBufferOverflow = kotlinx.coroutines.channels.BufferOverflow.DROP_OLDEST,
    )
    /** Snackbar-targeted roll-up messages from the batch actions. */
    val userMessages: kotlinx.coroutines.flow.SharedFlow<String> =
        _userMessages.asSharedFlow()
}
