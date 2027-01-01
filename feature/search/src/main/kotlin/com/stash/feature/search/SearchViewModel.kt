package com.stash.feature.search

import android.os.SystemClock
import android.util.Log
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.stash.core.common.perf.PerfLog
import com.stash.core.data.discovery.QobuzAlbumSearch
import com.stash.core.data.prefs.StreamingPreference
import com.stash.core.media.PlayerRepository
import com.stash.core.media.StreamRoutingResult
import com.stash.core.media.actions.TrackActionsDelegate
import com.stash.core.media.preview.LosslessUrlPrefetcher
import com.stash.core.model.Playlist
import com.stash.core.model.TrackItem
import com.stash.data.ytmusic.YTMusicApiClient
import com.stash.data.ytmusic.model.SearchResultSection
import com.stash.data.ytmusic.model.TopResultItem
import com.stash.data.ytmusic.model.TrackSummary
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import javax.inject.Inject

/**
 * ViewModel for the Search screen.
 *
 * Task 9 rewired the search path from a manual `delay → launch` debounce
 * onto [flatMapLatest] driven by a [MutableStateFlow] so a new keystroke
 * cancels the in-flight `searchAll` call without any bookkeeping.
 *
 * The preview and download paths — plus their retry policy and error
 * snackbars — were extracted to [TrackActionsDelegate] in the Album
 * Discovery phase-1 migration so `ArtistProfileViewModel` (and, next,
 * `AlbumDiscoveryViewModel`) can share them. This VM owns only the
 * search-query pipeline; everything per-track is read off
 * `viewModel.delegate.*` in the screen.
 */
