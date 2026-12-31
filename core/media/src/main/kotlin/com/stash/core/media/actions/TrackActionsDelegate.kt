package com.stash.core.media.actions

import android.os.SystemClock
import android.util.Log
import androidx.media3.common.PlaybackException
import com.stash.core.common.TrackCanonical
import com.stash.core.data.db.SQLITE_BIND_LIMIT
import com.stash.core.data.db.dao.TrackDao
import com.stash.core.data.db.dao.findByYoutubeIdOrAlias
import com.stash.core.data.library.SameSongRule
import com.stash.core.data.library.findReusableByWords
import com.stash.core.media.preview.PreviewPlayer
import com.stash.core.media.preview.PreviewState
import com.stash.core.media.preview.SearchPreviewMediaSource
import com.stash.core.model.RadioStartResult
import com.stash.core.model.TrackItem
import com.stash.data.download.preview.PreviewUrlCache
import com.stash.data.download.preview.PreviewUrlExtractor
import com.stash.data.download.search.SearchDownloadCoordinator
import com.stash.data.download.search.SearchDownloadStatus
import dagger.hilt.android.scopes.ViewModelScoped
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import javax.inject.Inject

/**
 * Shared preview + download actions for any screen that renders track rows.
 *
 * Consolidates the preview/download wiring that was previously duplicated across
 * [com.stash.feature.search.SearchViewModel] and
 * [com.stash.feature.search.ArtistProfileViewModel]. A new delegate instance is
 * created per VM ([ViewModelScoped]) so two screens open at once don't share
 * `downloadingIds` / `previewLoading` state; the underlying 8 singletons (player,
 * extractor, executor, etc.) are shared.
 *
 * **Lifecycle contract:** callers must invoke [bindToScope] exactly once in their
 * VM's `init` block before calling any other method. A second [bindToScope] call
 * throws [IllegalStateException]. Flows return their initial empty values until
 * bound; calling any action method before binding throws.
 */
@ViewModelScoped
class TrackActionsDelegate @Inject constructor(
    private val previewPlayer: PreviewPlayer,
    private val searchPreviewMediaSource: SearchPreviewMediaSource,
    private val previewUrlExtractor: PreviewUrlExtractor,
    private val previewUrlCache: PreviewUrlCache,
    private val trackDao: TrackDao,
    private val searchDownloadCoordinator: SearchDownloadCoordinator,
    private val playerRepository: com.stash.core.media.PlayerRepository,
    private val streamingPreference: com.stash.core.data.prefs.StreamingPreference,
    private val musicRepository: com.stash.core.data.repository.MusicRepository,
    private val blocklistGuard: com.stash.core.data.blocklist.BlocklistGuard,
    private val listenTogether: com.stash.core.media.listen.ListenTogetherController? = null,
) {
    /** Mirrors [PreviewPlayer.previewState] so consumers don't need a second dep. */
    val previewState: StateFlow<PreviewState> = previewPlayer.previewState

    private val _userMessages = MutableSharedFlow<String>(extraBufferCapacity = 4)
    /** One-shot user-facing messages (snackbars). Buffered so emissions during
     *  init aren't dropped before the UI subscribes. */
    val userMessages: SharedFlow<String> = _userMessages.asSharedFlow()

    private val _downloadingIds = MutableStateFlow<Set<String>>(emptySet())
    /** VideoIds currently being downloaded — used by the UI to render spinners. */
    val downloadingIds: StateFlow<Set<String>> = _downloadingIds.asStateFlow()

    private val _downloadedIds = MutableStateFlow<Set<String>>(emptySet())
    /** VideoIds already in the local library — used by the UI to show the
     *  green checkmark in place of the download button. Follows the library
     *  while a screen shows it ([followDownloads]): a download removed
     *  anywhere in the app takes its checkmark with it. */
    val downloadedIds: StateFlow<Set<String>> = _downloadedIds.asStateFlow()

    /**
     * The videos [downloadedIds] answers for, each with the library song that has its audio when that one holds
     * another video of the song ([SearchDownloadStatus.AlreadyInLibrary]), else null: the song is found by the video.
     */
    private val shownVideos = MutableStateFlow<Map<String, Long?>>(emptyMap())

    private val _previewLoadingId = MutableStateFlow<String?>(null)
    /** VideoId whose preview URL is currently being resolved (extractor in
     *  flight). UI shows a row-level spinner for this id. */
    val previewLoadingId: StateFlow<String?> = _previewLoadingId.asStateFlow()

    private val _waitingForLosslessIds = MutableStateFlow<Set<String>>(emptySet())
    /**
     * v0.9.17+: VideoIds whose download was deferred because the lossless
     * registry returned no match AND the user has yt-dlp fallback off. The
     * UI surfaces this with a clock icon (distinct from the red Failed
     * treatment) so the user knows the track is queued for retry, not
     * permanently broken. Cleared when the user taps the row again or the
     * retry succeeds.
     */
    val waitingForLosslessIds: StateFlow<Set<String>> = _waitingForLosslessIds.asStateFlow()

    private var boundScope: CoroutineScope? = null

    /**
     * VideoId passed to the most recent [PreviewPlayer.playUrl] call. Consulted
     * by [onPreviewError] so a late error from a cancelled preview doesn't
     * trigger a spurious yt-dlp retry.
     */
    private var lastPreviewVideoId: String? = null
    private var previewRequestId: Long? = null
    private var lastPreviewAttemptId: Long? = null
    private var lastPreviewRetried = false
    private var previewLoadJob: Job? = null
    private var previewRetryJob: Job? = null
    private var previewGeneration = 0L

    /**
     * Wall-clock timestamp of the most recent [PreviewPlayer.playUrl] call.
     * [onPreviewError] only retries if the error fires within [RETRY_WINDOW_MS]
     * of this timestamp.
     */
    private var lastPreviewStartedAt: Long = 0L

    /**
     * Binds the delegate to the owning VM's [scope]. Must be called exactly
     * once during VM init, before any other method. Starts the internal
     * player-error collector on [scope] so structured cancellation cleans it
     * up on `onCleared`.
     *
     * @throws IllegalStateException if called twice on the same instance.
     */
    fun bindToScope(scope: CoroutineScope) {
        check(boundScope == null) { "TrackActionsDelegate.bindToScope called twice" }
        boundScope = scope
        scope.launch {
            previewPlayer.playerErrors.collect { event ->
                onPreviewError(event.videoId, event.attemptId, event.error)
            }
        }
        scope.launch { followDownloads() }
    }

    /** Keeps [downloadedIds] to what the library holds of [shownVideos] now, while a screen reads it. */
    @OptIn(ExperimentalCoroutinesApi::class)
    private suspend fun followDownloads() {
        _downloadedIds.subscriptionCount.map { it > 0 }.distinctUntilChanged()
            .flatMapLatest { read -> if (read) shownVideos.flatMapLatest { downloadedAmong(it) } else emptyFlow() }
            .collect { downloaded ->
                _downloadedIds.value = downloaded
                // One that waited for a source and came in later no longer waits.
                _waitingForLosslessIds.update { it - downloaded }
            }
    }

    /** The downloaded songs among [videos] ([shownVideos]), again whenever that changes. */
    private fun downloadedAmong(videos: Map<String, Long?>): Flow<Set<String>> {
        if (videos.isEmpty()) return flowOf(emptySet())
        val videosOfCopy = videos.entries.mapNotNull { (video, copy) -> copy?.let { it to video } }
            .groupBy({ it.first }, { it.second })
        val byVideo = videos.keys.chunked(LOOKUP_CHUNK).map { ids ->
            trackDao.observeDownloadedYoutubeIds(ids).map { it.toSet() }
        }
        val byCopy = videosOfCopy.keys.chunked(LOOKUP_CHUNK).map { ids ->
            trackDao.observeDownloadedIds(ids).map { held -> held.flatMap { videosOfCopy[it].orEmpty() }.toSet() }
        }
        return combine(byVideo + byCopy) { parts -> parts.flatMap { it }.toSet() }.distinctUntilChanged()
    }

    private fun scope(): CoroutineScope =
        checkNotNull(boundScope) { "TrackActionsDelegate used before bindToScope" }

    /**
     * "Already in your library" answers that arrive together are told once: an album's
     * Download all walks every track, and a message per song already held queued up a run
     * of identical snackbars (the buffer holds 4; the rest were dropped). A burst of N says
     * "N songs already in your library". Main thread, like every status collector here.
     */
    private var alreadyInLibraryCount = 0
    private var alreadyInLibraryNotice: Job? = null

    private fun noteAlreadyInLibrary() {
        alreadyInLibraryCount++
        alreadyInLibraryNotice?.cancel()
        alreadyInLibraryNotice = scope().launch {
            delay(ALREADY_IN_LIBRARY_WINDOW_MS)
            val count = alreadyInLibraryCount
            alreadyInLibraryCount = 0
            _userMessages.tryEmit(
                if (count == 1) "Already in your library" else "$count songs already in your library",
            )
        }
    }

    /**
     * Starts an audio preview for [track] using the v0.9.12 MediaSource-based
     * happy path first, then falls back to the yt-dlp URL extractor on failure.
     *
     * ### Happy path (new in v0.9.12)
     * [SearchPreviewMediaSource.create] resolves a Qobuz CDN URL (or yt-dlp
     * fallback) and wraps it in a [CacheDataSource]-backed [MediaSource] so that
     * bytes streamed during preview are reused by a subsequent download finalise
     * step — avoiding a second full-file fetch.  [PreviewPlayer.play] consumes
     * the [MediaSource] directly; no URL string is exposed to this layer.
     *
     * ### Error fallback (unchanged from pre-v0.9.12)
     * If the happy path throws, we fall back to [previewUrlExtractor] +
     * [PreviewUrlCache] + [PreviewPlayer.playUrl] — the same URL-only flow
     * used before this rewrite.  [onPreviewError] also retains this fallback
     * for ExoPlayer-level IO failures that fire after [play] returns.
     *
     * ### Bookkeeping
     * Preview ownership is recorded through [PreviewPlayer]'s attempt callback
     * before ExoPlayer receives the media source, so immediate failures are
     * attributed to the exact request that started them.
     *
     * @param track Full [TrackItem] so that [SearchPreviewMediaSource] can
     *              perform artist+title matching for lossless-source selection.
     */
    fun previewTrack(track: TrackItem) {
        val videoId = track.videoId

        if ((previewState.value as? PreviewState.Playing)?.videoId == videoId) return
        if (_previewLoadingId.value == videoId) return

        val generation = ++previewGeneration
        previewLoadJob?.cancel()
        previewRetryJob?.cancel()
        previewRetryJob = null
        lastPreviewVideoId = videoId
        lastPreviewAttemptId = null
        lastPreviewRetried = false
        // A new user selection deliberately preempts the singleton player.
        previewPlayer.stop()
        val requestId = previewPlayer.claimRequest()
        previewRequestId = requestId

        previewLoadJob = scope().launch {
            // Streaming mode: skip preview entirely. Route to full-track playback
            // via PlayerRepository.playFromStream. Same routing as
            // SearchViewModel.onResultTap, so every surface that calls
            // delegate.previewTrack (SearchScreen, ArtistProfileScreen,
            // AlbumDiscoveryScreen, etc.) behaves identically when streaming
            // is enabled instead of falling back to the 30s preview clip.
            if (!isActivePreviewRequest(generation, videoId)) return@launch
            // A tap plays the full track (Download mode refuses it with a message) and
            // returns here. The 30-second preview path below is now unreachable.
            // ponytail: delete the preview fallback (previewPlayer, PreviewState,
            // searchPreviewMediaSource) once this has shipped and the row
            // spinner is proven on device.
            run {
                // Drive the row-level spinner while the stream resolves. The
                // resolve can take seconds (a cold yt-dlp extraction is the
                // worst case), so without this the row sits silent and looks
                // broken. Mirrors the preview path's _previewLoadingId handling.
                // Idempotency guard: a second tap on the same in-flight row is a
                // no-op (matches the preview path).
                if (_previewLoadingId.value == videoId) return@launch
                _previewLoadingId.value = videoId
                try {
                    val result = playerRepository.playFromStream(track)
                    if (!isActivePreviewRequest(generation, videoId)) return@launch
                    when (result) {
                        is com.stash.core.media.StreamRoutingResult.Item -> Unit
                        com.stash.core.media.StreamRoutingResult.Deduped -> Unit
                        com.stash.core.media.StreamRoutingResult.NotAvailable ->
                            _userMessages.emit("Couldn't find this track.")
                        com.stash.core.media.StreamRoutingResult.CellularRefused ->
                            _userMessages.emit("Streaming on cellular is off in Settings.")
                        com.stash.core.media.StreamRoutingResult.NoConnectivity ->
                            _userMessages.emit("No internet connection, and this song isn't downloaded.")
                        com.stash.core.media.StreamRoutingResult.DownloadMode ->
                            _userMessages.emit(com.stash.core.media.PlayerRepositoryImpl.DOWNLOAD_MODE_MESSAGE)
                    }
                } finally {
                    if (isActivePreviewRequest(generation, videoId)) {
                        _previewLoadingId.value = null
                    }
                }
                return@launch
            }

            // Preview-mode idempotency guard: if we're already playing — or
            // loading — this same videoId, do nothing. Prevents redundant
            // stop+restart cycles from phantom clicks, double-taps, or any
            // future caller that fires the same id twice within the play
            // window. The Stop button already uses [stopPreview] so legitimate
            // "stop" taps still work; this only swallows spurious "play what's
            // already playing" requests.
            if ((previewState.value as? PreviewState.Playing)?.videoId == videoId) return@launch
            if (_previewLoadingId.value == videoId) return@launch

            val t0 = System.currentTimeMillis()
            _previewLoadingId.value = videoId
            try {
                android.util.Log.d("LATDIAG", "preview-start videoId=$videoId via MediaSource")

                // v0.9.12 happy path: build a CacheDataSource-wrapped MediaSource.
                // create() is suspend; it resolves the upstream URL (Qobuz or yt-dlp)
                // and constructs the source, but does NOT begin network I/O yet —
                // that happens inside ExoPlayer once prepare() is called by play().
                val mediaSource = searchPreviewMediaSource.create(track)
                if (!isActivePreviewRequest(generation, videoId)) return@launch

                val attemptId = previewPlayer.playIfClaimed(
                    requestId,
                    videoId,
                    mediaSource,
                ) { attemptId ->
                    if (isActivePreviewRequest(generation, videoId)) {
                        lastPreviewVideoId = videoId
                        lastPreviewAttemptId = attemptId
                        lastPreviewStartedAt = SystemClock.elapsedRealtime()
                    }
                }
                if (attemptId == null) {
                    abandonPreviewRequest(generation, videoId)
                    return@launch
                }
                if (isActivePreviewRequest(generation, videoId)) {
                    _previewLoadingId.value = null
                }

                android.util.Log.d(
                    "LATDIAG",
                    "preview-play videoId=$videoId totalDt=${System.currentTimeMillis() - t0}ms via MediaSource",
                )
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                if (!isActivePreviewRequest(generation, videoId)) return@launch

                // Happy-path failure: fall back to the URL-only extractor so the
                // user still gets a preview even when the Qobuz proxy is unavailable.
                Log.w(TAG, "MediaSource path failed for videoId=$videoId (${e.message}), falling back to URL extractor", e)
                android.util.Log.d(
                    "LATDIAG",
                    "preview-mediasource-fail videoId=$videoId totalDt=${System.currentTimeMillis() - t0}ms err=${e.javaClass.simpleName}",
                )

                runCatching {
                    val cacheHit = previewUrlCache[videoId] != null
                    val url = previewUrlCache[videoId]
                        ?: previewUrlExtractor.extractStreamUrl(videoId).also {
                            previewUrlCache[videoId] = it
                        }
                    if (!isActivePreviewRequest(generation, videoId)) return@runCatching
                    val attemptId = previewPlayer.playUrlIfClaimed(
                        requestId,
                        videoId,
                        url,
                    ) { attemptId ->
                        if (isActivePreviewRequest(generation, videoId)) {
                            lastPreviewVideoId = videoId
                            lastPreviewAttemptId = attemptId
                            lastPreviewStartedAt = SystemClock.elapsedRealtime()
                        }
                    }
                    if (attemptId == null) {
                        abandonPreviewRequest(generation, videoId)
                        return@runCatching
                    }
                    if (isActivePreviewRequest(generation, videoId)) {
                        _previewLoadingId.value = null
                    }
                    android.util.Log.d(
                        "LATDIAG",
                        "preview-url-fallback-play videoId=$videoId cache=$cacheHit totalDt=${System.currentTimeMillis() - t0}ms",
                    )
                }.onFailure { retryError ->
                    if (retryError is CancellationException) throw retryError
                    if (!isActivePreviewRequest(generation, videoId)) return@onFailure
                    Log.e(TAG, "URL-fallback preview also failed for videoId=$videoId", retryError)
                    android.util.Log.d(
                        "LATDIAG",
                        "preview-fail videoId=$videoId totalDt=${System.currentTimeMillis() - t0}ms err=${retryError.javaClass.simpleName}",
                    )
                    _previewLoadingId.value = null
                    previewPlayer.cancelRequest(previewRequestId)
                    previewRequestId = null
                    lastPreviewVideoId = null
                    _userMessages.emit("Couldn't load preview.")
                    previewPlayer.stopIfCurrent(lastPreviewAttemptId)
                }
            }
        }
    }

    private fun isActivePreviewRequest(generation: Long, videoId: String): Boolean =
        previewGeneration == generation && lastPreviewVideoId == videoId

    private fun abandonPreviewRequest(generation: Long, videoId: String) {
        if (!isActivePreviewRequest(generation, videoId)) return
        previewRequestId = null
        lastPreviewVideoId = null
        lastPreviewAttemptId = null
        if (_previewLoadingId.value == videoId) _previewLoadingId.value = null
    }

    /** Stops the current audio preview, if any, and clears the loading flag. */
    fun stopPreview() {
        val ownedRequestId = previewRequestId
        val ownedAttemptId = lastPreviewAttemptId
        ++previewGeneration
        previewLoadJob?.cancel()
        previewRetryJob?.cancel()
        previewLoadJob = null
        previewRetryJob = null
        previewPlayer.cancelRequest(ownedRequestId)
        previewRequestId = null
        lastPreviewVideoId = null
        lastPreviewAttemptId = null
        lastPreviewRetried = false
        previewPlayer.stopIfCurrent(ownedAttemptId)
        _previewLoadingId.value = null
    }

    /**
     * ExoPlayer error handler. Invoked automatically by the internal
     * `playerErrors` collector started in [bindToScope], and exposed publicly
     * so tests can drive the retry path directly.
     *
     * Retries via yt-dlp IFF all three hold:
     *  - [error] is an IO-class [PlaybackException] code (2000..2999).
     *  - [videoId] and [attemptId] match the exact active player request.
     *  - It fired within [RETRY_WINDOW_MS] of [lastPreviewStartedAt] — playback
     *    never went ready before failing.
     *
     * On retry failure we surface a snackbar so the user knows preview isn't
     * going to recover on its own.
     */
    fun onPreviewError(videoId: String, attemptId: Long, error: PlaybackException) {
        if (!isIoError(error)) return
        if (videoId != lastPreviewVideoId) return
        if (attemptId != lastPreviewAttemptId) return
        val requestId = previewRequestId ?: return
        if (!previewPlayer.isRequestCurrent(requestId)) {
            abandonPreviewRequest(previewGeneration, videoId)
            return
        }
        val elapsed = SystemClock.elapsedRealtime() - lastPreviewStartedAt
        if (elapsed > RETRY_WINDOW_MS) return

        if (lastPreviewRetried) {
            val ownedAttemptId = lastPreviewAttemptId
            previewPlayer.cancelRequest(requestId)
            previewRequestId = null
            lastPreviewVideoId = null
            lastPreviewAttemptId = null
            previewPlayer.stopIfCurrent(ownedAttemptId)
            _previewLoadingId.value = null
            _userMessages.tryEmit("Couldn't load preview.")
            return
        }

        lastPreviewRetried = true
        lastPreviewAttemptId = null
        val generation = previewGeneration
        previewRetryJob?.cancel()

        previewRetryJob = scope().launch {
            _previewLoadingId.value = videoId
            try {
                val retryUrl = previewUrlExtractor.extractViaYtDlpForRetry(videoId)
                if (!isActivePreviewRequest(generation, videoId) || !lastPreviewRetried) {
                    return@launch
                }
                previewUrlCache[videoId] = retryUrl
                val retryAttemptId = previewPlayer.playUrlIfClaimed(
                    requestId,
                    videoId,
                    retryUrl,
                ) { retryAttemptId ->
                    if (isActivePreviewRequest(generation, videoId) && lastPreviewRetried) {
                        lastPreviewVideoId = videoId
                        lastPreviewAttemptId = retryAttemptId
                        lastPreviewStartedAt = SystemClock.elapsedRealtime()
                    }
                }
                if (retryAttemptId == null) {
                    abandonPreviewRequest(generation, videoId)
                    return@launch
                }
                if (isActivePreviewRequest(generation, videoId)) {
                    _previewLoadingId.value = null
                }
                Log.d(TAG, "yt-dlp retry SUCCESS for $videoId after InnerTube error $error")
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                if (!isActivePreviewRequest(generation, videoId)) return@launch
                Log.e(TAG, "yt-dlp retry FAILED for $videoId", t)
                _previewLoadingId.value = null
                previewPlayer.cancelRequest(requestId)
                previewRequestId = null
                lastPreviewVideoId = null
                _userMessages.emit("Couldn't load preview.")
            }
        }
    }

    /**
     * Initiates a background download of [item].
     *
     * Runs in its own coroutine so the user can continue browsing or start
     * additional downloads concurrently. No-ops when the videoId is already
     * in [_downloadingIds] or [_downloadedIds]. The `CancellationException`
     * rethrow in the catch block preserves structured concurrency — without
     * it, a VM cancel would mark the download as failed instead of propagating
     * the cancel.
     */
    fun downloadTrack(item: TrackItem) {
        // Downloads are keyed by video id, and every song without one would share the empty key.
        if (item.videoId.isBlank()) {
            _userMessages.tryEmit("This song can't be downloaded from here yet")
            return
        }
        val key = item.videoId
        if (key in _downloadingIds.value || key in _downloadedIds.value) return
        _downloadingIds.update { it + key }

        scope().launch {
            try {
                searchDownloadCoordinator.download(item).collect { status ->
                    when (status) {
                        is SearchDownloadStatus.Resolving -> {
                            // Already in _downloadingIds; no UI change needed.
                        }
                        is SearchDownloadStatus.Downloading -> {
                            // Notify the user when falling back to YouTube — the
                            // lossless (Qobuz) path is the expected fast case and
                            // needs no message.
                            if (status.via == SearchDownloadStatus.Source.YOUTUBE) {
                                _userMessages.tryEmit("Downloading via YouTube (slower)…")
                            }
                        }
                        is SearchDownloadStatus.Completed -> {
                            _downloadingIds.update { it - key }
                            _downloadedIds.update { it + key }
                            shownVideos.update { it + (key to null) }
                            _waitingForLosslessIds.update { it - key }
                        }
                        is SearchDownloadStatus.AlreadyInLibrary -> {
                            // The library already has this song's audio: nothing was
                            // downloaded or added. The row shows the downloaded check.
                            _downloadingIds.update { it - key }
                            _downloadedIds.update { it + key }
                            shownVideos.update { it + (key to status.trackId) }
                            _waitingForLosslessIds.update { it - key }
                            noteAlreadyInLibrary()
                        }
                        is SearchDownloadStatus.Failed -> {
                            _downloadingIds.update { it - key }
                            _userMessages.tryEmit("Download failed: ${status.message}")
                        }
                        is SearchDownloadStatus.WaitingForLossless -> {
                            // v0.9.17 strict-FLAC: lossless unavailable + fallback
                            // off. Don't emit a Failed snackbar — the row keeps
                            // a "waiting" indicator until the retry scheduler
                            // (Task 9) succeeds or the user changes prefs.
                            _downloadingIds.update { it - key }
                            _waitingForLosslessIds.update { it + key }
                            _userMessages.tryEmit("Waiting for lossless source…")
                        }
                        is SearchDownloadStatus.WaitingForAac -> {
                            // AAC 320 download mode: Tidal has no AAC of it yet. Waits the same way.
                            _downloadingIds.update { it - key }
                            _waitingForLosslessIds.update { it + key }
                            _userMessages.tryEmit("Not available as AAC yet")
                        }
                        is SearchDownloadStatus.WaitingForAllowance -> {
                            // Today's Tidal allowance is used up; it goes out after the reset.
                            _downloadingIds.update { it - key }
                            _waitingForLosslessIds.update { it + key }
                            _userMessages.tryEmit("Daily Tidal limit reached. It downloads after the reset.")
                        }
                        is SearchDownloadStatus.WaitingForTidal -> {
                            // Tidal had no answer yet (busy); the retry sweep tries again shortly.
                            _downloadingIds.update { it - key }
                            _waitingForLosslessIds.update { it + key }
                            _userMessages.tryEmit("Tidal is busy. Trying again shortly.")
                        }
                    }
                }
            } catch (e: CancellationException) {
                // Preserve structured cancellation — remove the spinner and
                // rethrow so the owning scope sees the cancellation signal.
                _downloadingIds.update { it - key }
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "downloadTrack failed for $key", e)
                _downloadingIds.update { it - key }
                _userMessages.tryEmit("Download failed: ${e.message ?: "unknown error"}")
            }
        }
    }

    /**
     * Has [downloadedIds] answer for [videoIds] too, so already-downloaded
     * tracks show the green checkmark on screen, from now on and as the library
     * changes. Callers supply the list of ids visible on screen (not all ids
     * in the DB) so this stays O(screen-size) not O(library-size).
     */
    fun refreshDownloadedIds(videoIds: Collection<String>) {
        val shown = videoIds.filter { it.isNotBlank() }
        // One already shown keeps the copy it is known by.
        shownVideos.update { known -> shown.associateWith { known[it] }.let { known + it } }
    }

    /** Insert [item] right after the current track. */
    fun playNext(item: TrackItem) {
        scope().launch {
            try {
                confirmAdd(playerRepository.addNext(item.queueTrack()), "Playing next")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "playNext failed for ${item.videoId}", e)
                _userMessages.tryEmit("Couldn't add to queue")
            }
        }
    }

    /** Opens the Start a radio sheet on [item]; the station starts from the sheet, which explains a failure itself. */
    fun startRadio(item: TrackItem) {
        // A song with no video id (a Tidal or Qobuz page's) seeds by title and artist, never by an empty id.
        playerRepository.requestRadio(
            com.stash.core.media.radio.RadioPick.Song(
                item.title, item.artist, item.videoId.takeIf { it.isNotBlank() }, item.thumbnailUrl,
            ),
        )
    }

    /** Append [item] to the end of the queue. */
    fun addToQueue(item: TrackItem) {
        scope().launch {
            try {
                confirmAdd(playerRepository.addToQueue(item.queueTrack()), "Added to queue")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "addToQueue failed for ${item.videoId}", e)
                _userMessages.tryEmit("Couldn't add to queue")
            }
        }
    }

    /**
     * In a Listen Together session an add becomes a suggestion or a session-queue add, and the session confirms it. A live
     * station refuses one, and the player says why ([PlayerRepository.stationPlays]).
     */
    val inListenTogether: Boolean get() = listenTogether?.active?.value == true

    private fun confirmAdd(added: Boolean, text: String) {
        val saidElsewhere = if (added) inListenTogether else playerRepository.stationPlays
        if (saidElsewhere) return
        _userMessages.tryEmit(if (added) text else "Couldn't add to queue")
    }

    /**
     * Returns the DB id for [item], inserting a stub row if absent. Runs the
     * BlocklistGuard first (v0.9.15: insert paths that skip the guard resurrect
     * blocked tracks). Returns null when blocked. No download columns are set —
     * this is a streamable library entry, not a downloaded file.
     *
     * Mirrors [SearchDownloadCoordinator.upsertSearchTrack]'s lookup sequence
     * and TrackEntity construction so identity-matching agrees with the
     * download path (same row, no duplicate). A row found by its words is taken
     * only under [SameSongRule]: no conflicting video id and the same version,
     * so adding "Song (Live)" never adds the library's "Song". A row with a file
     * is fine here: nothing is downloaded, and the playlist gets the copy the
     * library already holds.
     */
    private suspend fun ensureTrackPersisted(item: TrackItem): Long? {
        // A song with no video id (a Tidal or Qobuz album page's): found by its identity, never by an empty
        // `youtube_id`, which is one row shared by every such song.
        if (item.videoId.isBlank()) {
            if (blocklistGuard.isBlocked(artist = item.artist, title = item.title, spotifyUri = null, youtubeId = null)) {
                Log.d(TAG, "addToPlaylist refused blocked: ${item.artist} - ${item.title}")
                return null
            }
            return musicRepository.ensureTrackPersisted(item.toDomainTrack())
        }
        if (blocklistGuard.isBlocked(
                artist = item.artist, title = item.title,
                spotifyUri = null, youtubeId = item.videoId,
            )
        ) {
            Log.d(TAG, "addToPlaylist refused blocked: ${item.artist} - ${item.title}")
            return null
        }
        // A video a duplicate merge took away finds the row it went into (track_aliases).
        val existing = trackDao.findByYoutubeIdOrAlias(item.videoId)
            ?: trackDao.findReusableByWords(
                title = item.title,
                artist = item.artist,
                youtubeId = item.videoId,
                spotifyUri = null,
                forDownload = false,
            )
        return existing?.id ?: trackDao.insert(
            com.stash.core.data.db.entity.TrackEntity(
                title = item.title,
                artist = item.artist,
                album = item.album.orEmpty(),
                albumArtist = item.albumArtist.orEmpty(),
                youtubeId = item.videoId,
                canonicalTitle = TrackCanonical.title(item.title),
                canonicalArtist = TrackCanonical.artist(item.artist),
                durationMs = (item.durationSeconds * 1000).toLong(),
                source = com.stash.core.model.MusicSource.YOUTUBE,
                albumArtUrl = item.thumbnailUrl,
                isrc = item.isrc,
                explicit = item.explicit,
            )
        )
    }

    /** Add [item] to an existing playlist. Inserts a streamable stub if the
     *  track isn't in the library yet (NOT downloaded). */
    fun addToPlaylist(item: TrackItem, playlistId: Long) {
        scope().launch {
            try {
                val trackId = ensureTrackPersisted(item) ?: run {
                    _userMessages.tryEmit("Can't add a blocked track")
                    return@launch
                }
                musicRepository.addTrackToPlaylist(trackId, playlistId)
                _userMessages.tryEmit("Added to playlist")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "addToPlaylist failed for ${item.videoId}", e)
                _userMessages.tryEmit("Couldn't add to playlist")
            }
        }
    }

    /** Create a new playlist named [name] and add [item] to it. */
    fun createPlaylistAndAdd(item: TrackItem, name: String) {
        scope().launch {
            try {
                val trackId = ensureTrackPersisted(item) ?: run {
                    _userMessages.tryEmit("Can't add a blocked track")
                    return@launch
                }
                val playlistId = musicRepository.createPlaylist(name)
                musicRepository.addTrackToPlaylist(trackId, playlistId)
                _userMessages.tryEmit("Added to playlist")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "createPlaylistAndAdd failed for ${item.videoId}", e)
                _userMessages.tryEmit("Couldn't add to playlist")
            }
        }
    }

    /** User-created playlists for the picker. */
    val userPlaylists: kotlinx.coroutines.flow.Flow<List<com.stash.core.model.Playlist>> =
        musicRepository.getPickablePlaylists()

    /**
     * Maps a search-surface [TrackItem] to a domain [Track] for the queue.
     * No existing mapper fits — preview/download pass TrackItem through
     * untouched. Mirrors ArtistProfileViewModel.toDomainTrack: the synthetic
     * id + youtubeId let PlayerRepositoryImpl.resolveTrackToMediaItem's
     * toEntity() fallback stream-resolve a track that isn't in the DB.
     */
    private fun TrackItem.toDomainTrack(): com.stash.core.model.Track =
        com.stash.core.model.Track(
            // No video id: no synthetic id and no youtubeId; [queueTrack] and the playlist path persist it by identity.
            id = if (videoId.isBlank()) 0L else videoId.hashCode().toLong(),
            title = title,
            artist = artist,
            album = album.orEmpty(),
            durationMs = (durationSeconds * 1000).toLong(),
            albumArtUrl = thumbnailUrl,
            youtubeId = videoId.takeIf { it.isNotBlank() },
            source = com.stash.core.model.MusicSource.YOUTUBE,
            isStreamable = true,
            isrc = isrc,
            explicit = explicit,
        )

    /**
     * [toDomainTrack] as the queue takes it: a song with no video id is persisted by its identity first, so the queue
     * holds its own real row (as the album page's Play does), not the one stored under an empty `youtube_id`.
     */
    private suspend fun TrackItem.queueTrack(): com.stash.core.model.Track {
        val track = toDomainTrack()
        return if (videoId.isBlank()) track.copy(id = musicRepository.ensureTrackPersisted(track)) else track
    }

    /**
     * Called from the owning VM's `onCleared`. Stops any active preview so
     * audio doesn't outlive the screen. [boundScope] auto-cancels via
     * structured concurrency; no need to stop the error collector manually.
     */
    fun onOwnerCleared() {
        stopPreview()
    }

    /**
     * Treats all IO_* error codes as "InnerTube URL rejected" — spec §9.3
     * deliberately broadens this beyond `ERROR_CODE_IO_UNSPECIFIED` so
     * variants like IO_NETWORK_CONNECTION_FAILED or IO_BAD_HTTP_STATUS also
     * get a yt-dlp retry. IO codes are in the 2000-2999 range per media3's
     * documented error-code contract.
     */
    private fun isIoError(error: PlaybackException): Boolean =
        error.errorCode in 2000..2999

    companion object {
        private const val TAG = "TrackActionsDelegate"

        /** Ids to look up in one query, which binds each of them twice ([TrackDao.observeDownloadedYoutubeIds]). */
        private const val LOOKUP_CHUNK = SQLITE_BIND_LIMIT / 2

        /** How long to gather "Already in your library" answers into one message. */
        private const val ALREADY_IN_LIBRARY_WINDOW_MS = 800L

        /**
         * Retry window after `playUrl` — an ExoPlayer error inside this window
         * is treated as an InnerTube URL rejection and triggers the yt-dlp
         * fallback. Errors outside the window are left alone.
         */
        private const val RETRY_WINDOW_MS = 3_000L
    }
}

// TrackItem was defined here until v0.9.12; it now lives in
// com.stash.core.model.TrackItem so that :data:download can reference it
// without creating a circular module dependency with :core:media.