@HiltViewModel
@OptIn(ExperimentalCoroutinesApi::class, FlowPreview::class)
class SearchViewModel @Inject constructor(
    private val api: YTMusicApiClient,
    private val prefetcher: PreviewPrefetcher,
    val delegate: TrackActionsDelegate,
    val losslessPrefetcher: LosslessUrlPrefetcher,
    private val playerRepository: PlayerRepository,
    private val streamingPreference: StreamingPreference,
    private val recentSearchesStore: RecentSearchesStore,
    /**
     * Holds the typed query across process death. The Search tab's ViewModel
     * already survives tab switches (its back-stack entry is saved, not
     * cleared), but when Android reclaims the app in the background the
     * restored tab used to come back blank; now it comes back with the query
     * in the field and its results searched again.
     */
    private val savedStateHandle: SavedStateHandle,
    /** Qobuz's albums for the Albums row, beside YouTube Music's ([runSearch]). */
    private val qobuzAlbums: QobuzAlbumSearch,
) : ViewModel() {

    companion object {
        private const val TAG = "SearchVM"

        /** Minimum query length before triggering a search. */
        private const val MIN_QUERY_LENGTH = 2

        /** Debounce delay in milliseconds after the user stops typing. */
        private const val DEBOUNCE_MS = 300L

        /** Max number of tracks to pre-warm URLs for on a fresh results page. */
        private const val PREFETCH_TOP_N = 6

        /** [SavedStateHandle] key of the typed query. */
        internal const val KEY_QUERY = "search_query"

        /** Qobuz is asked from this many typed letters: shorter, its album search is noise. */
        internal const val QOBUZ_MIN_QUERY_LENGTH = 3

        /** Qobuz's albums are left out of a search that hasn't had them by then. */
        internal const val QOBUZ_BUDGET_MS = 3_000L

        /** How long past YouTube's first answer the songs-filtered search is waited for. */
        internal const val SONGS_SETTLE_MS = 2_500L

        /** How long past YouTube's first answer the albums-filtered search is waited for. */
        internal const val ALBUMS_SETTLE_MS = 2_500L

        /** Settled answers kept, by query ([resultCache]). */
        private const val RESULT_CACHE_SIZE = 20

        /** How long a kept answer is shown without asking again. */
        private const val RESULT_CACHE_TTL_MS = 10 * 60_000L
    }

    // Starts from the saved query (empty on a fresh open); see [savedStateHandle].
    private val _uiState = MutableStateFlow(
        SearchUiState(query = savedStateHandle.get<String>(KEY_QUERY).orEmpty()),
    )
    val uiState: StateFlow<SearchUiState> = _uiState.asStateFlow()

    /**
     * Synthetic id of the track currently being resolved-on-tap. Set when
     * `onResultTap` enters the streaming branch and cleared in a `finally`
     * so success, snackbar refusal, cancellation, and any throw all reset
     * the spinner. The screen pairs this with `PlayerRepository
     * .resolvingTrackVideoId` to render a row-level spinner during the
     * resolve-then-play hand-off.
     */
    private val _tappedTrackId = MutableStateFlow<Long?>(null)
    val tappedTrackId: StateFlow<Long?> = _tappedTrackId.asStateFlow()

    /**
     * One-shot user-facing messages (snackbars). Buffered so a message emitted
     * before the UI subscribes (e.g. during init crash-paths) isn't dropped.
     *
     * The screen merges this with [TrackActionsDelegate.userMessages] so
     * preview/download errors surface through the same snackbar host.
     */
    private val _userMessages = MutableSharedFlow<String>(extraBufferCapacity = 4)
    val userMessages: SharedFlow<String> = _userMessages.asSharedFlow()

    // Add-to-playlist picker: the item awaiting a playlist choice (null = sheet closed).
    private val _playlistSheetItem = MutableStateFlow<TrackItem?>(null)
    val playlistSheetItem: StateFlow<TrackItem?> = _playlistSheetItem.asStateFlow()

    val userPlaylists: StateFlow<List<Playlist>> =
        delegate.userPlaylists.stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    /** youtubeId of the currently-playing track, for the SongRow now-playing indicator. */
    val currentPlayingYoutubeId: StateFlow<String?> =
        playerRepository.playerState
            .map { it.currentTrack?.youtubeId }
            .distinctUntilChanged()
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000L), null)

    fun onPlayNext(item: TrackItem) {
        recordTrack(item)
        delegate.playNext(item)
    }
    fun onStartRadio(item: TrackItem) {
        recordTrack(item)
        delegate.startRadio(item)
    }
    fun onAddToQueue(item: TrackItem) {
        recordTrack(item)
        delegate.addToQueue(item)
    }
    fun onDownload(item: TrackItem) {
        recordTrack(item)
        delegate.downloadTrack(item)
    }
    fun onRequestAddToPlaylist(item: TrackItem) {
        recordTrack(item)
        _playlistSheetItem.value = item
    }
    fun onDismissPlaylistSheet() { _playlistSheetItem.value = null }
    fun onSaveToPlaylist(playlistId: Long) {
        _playlistSheetItem.value?.let { delegate.addToPlaylist(it, playlistId) }
        _playlistSheetItem.value = null
    }
    fun onCreatePlaylistAndAdd(name: String) {
        _playlistSheetItem.value?.let { delegate.createPlaylistAndAdd(it, name) }
        _playlistSheetItem.value = null
    }

    /** Recent searches (most-recent-first), shown in the empty state. */
    val recentSearches: StateFlow<List<RecentSearch>> =
        recentSearchesStore.recent.stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    /**
     * Record the current query as a recent search. Call on COMMITTED searches
     * only — the keyboard Search action or a result interaction — NOT on
     * every keystroke (that would save every prefix: "bea", "beat", "beatl"…).
     */
    fun onSearchCommitted() {
        // The keyboard Search key on a failed search re-runs it: retyping the
        // same text could not, the pipeline drops a repeated query.
        val status = _uiState.value.status
        if (status is SearchStatus.Error || (status as? SearchStatus.Results)?.songsMissing == true) retry()
        val q = _uiState.value.query.trim()
        if (q.isNotEmpty()) {
            viewModelScope.launch {
                recentSearchesStore.record(RecentSearch(RecentSearch.Type.QUERY, q))
            }
        }
    }

    /**
     * The user opened an artist profile from results — record the ARTIST
     * itself (name + avatar + browse id) so the recents row shows the face
     * and taps navigate straight back. This was the missing commit: artist
     * taps are pure navigation, so "search artist → open profile → back"
     * saved nothing while track taps and the keyboard Search key did.
     */
    fun onArtistOpened(id: String, name: String, avatarUrl: String?) {
        viewModelScope.launch {
            recentSearchesStore.record(
                RecentSearch(
                    type = RecentSearch.Type.ARTIST,
                    text = name,
                    thumbnailUrl = avatarUrl,
                    artistId = id,
                ),
            )
        }
    }

    /** A track row was engaged (tap/download/queue/playlist) — record it with art. */
    private fun recordTrack(item: TrackItem) {
        viewModelScope.launch {
            recentSearchesStore.record(
                RecentSearch(
                    type = RecentSearch.Type.TRACK,
                    text = item.title,
                    subtitle = item.artist,
                    thumbnailUrl = item.thumbnailUrl,
                    videoId = item.videoId,
                    durationSeconds = item.durationSeconds,
                ),
            )
        }
    }

    /**
     * Act on a tapped recent search: a TRACK that knows its video id plays at once, exactly as a
     * tap on a result does (one tap, not search-then-tap); ARTIST entries navigate in the screen;
     * everything else (queries, older track rows without an id) re-runs the search.
     */
    fun onRecentSearchTapped(entry: RecentSearch) {
        val videoId = entry.videoId
        if (entry.type == RecentSearch.Type.TRACK && videoId != null) {
            // onResultTap records it again, which moves it back to the front.
            onResultTap(
                TrackItem(
                    videoId = videoId,
                    title = entry.text,
                    artist = entry.subtitle.orEmpty(),
                    durationSeconds = entry.durationSeconds ?: 0.0,
                    thumbnailUrl = entry.thumbnailUrl,
                ),
            )
            return
        }
        // Move it back to the front regardless of type.
        viewModelScope.launch { recentSearchesStore.record(entry) }
        if (entry.type != RecentSearch.Type.ARTIST) {
            onQueryChanged(entry.searchText)
        }
    }

    fun removeRecentSearch(entry: RecentSearch) {
        viewModelScope.launch { recentSearchesStore.remove(entry) }
    }

    fun clearRecentSearches() {
        viewModelScope.launch { recentSearchesStore.clear() }
    }

    /**
     * Drives [flatMapLatest] — every keystroke replaces the value. Seeded with
     * the restored query, so the pipeline searches it again on its own (the
     * results themselves are not saved: they are large and would be stale).
     */
    private val queryFlow = MutableStateFlow(_uiState.value.query)

    /**
     * Re-runs the current query. A failed search used to be a dead end: no
     * Retry, and typing the same text again was swallowed by the pipeline's
     * `distinctUntilChanged`, so the user had to change the query to retry.
     */
    private val retryRequests = MutableSharedFlow<Unit>(extraBufferCapacity = 1)

    /** Runs the current query again (the error screen's Retry). */
    fun retry() {
        retryRequests.tryEmit(Unit)
    }

    /**
     * Settled answers by query (trimmed, any case), most recent [RESULT_CACHE_SIZE],
     * each for [RESULT_CACHE_TTL_MS]: going back to a query (a deleted letter, a
     * recent search) shows it at once. Only an answer every source gave is kept,
     * so a search that lost Qobuz or the songs to a slow network asks again.
     * Touched on the main thread only (the search pipeline runs in viewModelScope).
     */
    private val resultCache = object {
        private val entries = object : LinkedHashMap<String, Pair<Long, List<SearchResultSection>>>(16, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Pair<Long, List<SearchResultSection>>>?) =
                size > RESULT_CACHE_SIZE
        }

        fun get(key: String): List<SearchResultSection>? {
            val (at, sections) = entries[key] ?: return null
            if (SystemClock.elapsedRealtime() - at > RESULT_CACHE_TTL_MS) {
                entries.remove(key)
                return null
            }
            return sections
        }

        fun put(key: String, sections: List<SearchResultSection>) {
            entries[key] = SystemClock.elapsedRealtime() to sections
        }
    }

    init {
        // Must happen before any downloadTrack/previewTrack call — the delegate
        // reads `scope()` lazily and throws if invoked before binding.
        delegate.bindToScope(viewModelScope)

        // Search pipeline — keystrokes → debounce → searchAll → status.
        viewModelScope.launch {
            merge(
                queryFlow.debounce(DEBOUNCE_MS).distinctUntilChanged(),
                retryRequests.map { queryFlow.value },
            )
                .flatMapLatest { q -> runSearch(q) }
                .collect { status -> _uiState.update { it.copy(status = status) } }
        }
    }

    /**
     * Builds a cold [kotlinx.coroutines.flow.Flow] that runs one search and
     * emits its [SearchStatus]es. Kept as a cold flow (not a `suspend`
     * function) so [flatMapLatest] can cancel it cleanly when the user types
     * another keystroke: the three requests below are its children, and
     * Qobuz's is cancelled on the wire.
     *
     * Four sources answer, in parallel ([SearchMerge] puts them together):
     *  - YouTube Music's unfiltered search: the top card, artists, albums. Its
     *    answer is shown the moment it lands, with whatever else is in by then;
     *  - its songs-filtered search: the Songs rows (catalogue songs, with album
     *    and length). Waited for [SONGS_SETTLE_MS] past the first answer;
     *  - its albums-filtered search: the albums the unfiltered shelf leaves out. Waited for
     *    [ALBUMS_SETTLE_MS] past the first answer;
     *  - Qobuz's album search, from [QOBUZ_MIN_QUERY_LENGTH] letters: dropped
     *    for this search past [QOBUZ_BUDGET_MS].
     * Whatever lands after the first answer is merged in once (one settle), so
     * rows move under the finger at most once. The error screen shows only when
     * YouTube Music failed and nothing else has a result. A settled answer from
     * every source is kept per query ([resultCache]) and shown at once next time.
     */
    private fun runSearch(query: String) = flow {
        // Any new keystroke invalidates the previous query's prefetch work.
        // PreviewPrefetcher launches on its own SupervisorJob scope so
        // flatMapLatest's cancel does NOT tear down in-flight prefetches;
        // we have to cancel them explicitly or they burn CPU/bandwidth
        // resolving URLs the user no longer cares about.
        prefetcher.cancelAll()
        if (query.length < MIN_QUERY_LENGTH) {
            emit(SearchStatus.Idle)
            return@flow
        }
        val cacheKey = query.trim().lowercase()
        resultCache.get(cacheKey)?.let { cached ->
            emit(statusOf(cached))
            onResultsShown(cached)
            return@flow
        }
        // Captured BEFORE the skeleton emit so both bookends measure from the
        // same keystroke-cancelled-then-debounced moment. Spec §4.1 latency
        // targets are tap → visible, so wall-clock from flow start is correct.
        val t0 = SystemClock.elapsedRealtime()
        emit(SearchStatus.Loading)
        PerfLog.d { "Search skeleton at ${SystemClock.elapsedRealtime() - t0}ms" }
        try {
            searchEverywhere(query, cacheKey, t0)
        } catch (t: Throwable) {
            // Null for a cancellation (a newer keystroke): rethrown, never shown.
            val message = searchErrorMessage(t) ?: throw t
            Log.e(TAG, "search failed for '$query'", t)
            emit(SearchStatus.Error(message))
        }
    }

    /** [runSearch]'s four sources, asked in parallel and merged as they answer (see there). */
    private suspend fun FlowCollector<SearchStatus>.searchEverywhere(
        query: String,
        cacheKey: String,
        t0: Long,
    ) {
        coroutineScope {
            val youtube = async { answer { api.searchAll(query) } }
            val songs = async { answer { api.searchSongs(query) } }
            val albums = async { answer { api.searchAlbums(query) } }
            val qobuz = if (query.trim().length >= QOBUZ_MIN_QUERY_LENGTH) {
                async {
                    withTimeoutOrNull(QOBUZ_BUDGET_MS) { answer { qobuzAlbums.searchAlbums(query) } }
                        ?: Answer.Missed(null).also { Log.w(TAG, "Qobuz albums took over ${QOBUZ_BUDGET_MS}ms; left out") }
                }
            } else {
                null
            }

            val yt = youtube.await()
            var shown: List<SearchResultSection>? = null
            if (yt is Answer.Got) {
                val first = SearchMerge.sections(query, yt.value, songs.answered(), qobuz?.answered(), albums.answered())
                // An empty first answer waits for the others rather than flashing "No results".
                if (first.isNotEmpty() || (songs.isCompleted && albums.isCompleted && qobuz?.isCompleted != false)) {
                    emit(statusOf(first))
                    shown = first
                    PerfLog.d { "Search first-results at ${SystemClock.elapsedRealtime() - t0}ms (q=$query)" }
                    onResultsShown(first)
                }
            }
            val songsAnswer = if (yt is Answer.Got) {
                withTimeoutOrNull(SONGS_SETTLE_MS) { songs.await() }
                    ?: Answer.Missed(null).also { songs.cancel() }
            } else {
                // YouTube's main answer failed: the songs are its only answer, worth the whole wait.
                songs.await()
            }
            val albumsAnswer = withTimeoutOrNull(ALBUMS_SETTLE_MS) { albums.await() }
                ?: Answer.Missed(null).also { albums.cancel() }
            val qobuzAnswer = qobuz?.await()
            (songsAnswer as? Answer.Missed)?.error?.let { Log.w(TAG, "songs search failed for '$query'", it) }
            (albumsAnswer as? Answer.Missed)?.error?.let { Log.w(TAG, "albums search failed for '$query'", it) }
            (qobuzAnswer as? Answer.Missed)?.error?.let { Log.w(TAG, "Qobuz album search failed for '$query'", it) }

            val settled = SearchMerge.sections(query, yt.orNull(), songsAnswer.orNull(), qobuzAnswer?.orNull(), albumsAnswer.orNull())
            // YouTube Music refused or didn't answer and another catalog did: its albums stood
            // there alone, as if the search had found no song.
            val songsMissing = songsAnswer is Answer.Missed && settled.isNotEmpty() && !hasSongs(settled)
            val status = when {
                settled.isNotEmpty() || yt is Answer.Got -> statusOf(settled, songsMissing)
                else -> {
                    val failure = (yt as Answer.Missed).error
                    Log.e(TAG, "search failed for '$query'", failure)
                    // The error screen (plain words + Retry) is the whole report; the
                    // "Search failed" snackbar that used to fire with it said it twice.
                    SearchStatus.Error(failure?.let(::searchErrorMessage) ?: SearchErrorCopy.NO_ANSWER)
                }
            }
            if (settled != shown || songsMissing || status is SearchStatus.Error) {
                emit(status)
                if (settled.isNotEmpty()) onResultsShown(settled)
            }
            val everyoneAnswered = yt is Answer.Got && songsAnswer is Answer.Got && albumsAnswer is Answer.Got &&
                (qobuz == null || qobuzAnswer is Answer.Got)
            if (everyoneAnswered) resultCache.put(cacheKey, settled)
        }
    }

    private fun statusOf(sections: List<SearchResultSection>, songsMissing: Boolean = false): SearchStatus =
        if (sections.isEmpty()) SearchStatus.Empty else SearchStatus.Results(sections, songsMissing)

    /** Whether a song is among [sections]: a row in Songs, or the top card. */
    private fun hasSongs(sections: List<SearchResultSection>): Boolean = sections.any { section ->
        section is SearchResultSection.Songs || (section as? SearchResultSection.Top)?.item is TopResultItem.TrackTop
    }

    /** Warms what a results page shows: previews for its first songs, and its downloaded ticks. */
    private suspend fun onResultsShown(sections: List<SearchResultSection>) {
        if (sections.isEmpty()) return
        prefetchTopN(sections)
        refreshDownloadedIds(sections)
    }

    /** One source's part of a search: its answer, or why it has none (null for a timeout). */
    private sealed interface Answer<out T> {
        data class Got<T>(val value: T) : Answer<T>
        data class Missed(val error: Throwable?) : Answer<Nothing>
    }

    private fun <T> Answer<T>.orNull(): T? = (this as? Answer.Got)?.value

    /** The answer when it is already in, else null (the merge leaves its part out for now). */
    private fun <T> Deferred<Answer<T>>.answered(): T? =
        if (isCompleted && !isCancelled) getCompleted().orNull() else null

    /** [call]'s answer; a failure is a [Answer.Missed], a cancellation goes on up. */
    private suspend fun <T> answer(call: suspend () -> T): Answer<T> =
        try {
            Answer.Got(call())
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Answer.Missed(e)
        }


    /** Called whenever the search text field value changes. */
    fun onQueryChanged(query: String) {
        _uiState.update { it.copy(query = query) }
        queryFlow.value = query
        savedStateHandle[KEY_QUERY] = query
    }

    /**
     * Task 20 — Search-tab tap action.
     *
     * When the master streaming pref is **on**, tap streams the full
     * track via [PlayerRepository.playFromStream]. The routing decision
     * tree inside the repo handles "no connectivity", "cellular refused",
     * etc., returning a [StreamRoutingResult] variant for refusal paths;
     * we surface those as snackbars on [userMessages] so the existing
     * search-screen snackbar host renders them.
     *
     * When streaming is **off**, the existing preview-on-tap behavior is
     * preserved: [TrackActionsDelegate.previewTrack] plays a ~30s clip.
     * This keeps the search tab usable in pure download-and-play mode.
     *
     * Snackbar copy matches the strings called out in the
     * [StreamRoutingResult] KDoc so all surfaces (Library, Search) read
     * identically when a stream-routing refusal fires.
     */
    fun onResultTap(item: TrackItem) {
        // Tapping a result means the search was useful — record the TRACK
        // itself (title + artist + thumbnail), not just the raw query text.
        recordTrack(item)
        viewModelScope.launch {
            _tappedTrackId.value = item.syntheticId()
            try {
                // A tap plays the full track; Download mode refuses it (DownloadMode below).
                val result = playerRepository.playFromStream(item)
                when (result) {
                    is StreamRoutingResult.Item -> Unit // playback started by the repo
                    StreamRoutingResult.Deduped -> Unit // earlier tap is handling it
                    StreamRoutingResult.NotAvailable ->
                        _userMessages.emit("Couldn't find this track.")
                    StreamRoutingResult.CellularRefused ->
                        _userMessages.emit("Streaming on cellular is off in Settings.")
                    StreamRoutingResult.NoConnectivity ->
                        // "Offline" is the mode's name; the network is "no internet connection".
                        _userMessages.emit("No internet connection, and this song isn't downloaded.")
                    StreamRoutingResult.DownloadMode ->
                        _userMessages.emit("Offline plays only your downloads. Switch to Online to play this.")
                }
            } finally {
                _tappedTrackId.value = null
            }
        }
    }

    /**
     * Scroll-driven prefetch entry point. The screen hands over the set of
     * video ids currently rendered by the Songs section; we forward to the
     * [PreviewPrefetcher], which dedupes against the shared
     * [com.stash.data.download.preview.PreviewUrlCache] so already-warmed
     * ids cost nothing. Complements [prefetchTopN], which only pre-warms
     * the first [PREFETCH_TOP_N] ids on a fresh results page — this keeps
     * rows the user scrolls into warm as well.
     */
    fun prefetchVisible(videoIds: List<String>) {
        if (videoIds.isEmpty()) return
        prefetcher.prefetch(videoIds.distinct())
    }

    /**
     * Kicks the [PreviewPrefetcher] for the first [PREFETCH_TOP_N] tracks
     * across the Top-result (if a track) and Songs sections so a preview
     * tap on any of them hits a warm URL cache. Safe to call repeatedly —
     * the prefetcher de-dupes against the shared cache.
     */
    private fun prefetchTopN(sections: List<SearchResultSection>) {
        val ids = mutableListOf<String>()
        sections.forEach { section ->
            when (section) {
                is SearchResultSection.Top -> (section.item as? TopResultItem.TrackTop)
                    ?.track?.videoId?.let { ids.add(it) }
                is SearchResultSection.Songs -> ids.addAll(section.tracks.map { it.videoId })
                else -> Unit
            }
        }
        if (ids.isEmpty()) return
        prefetcher.prefetch(ids.take(PREFETCH_TOP_N).distinct())
    }

    /**
     * Collects the visible video ids across Songs + TrackTop sections and
     * hands them to the delegate's DB cross-reference so already-downloaded
     * rows render with the green checkmark instead of the download arrow.
     */
    private fun refreshDownloadedIds(sections: List<SearchResultSection>) {
        val videoIds = sections.flatMap { section ->
            when (section) {
                is SearchResultSection.Songs -> section.tracks.map { it.videoId }
                is SearchResultSection.Top -> (section.item as? TopResultItem.TrackTop)
                    ?.track?.videoId?.let { listOf(it) } ?: emptyList()
                else -> emptyList()
            }
        }
        delegate.refreshDownloadedIds(videoIds)
    }

    override fun onCleared() {
        super.onCleared()
        delegate.onOwnerCleared()
    }
}

/**
 * Adapter: [TrackSummary] → [SearchResultItem].
 *
 * Bridges the new sectioned model to the still-existing [SearchResultItem]-
 * based [PreviewDownloadRow] composable. Kept as a top-level extension so
 * it's trivially testable and importable from [SearchScreen].
 */
internal fun TrackSummary.toSearchResultItem() = SearchResultItem(
    videoId = videoId,
    title = title,
    artist = artist,
    durationSeconds = durationSeconds,
    thumbnailUrl = thumbnailUrl,
    album = album,
)

/**
 * Adapter: [TrackSummary] → [com.stash.core.model.TrackItem].
 *
 * Used at download call sites in the screen — the delegate's `downloadTrack`
 * takes a [com.stash.core.model.TrackItem] (the minimal identity
 * needed to kick off a yt-dlp download). Kept next to [toSearchResultItem]
 * so the two adapters are easy to compare.
 */
internal fun TrackSummary.toTrackItem() = com.stash.core.model.TrackItem(
    videoId = videoId,
    title = title,
    artist = artist,
    durationSeconds = durationSeconds,
    thumbnailUrl = thumbnailUrl,
    album = album,
    musicVideoType = musicVideoType,
    explicit = explicit,
)

/**
 * Adapter: [SearchResultItem] → [com.stash.core.model.TrackItem].
 *
 * [PopularTracksSection]'s `onDownload` callback surfaces the row as a
 * [SearchResultItem] (since the composable converts internally via
 * [toSearchResultItem] to feed [PreviewDownloadRow]). Screens that route
 * that callback into `delegate.downloadTrack` use this one-liner.
 */
internal fun SearchResultItem.toTrackItem() = com.stash.core.model.TrackItem(
    videoId = videoId,
    title = title,
    artist = artist,
    durationSeconds = durationSeconds,
    thumbnailUrl = thumbnailUrl,
)
