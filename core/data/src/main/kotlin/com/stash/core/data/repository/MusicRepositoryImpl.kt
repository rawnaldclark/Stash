package com.stash.core.data.repository

import android.content.Context
import android.net.Uri
import androidx.documentfile.provider.DocumentFile
import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.await
import com.stash.core.common.matchesArtistCredits
import com.stash.core.data.album.toSavedAlbum
import com.stash.core.data.db.LibrarySwaps
import com.stash.core.data.db.chunkedForBind
import com.stash.core.data.db.dao.AlbumSummary
import com.stash.core.data.db.dao.ArtistSummary
import com.stash.core.data.db.dao.PlaylistDao
import com.stash.core.data.db.dao.SyncHistoryDao
import com.stash.core.data.db.dao.TrackDao
import com.stash.core.data.db.entity.SyncHistoryEntity
import com.stash.core.data.library.canonicalWordsForSave
import com.stash.core.data.library.findLibraryCopy
import com.stash.core.data.library.libraryCopiesOf
import com.stash.core.data.library.findReusableByWords
import com.stash.core.data.library.TrackSourceRule
import com.stash.core.data.mapper.toDomain
import com.stash.core.data.mapper.toEntity
import com.stash.core.data.mix.LastFmRecommendationSource
import com.stash.core.data.sync.workers.DiscoveryDownloadWorker
import com.stash.core.data.sync.workers.constraintsForManualTrigger
import com.stash.core.model.Playlist
import com.stash.core.model.Track
import com.stash.core.model.MusicSource
import com.stash.core.model.isScannedSong
import com.stash.core.model.share.toTrack
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import javax.inject.Inject
import androidx.core.net.toUri
import com.stash.core.data.db.dao.artUsedByAnotherTrack
import com.stash.core.data.db.dao.fileUsedByAnotherTrack
import com.stash.core.data.db.dao.findBySpotifyUriOrAlias
import com.stash.core.data.db.dao.findByYoutubeIdOrAlias
import com.stash.core.data.db.dao.findMergedInto

/**
 * Default [MusicRepository] implementation backed by Room DAOs.
 *
 * All Flow-returning methods delegate directly to the DAO layer and map
 * entities to domain models via extension functions in the mapper package.
 */
class MusicRepositoryImpl @Inject constructor(
    @ApplicationContext private val context: Context,
    private val trackDao: TrackDao,
    private val playlistDao: PlaylistDao,
    private val syncHistoryDao: SyncHistoryDao,
    private val downloadQueueDao: com.stash.core.data.db.dao.DownloadQueueDao,
    private val discoveryQueueDao: com.stash.core.data.db.dao.DiscoveryQueueDao,
    private val blocklistGuard: com.stash.core.data.blocklist.BlocklistGuard,
    private val trackMatcher: com.stash.core.data.sync.TrackMatcher,
    private val stashMixRecipeDao: com.stash.core.data.db.dao.StashMixRecipeDao,
    private val downloadNetworkPreference: com.stash.core.data.prefs.DownloadNetworkPreference,
    private val streamingPreference: com.stash.core.data.prefs.StreamingPreference,
    private val libraryScopePreference: com.stash.core.data.prefs.LibraryScopePreference,
    private val localFileOps: com.stash.core.data.files.LocalFileOps,
    private val syncPreferencesManager: com.stash.core.data.sync.SyncPreferencesManager,
    private val singleTrackDownloadEnqueuer: com.stash.core.data.sync.SingleTrackDownloadEnqueuer,
    private val lastFmRecommendationSource: LastFmRecommendationSource,
    private val sharedMixDao: com.stash.core.data.db.dao.SharedMixDao,
    private val downloadJobs: com.stash.core.data.sync.DownloadJobRegistry,
    /** A download tap clears the user's Pause. Null only in tests that never tap. */
    private val downloadQueueState: com.stash.core.data.sync.DownloadQueueState? = null,
    /** The one-time pass over old cancels, which a playlist's Download waits for. Null only in tests that don't need it. */
    private val loneCancelBackfill: com.stash.core.data.db.LoneCancelBackfill? = null,
    /** The lyrics files beside a song, which go with its file. Null only in tests that don't need it. */
    private val lyricsFiles: com.stash.core.data.files.SongLyricsFiles? = null,
    /**
     * The one-time pass that puts hand downloads made before #761 in Your Downloads, which the
     * orphan sweep waits for. Null only in tests that don't need it.
     */
    private val ownDownloadsBackfill: com.stash.core.data.db.OwnDownloadsBackfill? = null,
    /** "Play my own files first": a song with an own file is on the phone, and no download fetches it. Null in tests that don't need it. */
    private val ownFiles: com.stash.core.data.library.OwnFiles? = null,
) : MusicRepository {

    // ── Deletion event plumbing ─────────────────────────────────────────
    //
    // Every repo method that actually removes a track file + DB row emits
    // the track id here. The player (and any future component that holds
    // references to tracks) subscribes once and reacts automatically, so
    // new delete entry-points can't forget to tell the player.
    //
    // Buffer is generous so emits from a cascade-delete loop don't suspend
    // the caller (we use tryEmit).
    /**
     * Deleted track ids, consumed by PlayerRepositoryImpl to evict them from the
     * live queue. Every event is load-bearing: a missed one leaves a deleted track
     * playable, pointing at a file that no longer exists — the exact symptom a user
     * reported (a removed song carrying on playing).
     *
     * Emitted with `emit`, NOT `tryEmit`. All five call sites are suspend functions,
     * so real backpressure is available: a slow consumer makes the deleter wait
     * instead of silently dropping the notification. `tryEmit` never suspends — on a
     * full buffer it returns false, and all five sites ignored the result, so a bulk
     * delete (`cleanOrphanedMixTracks`, a multi-select removal) could exceed the
     * buffer and lose evictions with nothing logged.
     *
     * The buffer still exists so the common single-delete case never blocks; it is
     * headroom now rather than the only thing standing between us and data loss.
     */
    private val _trackDeletions = MutableSharedFlow<Long>(
        replay = 0,
        extraBufferCapacity = 64,
    )
    override val trackDeletions: SharedFlow<Long> = _trackDeletions.asSharedFlow()

    override suspend fun announceTrackGone(trackId: Long) {
        _trackDeletions.emit(trackId)
    }

    /**
     * Deletes the audio file at [path]. Handles both app-internal paths
     * (plain `java.io.File`) and SAF-backed external storage URIs (the
     * `content://...` strings returned by [com.stash.data.download.files.FileOrganizer]
     * when the user has picked an SD card / USB-OTG folder).
     *
     * Returns true on successful unlink. Best-effort: false just means the
     * file was already gone, the SAF grant was revoked, or I/O failed.
     */
    private fun deleteTrackFile(path: String): Boolean = runCatching {
        if (path.startsWith("content://")) {
            DocumentFile.fromSingleUri(context, path.toUri())?.delete() == true
        } else {
            val plainPath = if (path.startsWith("file://")) {
                path.toUri().path ?: path.removePrefix("file://")
            } else {
                path
            }
            java.io.File(plainPath).delete()
        }
    }.getOrDefault(false)

    /**
     * Deletes [trackId]'s audio file at [path], unless another track still
     * records it (see [fileUsedByAnotherTrack]): rows that came to share one
     * file keep it until the last of them lets it go. The caller clears or
     * removes the row either way. The lyrics files Stash wrote beside it go too
     * ([com.stash.core.data.files.SongLyricsFiles], which also says what [ttmlMark] is).
     * Never the listener's own file ([MusicSource.DEVICE]), whoever asks.
     */
    private suspend fun deleteTrackAudio(trackId: Long, path: String, ttmlMark: String? = null) {
        if (trackDao.getById(trackId)?.source == MusicSource.DEVICE) return
        if (trackDao.fileUsedByAnotherTrack(path, trackId)) return
        deleteTrackFile(path)
        lyricsFiles?.deleteBeside(trackId, path, ttmlMark)
    }

    /**
     * Deletes [trackId]'s cover file at [path], unless another track still shows it: the songs of
     * one album share one cover file (#928), so it goes with the last of them.
     */
    private suspend fun deleteTrackArt(trackId: Long, path: String) {
        if (trackDao.artUsedByAnotherTrack(path, trackId)) return
        deleteTrackFile(path)
    }

    /** Startup fixups — resets exhausted retries, purges seeder data, and
     *  clears interrupted sync records. */
    suspend fun runMigrations() {
        // Reset exhausted retries so tracks get another chance each app session.
        downloadQueueDao.resetExhaustedRetries()

        // Mark any sync runs left in a non-terminal state (from a killed
        // process, reboot, etc.) as FAILED so the home screen's sync status
        // card doesn't read "Syncing..." forever.
        val resetSyncs = syncHistoryDao.resetStaleSyncs()
        if (resetSyncs > 0) {
            android.util.Log.i("StashMigrations", "Reset $resetSyncs stale sync record(s)")
        }

        // One-time cleanup of filler tracks/playlists created by the original
        // DatabaseSeeder. The seeder used distinctive file paths and source IDs
        // that do not collide with real sync data. Safe to run on every startup
        // — becomes a no-op once cleaned. See DAO KDoc for details.
        val deletedTracks = trackDao.deleteSeederTracks()
        val deletedPlaylists = playlistDao.deleteSeederPlaylists()
        if (deletedTracks > 0 || deletedPlaylists > 0) {
            android.util.Log.i(
                "StashMigrations",
                "Cleaned seeder data: $deletedTracks tracks, $deletedPlaylists playlists",
            )
        }

        // NOTE: deduplicatePlaylistTracks() was removed — it ran on every startup
        // and hard-deleted EVERY playlist_tracks row (locally_added ones too) of
        // any playlist holding more downloaded members than its cached
        // track_count. True duplicates can't exist (playlist_tracks' primary key
        // is (playlist_id, track_id) since schema 1), so it only ever fired on
        // legitimate drift: track_count is the remote snapshot size, and
        // ACCUMULATE keeps songs the remote dropped (un-liking one song on
        // Spotify emptied Liked Songs until the next sync, and lost the retained
        // song for good); in REFRESH it wiped a user's "Save to Playlist" adds
        // (#42) and the orphan sweep below then deleted those songs and files.

        // v0.9.21: removed the periodic art-URL upgrade passes. ArtUrlUpgrader
        // now runs at every sync write site (PlaylistFetchWorker for both
        // tracks and playlists, DiffWorker for the new-row path) so URLs land
        // already-upgraded. A re-process on every launch is dead weight —
        // bandwidth + compute the user doesn't want to pay. Users on
        // pre-fix builds get HQ art on their next sync; clearing app data
        // forces an immediate refresh.

        // NOTE: backfillSpotifyDateAdded() was removed — it ran on every startup and
        // overwrote all Spotify tracks' date_added with the same timestamp, making
        // "Recently Added" show arbitrary tracks instead of actual recent downloads.

        // v0.9.21: file integrity sweep — finds tracks marked is_downloaded=1
        // whose file has vanished from disk and resets them to undownloaded.
        // Without this, getDoneTrackIdsForRecipe surfaces them as mix
        // survivors (they pass the is_downloaded=1 filter) but playback fails
        // because the file is gone. Run BEFORE cleanOrphanedMixTracks so the
        // sweep itself doesn't choke on stale paths. See conversation
        // 2026-05-12: tracks with FLAC quality + album art + no audible
        // playback because the file was missing.
        reconcileMissingDownloadedFiles()

        // #761, once per install: hand downloads from before this build join Your Downloads,
        // in either mode, while their "asked for" mark is still there (Downloads › Clear
        // history erases it). Here so an Accumulate library gets it too: the sweep below
        // waits for it as well, but returns before it when nothing may be deleted.
        ownDownloadsBackfill?.ensureRan()

        // Clean up orphaned mix tracks — downloaded tracks whose playlist was
        // refreshed and that no longer belong to any playlist. Deletes their
        // audio files and DB rows to free storage. Safe to run every startup;
        // becomes a no-op when there are no orphans.
        cleanOrphanedMixTracks()

        // v0.9.21: cancel pending download_queue rows whose tracks no
        // longer belong to any sync-enabled playlist. Catches the
        // pre-fix-install case where a user deselected a playlist before
        // SyncViewModel learned to clean up — those queue rows would
        // drain indefinitely otherwise. Idempotent.
        val cancelledOrphans = downloadQueueDao.cancelDownloadsWithNoEnabledPlaylist()
        if (cancelledOrphans > 0) {
            android.util.Log.i(
                "StashMigrations",
                "cancelled $cancelledOrphans orphan PENDING download(s) — tracks have no enabled playlist",
            )
        }
    }

    /**
     * Download-integrity sweep (runs every launch via [runMigrations]). Checks
     * every `is_downloaded=1` row's file against [LocalFileOps.classify]:
     *  - reliably MISSING or TOO_SMALL (a failed download's tiny garbage body)
     *    -> the row is un-marked (`is_downloaded`/`file_path`/`file_size_bytes`
     *    cleared) so it streams / re-downloads; junk files are also deleted.
     *  - OK or INCONCLUSIVE -> left untouched. INCONCLUSIVE (a SAF document
     *    whose size couldn't be read at cold start) is the safety valve: we
     *    never un-mark or delete on an ambiguous read, so a flaky boot can't
     *    damage a real external-storage library.
     *
     * Handles both plain filesystem paths and SAF `content://` URIs. Null/blank
     * paths count toward `nullPath` and are un-marked.
     */
    private suspend fun reconcileMissingDownloadedFiles() {
        val refs = trackDao.getDownloadedFileRefs()
        if (refs.isEmpty()) return

        // A downloaded row is unusable when its file is reliably missing OR too
        // small to be real audio (a ~274-byte failed-download body). classify()
        // distinguishes those from an INCONCLUSIVE SAF read (provider didn't
        // report a size / transient cold-start failure), which we must NOT act
        // on — un-marking/deleting on an ambiguous read could damage a real
        // external-storage library on a flaky boot.
        val result = classifyDownloadedRefs(refs) {
            localFileOps.classify(it, com.stash.core.common.constants.StashConstants.MIN_PLAYABLE_LOCAL_BYTES)
        }

        if (result.resetIds.isEmpty()) {
            android.util.Log.d("StashMigrations", "download integrity: all ${refs.size} downloaded files usable")
            return
        }

        // Delete the junk files (present-but-tiny). Missing/null-path rows
        // contribute no path. Best-effort, SAF-aware.
        result.junkPaths.forEach { localFileOps.delete(it) }

        // Un-mark the unusable rows — they become not-downloaded and therefore
        // streamable. Guarded on the path that was found unusable, as
        // LibraryReconciliationUseCase does (#531 review): classifying a big
        // SAF library takes seconds (two IPCs per file) and a FLAC upgrade or
        // swap started at launch can record a new file for a row meanwhile;
        // resetting by id cleared that new path and orphaned the new file.
        // Rows that had no path at all are reset only while they still have none.
        trackDao.resetMissingFiles(result.checkedPaths)
        trackDao.bulkResetPathlessDownloads(result.resetIds.filter { it !in result.checkedPaths })
        android.util.Log.i(
            "StashMigrations",
            "download integrity: scanned ${refs.size} downloaded rows, reset ${result.resetIds.size} " +
                "unusable (junk-deleted=${result.junkPaths.size}, nullPath=${result.nullPath})",
        )
    }

    // ── Track queries ───────────────────────────────────────────────────

    private val downloadedSongs = LibrarySongs(trackDao::getLibraryIdsByDateAdded, trackDao::getLibraryRows)
    private val songsWithOnline = LibrarySongs(trackDao::getLibraryWithOnlineIdsByDateAdded, trackDao::getLibraryRows)

    override fun getAllTracks(): Flow<List<Track>> = downloadedSongs.songs()

    override fun getLibraryTracksIncludingOnline(): Flow<List<Track>> = songsWithOnline.songs()

    override fun getTracksByArtist(artist: String): Flow<List<Track>> =
        libraryScope { includeNotDownloaded, libraryOnly ->
            trackDao.getByArtist(artist, includeNotDownloaded, libraryOnly)
        }
            .map { entities ->
                entities
                    .filter { matchesArtistCredits(it.artist, it.albumArtist, artist) }
                    .map { it.toDomain() }
            }
            // The matchesArtistCredits post-filter is O(n) over the SQL
            // candidate superset and off the main thread.
            .flowOn(Dispatchers.Default)

    override fun getTracksByAlbum(album: String, artist: String): Flow<List<Track>> =
        libraryScope { includeNotDownloaded, libraryOnly ->
            trackDao.getByAlbum(album, includeNotDownloaded, libraryOnly)
        }
            .map { entities ->
                entities
                    .filter {
                        it.album.equals(album, ignoreCase = true) &&
                            matchesArtistCredits(it.artist, it.albumArtist, artist)
                    }
                    .map { it.toDomain() }
            }
            .flowOn(Dispatchers.Default)

    /**
     * The Library's Artists and Albums tabs, their counts, and the artist and album pages follow
     * the Download switch ([com.stash.core.data.prefs.StreamingPreference.enabled]): Stream only
     * shows every song, Download only the downloaded ones. [query] gets `includeNotDownloaded`
     * and is re-run when the switch flips, so an open tab or page follows it live.
     *
     * This replaced "v0.9.30 Path A" (those views were downloaded-only in every mode), which
     * left a Stream only listener with an artist card counting 3 songs whose page listed 40. The
     * Songs tab has its own feed, and a playlist is not a Library view: it shows every song in
     * every mode (see [getTracksByPlaylist]).
     *
     * In Stream only, the sort sheet's "In your library" ([com.stash.core.data.prefs.LibraryScopePreference.inLibraryOnly])
     * narrows all of them to the songs the Songs tab lists: [query] gets `libraryOnly`, false in
     * Download whatever was saved. Every Library artist and album read goes through here, so a
     * card's count and the page it opens always agree.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    private fun <T> libraryScope(query: (includeNotDownloaded: Boolean, libraryOnly: Boolean) -> Flow<T>): Flow<T> =
        combine(streamingPreference.enabled, libraryScopePreference.inLibraryOnly) { streamOnly, inLibraryOnly ->
            streamOnly to (streamOnly && inLibraryOnly)
        }
            .distinctUntilChanged()
            .flatMapLatest { (streamOnly, libraryOnly) -> query(streamOnly, libraryOnly) }

    // ALL of a playlist's tracks, streamable and downloaded, in every mode: counts,
    // saves and syncs need them. What a screen lists follows the mode instead
    // (getShownTracksByPlaylist).
    @OptIn(ExperimentalCoroutinesApi::class)
    override fun getTracksByPlaylist(playlistId: Long): Flow<List<Track>> =
        trackDao.getByPlaylist(playlistId, includeStreamable = true)
            .map { entities -> entities.map { it.toDomain() } }
            // Off Main, as getAllTracks: a 5K-song Liked playlist converted per tracks write.
            .flowOn(Dispatchers.Default)

    /**
     * Credit pairs for the Library Artists tab, in the Download switch's scope (see
     * [libraryScope]): every song in Stream only (or the songs in your library, under that
     * filter), downloaded songs in Download.
     * `ArtistImageDao.distinctArtistNames` takes the same scope, so photos are resolved for
     * exactly the artists the tab lists; change the two together.
     */
    override fun getAllArtists(): Flow<List<ArtistSummary>> =
        libraryScope { includeNotDownloaded, libraryOnly -> trackDao.getAllArtists(includeNotDownloaded, libraryOnly) }

    /** Songs grouped by album text, in the same scope as [getAllArtists]. */
    override fun getAllAlbums(): Flow<List<AlbumSummary>> =
        libraryScope { includeNotDownloaded, libraryOnly -> trackDao.getAllAlbums(includeNotDownloaded, libraryOnly) }

    override fun observeSavedAlbums(): Flow<List<com.stash.core.data.album.SavedAlbum>> =
        playlistDao.observeSavedAlbums()
            .distinctUntilChanged()
            .map { rows -> rows.map { it.toSavedAlbum() } }
            .flowOn(Dispatchers.Default)

    override fun getLibraryAlbums(): Flow<List<com.stash.core.data.album.SavedAlbum>> =
        combine(observeSavedAlbums(), streamingPreference.enabled) { albums, streamOnly ->
            com.stash.core.data.album.SavedAlbums.forLibrary(albums, streamOnly)
        }
            .distinctUntilChanged()
            .flowOn(Dispatchers.Default)

    override fun getRecentlyAdded(limit: Int): Flow<List<Track>> =
        trackDao.getRecentlyAdded(limit).map { entities -> entities.map { it.toDomain() } }

    override fun getMostPlayed(limit: Int): Flow<List<Track>> =
        trackDao.getMostPlayed(limit).map { entities -> entities.map { it.toDomain() } }

    @OptIn(ExperimentalCoroutinesApi::class)
    override fun search(query: String): Flow<List<Track>> {
        val sanitized = "\"${query.replace("\"", "").trim()}\""
        if (sanitized == "\"\"") return flowOf(emptyList())
        // What the library shows: Online, a song that streams is in it too; Offline, only what is on the phone
        // (2026-10-29). Downloaded only, a library that streams found nothing (a session's Request sheet, 11-27).
        return streamingPreference.enabled.flatMapLatest { streamOnly ->
            trackDao.search(sanitized, includeStreamable = streamOnly)
        }.map { entities -> entities.map { it.toDomain() } }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    override fun searchSongCards(query: String, limit: Int): Flow<List<com.stash.core.data.db.dao.SongCardRow>> {
        val match = com.stash.core.data.db.ftsPrefixMatch(query) ?: return flowOf(emptyList())
        // The mode's songs, as search above: Online, songs that stream too; Offline, only what is on the phone.
        return streamingPreference.enabled.flatMapLatest { streamOnly ->
            trackDao.searchSongCards(match, includeStreamable = streamOnly, limit = limit)
        }
    }

    override suspend fun findByYoutubeIds(videoIds: Collection<String>): List<Track> =
        videoIds.mapNotNull { trackDao.findByYoutubeId(it)?.toDomain() }

    override suspend fun applyStashMixesEnabled(enabled: Boolean) {
        val wm = androidx.work.WorkManager.getInstance(context)
        if (enabled) {
            // Recipes + playlists first so the workers wake up to active state.
            stashMixRecipeDao.setActiveForBuiltins(true)
            playlistDao.setActiveForBuiltinMixes(true)
            // Re-schedule the five periodic workers. Cheap idempotent operation —
            // KEEP-policy means duplicate enqueues no-op.
            val mode = downloadNetworkPreference.current()
            com.stash.core.data.sync.workers.StashMixRefreshWorker.schedulePeriodic(context)
            com.stash.core.data.sync.workers.StashDiscoveryWorker.schedulePeriodic(context, mode)
            com.stash.core.data.sync.workers.TagEnrichmentWorker.schedulePeriodic(context, mode)
            com.stash.core.data.sync.workers.TrackInfoEnrichmentWorker.schedulePeriodic(context)
            // Fire a one-shot refresh so the surfaces repopulate immediately
            // rather than waiting for the next periodic cycle.
            com.stash.core.data.sync.workers.StashMixRefreshWorker.enqueueOneTime(context)
            // The Last.fm source (#255) is a STASH_MIX but NOT a builtin, so
            // the sweeps above miss it in both directions. reconcile() re-
            // derives its state from session + toggle + this switch, so one
            // call restores it here and hides it below — no second copy of
            // the predicate to drift.
            runCatching { lastFmRecommendationSource.reconcile() }
        } else {
            // Cancel periodic + one-shot work by unique name. The constants
            // live inside the workers as private vals; the names are stable
            // and grepped from each worker (see core/data/.../sync/workers/).
            for (name in STASH_MIX_WORK_NAMES) {
                wm.cancelUniqueWork(name)
            }
            // Hide the surfaces. Recipes off → refresh no-op even if a worker
            // somehow slips through. Playlists off → invisible to Library/Home
            // queries that filter on is_active = 1.
            stashMixRecipeDao.setActiveForBuiltins(false)
            playlistDao.setActiveForBuiltinMixes(false)
            // Same single call as the enable branch: reconcile() reads the
            // now-persisted master switch and deactivates the Last.fm recipe
            // and its playlist without deleting anything.
            runCatching { lastFmRecommendationSource.reconcile() }
        }
    }

    override suspend fun backfillAlbumForTracks(
        videoIds: Collection<String>,
        album: String,
        albumArtist: String,
    ) {
        if (album.isBlank() && albumArtist.isBlank()) return
        videoIds.forEach { videoId ->
            val existing = trackDao.findByYoutubeId(videoId) ?: return@forEach
            if (album.isNotBlank() && existing.album.isBlank()) {
                trackDao.updateAlbumIfEmpty(existing.id, album)
            }
            if (albumArtist.isNotBlank() && existing.albumArtist.isBlank()) {
                trackDao.updateAlbumArtistIfEmpty(existing.id, albumArtist)
            }
        }
    }

    override suspend fun getAllDownloadedTracks(): List<Track> =
        trackDao.getAllDownloaded().map { it.toDomain() }

    override fun getTrackCount(): Flow<Int> =
        trackDao.getTotalCount(includeStreamable = false)

    override fun getTotalStorageBytes(): Flow<Long> =
        trackDao.getTotalStorageBytes()

    override fun getFlacTrackCount(): Flow<Int> =
        trackDao.getFlacCount()

    override fun getFlacStorageBytes(): Flow<Long> =
        trackDao.getFlacStorageBytes()

    override fun observeSongCountsBySource(inLibrary: Boolean): Flow<Map<MusicSource, Int>> =
        trackDao.observeSongCountsBySource(inLibrary)
            .map { rows -> rows.associate { it.source to it.songs } }
            .distinctUntilChanged()

    // ── Playlist queries ────────────────────────────────────────────────

    // Only a saved album reads its slots: any other playlist's page never runs that query.
    @OptIn(ExperimentalCoroutinesApi::class)
    override fun getSongsByPlaylist(playlistId: Long): Flow<List<Track>> =
        playlistDao.observeIsSavedAlbum(playlistId).distinctUntilChanged().flatMapLatest { savedAlbum ->
            if (!savedAlbum) {
                getTracksByPlaylist(playlistId)
            } else {
                combine(getTracksByPlaylist(playlistId), playlistDao.observeSavedAlbumSlots(playlistId).distinctUntilChanged()) { tracks, slots ->
                    com.stash.core.data.album.SavedAlbums.oneRowPerSong(tracks, slots)
                }.flowOn(Dispatchers.Default)
            }
        }

    override suspend fun hidePlaylist(playlistId: Long) {
        playlistDao.setUserHidden(playlistId, true)
        // A pasted Spotify album notes when: saved on Spotify after this, the sync brings it back.
        playlistDao.markPastedSpotifyAlbumRemoved(playlistId, System.currentTimeMillis())
    }

    override fun getShownTracksByPlaylist(playlistId: Long): Flow<List<Track>> =
        combine(getSongsByPlaylist(playlistId), streamingPreference.enabled, ownFileIndex()) { tracks, streamOnly, own ->
            if (streamOnly) tracks else tracks.filter { it.isDownloaded || own.standInFor(it) != null }
        }.let { shown -> if (ownFiles == null) shown else shown.flowOn(Dispatchers.Default) }

    private fun ownFileIndex(): Flow<com.stash.core.data.library.OwnFileIndex> =
        ownFiles?.index ?: kotlinx.coroutines.flow.flowOf(com.stash.core.data.library.OwnFileIndex.NONE)

    @OptIn(ExperimentalCoroutinesApi::class)
    override fun getAllPlaylists(): Flow<List<Playlist>> =
        // The one accessor behind Home and Library. Visibility is gated by
        // PlaylistDao.getAllVisible: sync-enabled, pinned, or holding something
        // playable — and "playable" follows the mode: in Stream only a streamable
        // track counts, in Download mode (which plays only what is on the phone,
        // 2026-10-29) a downloaded one does. (Hard-coded false from v0.9.30 emptied
        // Home for a fresh Stream only install, #477/#478; always true from
        // 2026-09-17 to 2026-10-29.)
        streamingPreference.enabled.flatMapLatest { streamOnly ->
            playlistDao.getAllVisible(includeStreamable = streamOnly)
        }.map { entities -> entities.map { it.toDomain() } }

    override fun getPlaylistsByType(type: com.stash.core.model.PlaylistType): Flow<List<Playlist>> =
        playlistDao.getByType(type).map { entities -> entities.map { it.toDomain() } }

    override fun observeLikeState(trackId: Long): Flow<com.stash.core.data.db.dao.TrackLikeState?> =
        trackDao.observeLikeState(trackId)

    override fun observeTrackById(trackId: Long): Flow<Track?> =
        trackDao.observeById(trackId).map { it?.toDomain() }

    override fun observeTrackByYoutubeId(youtubeId: String): Flow<Track?> =
        trackDao.observeByYoutubeId(youtubeId).map { it?.toDomain() }

    override fun observeDownloadStatus(trackId: Long): Flow<com.stash.core.model.DownloadStatus?> =
        downloadQueueDao.observeStatusForTrack(trackId).distinctUntilChanged()

    override fun observePlaylist(id: Long): Flow<Playlist?> =
        playlistDao.getByIdFlow(id).map { it?.toDomain() }

    override suspend fun getPlaylistWithTracks(id: Long): Playlist? {
        val result = playlistDao.getPlaylistWithTracks(id) ?: return null
        return result.playlist.toDomain().copy(
            tracks = result.tracks.map { it.toDomain() },
        )
    }

    // ── Mutations ───────────────────────────────────────────────────────

    override suspend fun recordPlay(trackId: Long) {
        trackDao.incrementPlayCount(trackId)
        trackDao.updateLastPlayed(trackId, System.currentTimeMillis())
    }

    override suspend fun insertTrack(track: Track): Long =
        trackDao.insert(track.toEntity())

    override suspend fun ensureTrackPersisted(track: Track): Long {
        // An All Songs file is not a library song. Saving one would give it a stream-only row
        // (or, by its words, adopt a library song of the same name), so a like, a download, a
        // block or a playlist save would land on something else. Refused: callers already turn a
        // throw into their "Couldn't ..." message.
        check(!track.isScannedSong) { "An All Songs file is never saved to the library" }
        track.soundCloudId?.let { id ->
            check(id.matches(Regex("[0-9]+"))) { "Invalid SoundCloud identity" }
            trackDao.findBySoundCloudId(id)?.let { return it.id }
            val (ct, ca) = blocklistGuard.canonicalWordsForSave(track.title, track.artist)
            return insertOrAdopt(track.toEntity().copy(id = 0, source = MusicSource.SOUNDCLOUD,
                youtubeId = null, spotifyUri = null, canonicalTitle = ct, canonicalArtist = ca, isStreamable = true))
        }
        check(track.source != MusicSource.SOUNDCLOUD) { "A SoundCloud track needs its upload id" }
        // Quick exit: real DB row already. Not for a synthetic stream id
        // (`videoId.hashCode().toLong()`, e.g. RadioStationGenerator): it is
        // positive half the time, and one equal to an unrelated row's id would
        // land the like / listen on that other song. It falls through to the
        // youtube_id lookup below instead.
        val syntheticId = !track.youtubeId.isNullOrBlank() && track.id == track.youtubeId.hashCode().toLong()
        if (track.id > 0L && !syntheticId) {
            val existing = trackDao.getById(track.id)
            if (existing != null) {
                backfillFrom(existing, track)
                return track.id
            }
            // A row merged into another (a duplicate the cleanup or the user merged) answers with
            // the row it went into, so a queue item that still holds its id saves no new row.
            trackDao.findMergedInto(track.id)?.let { survivor ->
                backfillFrom(survivor, track)
                return survivor.id
            }
        }

        // Dedup by every UNIQUE key — youtube_id, then spotify_uri — before the
        // canonical fuzzy match. Missing spotify_uri here used to be harmless
        // (REPLACE silently absorbed the collision by wiping the existing row);
        // now that insert ABORTs, an un-deduped spotify_uri would THROW, so a
        // Spotify track whose canonical identity drifted (feat./remaster tags)
        // must still resolve to its existing row by URI.
        // A merged-away id (track_aliases) finds the row it was merged into.
        val youtubeId = track.youtubeId
        if (!youtubeId.isNullOrBlank()) {
            trackDao.findByYoutubeIdOrAlias(youtubeId)?.let { existing ->
                backfillFrom(existing, track)
                return existing.id
            }
        }
        val spotifyUri = track.spotifyUri
        if (!spotifyUri.isNullOrBlank()) {
            trackDao.findBySpotifyUriOrAlias(spotifyUri)?.let { existing ->
                backfillFrom(existing, track)
                return existing.id
            }
        }
        // By words only under SameSongRule (no conflicting id, same version): the words are
        // loose, so "Song (Live)" or another upload of the song would otherwise take "Song".
        trackDao.findReusableByWords(
            title = track.title,
            artist = track.artist,
            youtubeId = track.youtubeId,
            spotifyUri = track.spotifyUri,
            forDownload = false,
        )?.let { existing ->
            // Matched by words, not by id: could still be a different recording (radio edit vs
            // album), and lossless trusts ISRC, so only duration is taken here.
            backfillFrom(existing, track, trustIsrc = false)
            return existing.id
        }

        // Insert a fresh stub — id = 0 so Room autogens. A like, a listen, a share: the user's own
        // save, so a blocked loose key keeps the strict words instead of hiding the new row.
        val (cTitle, cArtist) = blocklistGuard.canonicalWordsForSave(track.title, track.artist)
        return insertOrAdopt(
            track.toEntity().copy(
                id = 0L,
                canonicalTitle = cTitle,
                canonicalArtist = cArtist,
                isStreamable = true,
                // A YouTube stream is never saved as a Spotify song: Now Playing rebuilt every
                // stream as one (the default), and a like or a listen made it a green Spotify row.
                source = TrackSourceRule.honestSource(track.source, track.spotifyUri, track.youtubeId),
            )
        )
    }

    /**
     * Inserts [entity], or returns the row a concurrent caller inserted for
     * the same song first. The lookups above and this insert are not atomic:
     * ListeningRecorder recording a listen and a heart tap (or the queue's
     * identity pass) can persist the same streamed track at once, both miss,
     * and the second insert ABORTs on the UNIQUE youtube_id / spotify_uri
     * index. That SQLiteConstraintException used to escape — in
     * ListeningRecorder's handler-less scope it crashed the app and lost the
     * listen. The winner's row is the one we wanted, so adopt it; a conflict
     * with no such row is a real error and is rethrown.
     */
    private suspend fun insertOrAdopt(entity: com.stash.core.data.db.entity.TrackEntity): Long =
        try {
            trackDao.insert(entity)
        } catch (e: android.database.sqlite.SQLiteConstraintException) {
            val winner = entity.soundCloudId?.let { trackDao.findBySoundCloudId(it) }
                ?: entity.youtubeId?.takeIf { it.isNotBlank() }?.let { trackDao.findByYoutubeId(it) }
                ?: entity.spotifyUri?.takeIf { it.isNotBlank() }?.let { trackDao.findBySpotifyUri(it) }
            winner?.id ?: throw e
        }

    override suspend fun ensureExactTrackPersisted(track: com.stash.core.model.share.SharedTrack): Long {
        // Blank ids from a peer become null, so no row gets youtube_id = "" or "spotify:track:".
        val incoming = track.toTrack().let { t ->
            t.copy(
                youtubeId = t.youtubeId?.ifBlank { null },
                spotifyUri = track.spotifyId?.takeIf { it.isNotBlank() }?.let { "spotify:track:$it" },
                isrc = t.isrc?.ifBlank { null },
            )
        }
        val existing = incoming.youtubeId?.let { trackDao.findByYoutubeIdOrAlias(it) }
            ?: incoming.spotifyUri?.let { trackDao.findBySpotifyUriOrAlias(it) }
            ?: incoming.isrc?.let { trackDao.findByIsrc(it) }
        if (existing != null) {
            backfillFrom(existing, incoming) // an exact match is the same recording, so its ISRC is trusted
            return existing.id
        }
        // A Listen Together or hand-off song the user plays or keeps: a blocked loose key keeps
        // the strict words, so the new row isn't hidden and swept (canonicalWordsForSave).
        val (cTitle, cArtist) = blocklistGuard.canonicalWordsForSave(incoming.title, incoming.artist)
        return insertOrAdopt(
            incoming.toEntity().copy(
                id = 0L,
                canonicalTitle = cTitle,
                canonicalArtist = cArtist,
                isStreamable = true,
            ),
        )
    }

    /**
     * Fills a matched row's blanks from the incoming track. Album is deliberately not backfilled:
     * without album_artist it would split the Albums tab's (album, album_artist) grouping.
     */
    private suspend fun backfillFrom(existing: com.stash.core.data.db.entity.TrackEntity, incoming: Track, trustIsrc: Boolean = true) {
        if (existing.durationMs <= 0L && incoming.durationMs > 0L) trackDao.backfillDurationIfMissing(existing.id, incoming.durationMs)
        if (trustIsrc) incoming.isrc?.takeIf { it.isNotBlank() }?.let { trackDao.backfillIsrcIfMissing(existing.id, it) }
    }

    override suspend fun saveLengthIfMissing(trackId: Long, durationMs: Long) {
        if (trackId > 0L && durationMs > 0L) trackDao.backfillDurationIfMissing(trackId, durationMs)
    }

    override suspend fun deleteTrack(track: Track): Boolean {
        // An All Songs file is the user's own file outside Stash: never deleted from here.
        if (track.isScannedSong) return false
        // The user's own file only leaves the library. Any other: best-effort deletion, it may already be gone.
        if (track.source == MusicSource.DEVICE) {
            track.filePath?.let { com.stash.core.data.library.RemovedDeviceFiles.add(context, it) }
        } else {
            track.filePath?.let { deleteTrackAudio(track.id, it) }
        }
        // Album art lives in the app's own storage (internal only) but route it
        // through the same helper so a future SAF-backed art cache would
        // work without another code change. Not a cover another song still shows.
        track.albumArtPath?.let { deleteTrackArt(track.id, it) }
        trackDao.delete(track.toEntity())
        _trackDeletions.emit(track.id)
        return true
    }

    // ── User-initiated download / remove-download ─────────────────────
    //
    // These methods feed the same `download_queue` infrastructure that
    // sync uses, but mark `sync_id = null` so the rows land in the
    // discovery-worker partition. Removal nulls the file_path / flags
    // but keeps the row so the track remains streamable (Path A).

    override suspend fun downloadWaitReason(trackId: Long): com.stash.core.model.DownloadWaitReason? =
        downloadQueueDao.getByTrackId(trackId)
            ?.takeIf { it.status == com.stash.core.model.DownloadStatus.WAITING_FOR_LOSSLESS }
            ?.let { com.stash.core.model.DownloadWaitReason.fromCode(it.errorMessage) }

    override suspend fun queueDownload(trackId: Long): Boolean =
        requestDownload(trackId) == DownloadRequestResult.QUEUED

    override suspend fun requestDownload(trackId: Long): DownloadRequestResult {
        val entity = trackDao.getById(trackId) ?: return DownloadRequestResult.NOT_QUEUED
        if (entity.soundCloudPreview) return DownloadRequestResult.NOT_QUEUED
        if (entity.isDownloaded) return DownloadRequestResult.NOT_QUEUED

        // The song is already on the phone as another row (a hand download, or a copy synced from
        // the other service): a second download would only add a second file and a second row in
        // Downloads. The tap links that copy where a download of it would go, Your Downloads
        // (#761): told "Already on your phone", the user must not lose it when a mix it came
        // from rotates it out under Refresh. A playlist's Download switch and a sync link it
        // into their playlist instead (insertDownloadsForPlaylist, DiffWorker).
        libraryCopyFor(entity)?.let { copy ->
            android.util.Log.i("MusicRepository", "download of track $trackId skipped: already on the phone as track ${copy.id}")
            keepInYourDownloads(copy.id)
            return DownloadRequestResult.ALREADY_ON_PHONE
        }

        // #761: the song joins Your Downloads before anything downloads, the way Search links
        // before its file lands, so it is never a downloaded song in no playlist, which Refresh
        // cleanup deletes. Durable: Downloads › Clear history, which erases the queue row's
        // user_requested mark the sweep also spares, leaves the link. At the tap rather than
        // when the file lands, because only the tap knows it was the user's own choice (a Retry
        // or Library Health marks a sync's rows the same way). No link, no download: the user
        // taps again rather than getting a file that cleanup can take.
        if (!keepInYourDownloads(trackId)) return DownloadRequestResult.NOT_QUEUED

        // Reuse an existing queue row if there is one; otherwise insert a fresh
        // manual (discovery-partition) row. A manual tap is an explicit
        // "download this now", so a pre-existing non-terminal row must NOT make
        // this a silent no-op: previously a stuck sync row (streaming-mode
        // PENDING / deferred WAITING_FOR_LOSSLESS) made every already-synced
        // track report "Couldn't queue download". Reset the row to PENDING so it
        // downloads fresh. Either way the row is the user's own request
        // (user_requested), so a playlist's Download switch going off never
        // deletes it (#474). The reset is one write that reports a row the
        // leftover cleanup deleted after the read (#532): then a fresh row is filed.
        // A song downloading right now is left to finish (see requeueTappedRow).
        val existingId = downloadQueueDao.getByTrackId(trackId)?.id
        val reuse = existingId?.let { requeueTappedRow(it) }
        if (reuse == TapRequeue.DOWNLOADING) return DownloadRequestResult.QUEUED
        val queueId = existingId?.takeIf { reuse == TapRequeue.REQUEUED }
            ?: downloadQueueDao.insert(
                com.stash.core.data.db.entity.DownloadQueueEntity(
                    trackId = trackId,
                    syncId = null,
                    searchQuery = "${entity.artist} - ${entity.title}",
                    youtubeUrl = entity.youtubeId?.let { "https://music.youtube.com/watch?v=$it" },
                    userRequested = true,
                )
            )

        // Drive THIS row through TrackDownloadWorker single-track mode, which
        // downloads regardless of streaming mode and the sync/discovery
        // partition — unlike the chain/discovery drains, which skip in streaming
        // mode (the reason the stuck sync rows never drained). A tap also ends a Pause.
        clearDownloadPause()
        singleTrackDownloadEnqueuer.enqueue(queueId)
        return DownloadRequestResult.QUEUED
    }

    /**
     * [linkTrackToDownloadsMix], reporting failure instead of throwing: false (logged) when the
     * link couldn't be written, a song deleted meanwhile included. A tap's callers launch it
     * without a catch, so a throw here would crash the screen.
     */
    private suspend fun keepInYourDownloads(trackId: Long): Boolean =
        try {
            linkTrackToDownloadsMix(trackId)
            true
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            android.util.Log.w("MusicRepository", "Your Downloads: couldn't link track $trackId", e)
            false
        }

    /**
     * The phone's own copy of [entity]'s song in another row ([findLibraryCopy]), or null. A failed
     * lookup reads as none: the download goes ahead as before.
     */
    private suspend fun libraryCopyFor(entity: com.stash.core.data.db.entity.TrackEntity): com.stash.core.data.db.entity.TrackEntity? =
        try {
            trackDao.findLibraryCopy(
                title = entity.title,
                artist = entity.artist,
                durationMs = entity.durationMs,
                youtubeId = entity.youtubeId,
                soundCloudId = entity.soundCloudId,
                excludeTrackId = entity.id,
                explicit = entity.explicit,
            )
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            android.util.Log.w("MusicRepository", "library-copy lookup failed for track ${entity.id}", e)
            null
        }

    /** What a tap did with the song's existing queue row. */
    private enum class TapRequeue { DOWNLOADING, REQUEUED, GONE }

    /**
     * Resets a tapped song's queue row to PENDING, unless a job in this process
     * is downloading it right now. Resetting that one made the tap's own worker
     * cancel the live download and start over, and the running one, finding its
     * row moved, could stop early; so it only becomes the user's own request
     * ([DownloadQueueDao.markUserRequested]) and finishes. A row IN_PROGRESS with
     * no live job is stuck (the process died mid-download) and is reset as before.
     *
     * Under the job registry's claim lock: a worker claims and registers in one
     * step there, so no claim can land between the check and the reset.
     * [com.stash.core.data.sync.DownloadJobRegistry.isLive] is read first: it costs no query, and a song
     * no job holds is reset without one.
     */
    private suspend fun requeueTappedRow(queueId: Long): TapRequeue = downloadJobs.withClaimsHeld {
        when {
            downloadJobs.isLive(queueId) &&
                downloadQueueDao.getStatusById(queueId) == com.stash.core.model.DownloadStatus.IN_PROGRESS -> {
                downloadQueueDao.markUserRequested(queueId)
                TapRequeue.DOWNLOADING
            }
            downloadQueueDao.requeueForTap(queueId) == 1 -> TapRequeue.REQUEUED
            else -> TapRequeue.GONE
        }
    }

    override suspend fun removeDownload(trackId: Long) {
        val entity = trackDao.getById(trackId) ?: return
        // Not a download: there is nothing of Stash's to remove.
        if (entity.source == MusicSource.DEVICE) return
        entity.filePath?.let { deleteTrackAudio(trackId, it) }
        // Drop pending/in-flight queue entries so a fresh download can't
        // immediately repopulate the file we just removed.
        downloadQueueDao.deleteByTrackId(trackId)
        trackDao.clearDownloadState(trackId)
        // Deliberately no trackDeletions emit — the row is still alive.
        // ExoPlayer's open FD on the unlinked file keeps the currently-
        // playing track audible through track end (Unix semantics). The
        // next play picks up the streaming path naturally.
    }

    override suspend fun queueDownloadsForPlaylist(playlistId: Long, background: Boolean): Int {
        val queued = insertDownloadsForPlaylist(playlistId)
        if (queued > 0) startDiscoveryDrain(background)
        return queued
    }

    override suspend fun queueKeptPlaylists(manualSync: Boolean, runningSync: Long?): Int {
        // After every sync, in either mode: what stopped being wanted since the
        // last one (a song taken out of a kept playlist, say) goes now, not at
        // the next app start, which can be days away.
        dropLeftoverDownloads()
        // Every playlist's rows first, then one drain: a drain per playlist
        // would restart it each time and cancel the song in progress.
        val queued = playlistDao.getKeepOfflinePlaylistIds().sumOf { insertKeptPlaylist(it, runningSync) }
        // Nothing new still restarts a drain for songs already waiting, whose
        // run was cancelled or cut short. "Sync now" downloads on any network,
        // like that sync's own download step (SyncScheduler.triggerManualSync).
        if (queued > 0 || downloadQueueDao.hasPendingDiscoveryDownload()) {
            startDiscoveryDrain(background = true, anyNetwork = manualSync)
        }
        return queued
    }

    /**
     * Starts a drain when a download is waiting for one, and never otherwise:
     * the worker shows its notification before it looks at the queue, so an
     * empty start would flash it. The drain reads only rows the user asked for
     * (a tap, a kept playlist, a followed mix with Download on:
     * [com.stash.core.data.db.dao.DownloadQueueDao.pendingDiscoveryDownloads], #532),
     * so cold start calls this too: a run that was cancelled or cut short picks
     * up again under the background constraints. Waiting means PENDING: failed
     * songs retry when a drain runs for real work, not on their own at every start.
     *
     * Leftovers nobody asked for are dropped first, at cold start right after the
     * stale IN_PROGRESS reset, so none is left counted as queued.
     */
    override suspend fun resumeWaitingDownloads(tap: Boolean) {
        dropLeftoverDownloads()
        if (downloadQueueDao.hasPendingDiscoveryDownload()) startDiscoveryDrain(background = !tap)
    }

    /** See [startDiscoveryDrain]. Never fails the tap: the download it starts matters more. */
    private suspend fun clearDownloadPause() {
        val state = downloadQueueState ?: return
        try {
            if (state.isPaused()) state.setPaused(false)
            state.setStorageFull(false)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            android.util.Log.w("MusicRepository", "clearing the download pause failed", e)
        }
    }

    /**
     * Drops the download rows nobody asked for (#532): no drain takes them any
     * more, so they would sit in Downloads as queued forever. Never fails its
     * caller: the start that follows matters more than the cleanup.
     */
    private suspend fun dropLeftoverDownloads() {
        try {
            val dropped = downloadQueueDao.cancelLeftoverDiscoveryDownloads()
            if (dropped > 0) {
                android.util.Log.i("MusicRepository", "cancelled $dropped leftover download(s) nobody asked for")
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            android.util.Log.w("MusicRepository", "cancelling leftover downloads failed", e)
        }
    }

    /**
     * Starts the drain for the rows just queued. The unique work keeps only one
     * drain's constraints, so the two kinds of caller use different policies:
     *
     * - A tap wants the songs now, on any network, but never cancels a song in
     *   progress. With nothing downloading it takes over (REPLACE), a waiting
     *   background run's Wi-Fi rule included, cancelling nothing. With a song
     *   downloading it queues behind that run, unless one already waits there:
     *   the waiting run reads the queue when it starts.
     * - Background work downloads the way a sync does and never cancels the
     *   song in progress: it joins a drain that is waiting to start, or queues
     *   one behind the drain that is running. [anyNetwork] is "Sync now".
     *
     * One caller at a time ([DRAIN_START_LOCK]): a cold start and a sync can
     * both read "nothing waiting" at once, and both would enqueue.
     *
     * ponytail: a tap's drain takes every waiting row, background ones too, on
     * the tap's network. Keeping those back needs a per-row marker.
     */
    // internal, not private, only so MusicRepositoryDownloadSwitchRaceTest can stub it on a spy.
    internal suspend fun startDiscoveryDrain(background: Boolean, anyNetwork: Boolean = false) {
        if (!background) {
            // A tap asks for songs now: it ends a Pause (and an out-of-space hold), or the
            // drain it starts would see the pause and download nothing.
            clearDownloadPause()
            val constraints = constraintsForManualTrigger(downloadNetworkPreference.current())
            DRAIN_START_LOCK.withLock {
                val runs = WorkManager.getInstance(context)
                    .getWorkInfosForUniqueWorkFlow(DiscoveryDownloadWorker.UNIQUE_WORK_NAME).first()
                val policy = when {
                    runs.none { it.state == WorkInfo.State.RUNNING } -> ExistingWorkPolicy.REPLACE
                    runs.none { it.state == WorkInfo.State.ENQUEUED || it.state == WorkInfo.State.BLOCKED } ->
                        ExistingWorkPolicy.APPEND_OR_REPLACE
                    else -> return
                }
                DiscoveryDownloadWorker.enqueueOneTime(context, constraints, policy).await()
            }
            return
        }
        DRAIN_START_LOCK.withLock {
            val runs = WorkManager.getInstance(context)
                .getWorkInfosForUniqueWorkFlow(DiscoveryDownloadWorker.UNIQUE_WORK_NAME).first()
            // The Sync tab's "Wi-Fi only", exactly as SyncScheduler builds a sync's
            // own download step: never charging, which belongs to the recommendations
            // setting (DownloadNetworkMode), not to downloads. Read fresh every time:
            // a waiting run keeps the rule it was created with.
            val network = if (anyNetwork || !syncPreferencesManager.preferences.first().wifiOnly) {
                NetworkType.CONNECTED
            } else {
                NetworkType.UNMETERED
            }
            val running = runs.any { it.state == WorkInfo.State.RUNNING }
            val waiting = runs.filter { it.state == WorkInfo.State.ENQUEUED || it.state == WorkInfo.State.BLOCKED }
            val policy = when {
                // None waiting: start one, or queue it behind the running one,
                // whose snapshot of the queue is already taken.
                waiting.isEmpty() -> ExistingWorkPolicy.APPEND_OR_REPLACE
                // A waiting run reads the queue when it starts, so it takes these
                // rows too; stacking another would show the notification once per
                // run. Unless it waits for Wi-Fi this start doesn't need (Wi-Fi
                // only was turned off, or "Sync now"): with nothing running,
                // replacing it cancels nothing.
                !running && network == NetworkType.CONNECTED &&
                    waiting.any { it.constraints.requiredNetworkType == NetworkType.UNMETERED } ->
                    ExistingWorkPolicy.REPLACE
                else -> return
            }
            val constraints = Constraints.Builder()
                .setRequiredNetworkType(network)
                .setRequiresBatteryNotLow(true)
                .build()
            DiscoveryDownloadWorker.enqueueOneTime(context, constraints, policy).await()
        }
    }

    /**
     * Queue rows only, no drain: see [queueKeptPlaylists]. Returns rows queued.
     * [stillWanted] is asked again right before inserting: a kept playlist's
     * switch can go off while this checks each song (#474). [runningSync]: the
     * sync this pass belongs to, whose own Clear queue it must not undo; null
     * for the user's Download, which queues every missing song at once.
     */
    private suspend fun insertDownloadsForPlaylist(
        playlistId: Long,
        stillWanted: suspend () -> Boolean = { true },
        runningSync: Long? = null,
    ): Int {
        // Stream-only mode never runs the sync's download step, so songs an
        // earlier Download-mode sync queued would wait forever (and count as
        // handled below). Hand them to the drain this starts instead.
        val moved = if (streamingPreference.current()) downloadQueueDao.moveSyncRowsToDiscovery(playlistId) else 0
        val plan = planDownloads(playlistId, runningSync)
        if (plan.songs.isEmpty() && plan.copyLinks.isEmpty()) return moved
        if (!stillWanted()) return 0
        if (plan.copyLinks.isNotEmpty()) {
            playlistDao.insertCrossRefsIfAbsent(plan.copyLinks)
            playlistDao.updateTrackCount(playlistId, trackDao.countByPlaylist(playlistId, includeStreamable = true))
            android.util.Log.i("MusicRepository", "playlist $playlistId: ${plan.copyLinks.size} song(s) already on the phone, linked instead of downloaded")
        }
        val entries = plan.songs.map { entity ->
            com.stash.core.data.db.entity.DownloadQueueEntity(
                trackId = entity.id,
                syncId = null,
                searchQuery = "${entity.artist} - ${entity.title}",
                youtubeUrl = entity.youtubeId?.let { "https://music.youtube.com/watch?v=$it" },
            )
        }
        // Checked again, its stopped cancel dropped and its row filed in one transaction (queueSongs).
        val queued = if (entries.isEmpty()) 0 else downloadQueueDao.queueSongs(entries, runningSync)
        return moved + queued
    }

    /** What a Download on a playlist does now ([planDownloads]): the songs it queues, and the copies it links instead. */
    private class DownloadPlan(
        val songs: List<com.stash.core.data.db.entity.TrackEntity>,
        val copyLinks: List<com.stash.core.data.db.entity.PlaylistTrackCrossRef>,
    )

    /**
     * Which of [playlistId]'s songs a Download queues now, one rule for the queueing
     * ([insertDownloadsForPlaylist]) and the page's count ([countSongsToQueue]). Reads only.
     *
     * A match the user dismissed stays dismissed, a SoundCloud preview never downloads, and a song
     * with a row already queued, failed or cancelled on its own keeps that one row. That makes a
     * Download safe after every sync (#474) without re-trying the same unmatchable songs, or piling
     * duplicate rows into Failed downloads. A song Clear queue cancelled is queued again: Clear
     * queue stops an attempt, it doesn't keep the song out (DownloadQueueDao.KEPT_OUT_MARK); though
     * not by the sync it was cancelled during ([runningSync]).
     *
     * A song already on the phone as another row (a hand download, a copy synced from the other
     * service) is never downloaded a second time (a second file, a second row in Downloads). Its
     * copy is linked where the song sits, as the sync links its own (DiffWorker), unless it is a
     * member already or one the user took out (never brought back). The song's own row stays.
     *
     * With "Play my own files first" on, a song the listener has a file of is left out as well: that file plays. A
     * Download on the song itself still fetches it.
     *
     * Waits for the one-time pass over old cancels first ([com.stash.core.data.db.LoneCancelBackfill.ensureRan]):
     * queueing drops a song's unmarked cancel, so a lone one it hadn't marked yet would be lost.
     */
    private suspend fun planDownloads(playlistId: Long, runningSync: Long?): DownloadPlan {
        loneCancelBackfill?.ensureRan()
        val own = ownFiles?.current()
        val candidates = trackDao.getByPlaylist(playlistId, includeStreamable = true).first()
            .filter { !it.isDownloaded && !it.matchDismissed && !it.soundCloudPreview && own?.standInFor(it) == null }
        val leave = downloadQueueDao.songsToLeaveAlone(candidates.map { it.id }, runningSync)
        val open = candidates.filter { it.id !in leave }
        if (open.isEmpty()) return DownloadPlan(emptyList(), emptyList())

        // Where each song sits, and which songs the user took out, read once for the copies below.
        val memberships = playlistDao.getCrossRefsForPlaylist(playlistId).associateBy { it.trackId }
        // The phone's copies of these songs, read at once (libraryCopiesOf). A failed read reads as
        // none: the songs download as before.
        val copies = try {
            trackDao.libraryCopiesOf(open)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            android.util.Log.w("MusicRepository", "library-copy lookup failed for playlist $playlistId", e)
            emptyMap()
        }
        val copyLinks = linkedMapOf<Long, com.stash.core.data.db.entity.PlaylistTrackCrossRef>()
        val songs = open.filter { entity ->
            val copy = copies[entity.id] ?: return@filter true
            if (copy.id !in memberships) copyLinks.putIfAbsent(copy.id, copyLink(playlistId, copy.id, memberships[entity.id]))
            false
        }
        return DownloadPlan(songs, copyLinks.values.toList())
    }

    override suspend fun countSongsToQueue(playlistId: Long): Int =
        withContext(Dispatchers.IO) { planDownloads(playlistId, runningSync = null).songs.size }

    /**
     * The membership that puts [copyId] in [playlistId] where the song it stands for sits
     * ([song], that song's own membership), added the way the song was (by a sync or by the
     * user), so a Refresh sync treats both alike.
     */
    private fun copyLink(
        playlistId: Long,
        copyId: Long,
        song: com.stash.core.data.db.entity.PlaylistTrackCrossRef?,
    ): com.stash.core.data.db.entity.PlaylistTrackCrossRef = com.stash.core.data.db.entity.PlaylistTrackCrossRef(
        playlistId = playlistId,
        trackId = copyId,
        position = song?.position ?: 0,
        locallyAdded = song?.locallyAdded ?: false,
    )

    /**
     * A kept playlist's missing songs (#474), queued with [KEEP_OFFLINE_LOCK]
     * held and the switch read again right before inserting. An off that lands
     * while this checks each song wins (nothing is queued); one that lands
     * later waits for the lock, then deletes what this queued.
     */
    private suspend fun insertKeptPlaylist(playlistId: Long, runningSync: Long? = null): Int = KEEP_OFFLINE_LOCK.withLock {
        val kept: suspend () -> Boolean = { playlistDao.getById(playlistId)?.keepOffline == true }
        if (kept()) insertDownloadsForPlaylist(playlistId, stillWanted = kept, runningSync = runningSync) else 0
    }

    /** A kept playlist's missing songs, queued and started like a tap. Returns rows queued. */
    internal suspend fun queueKeptPlaylist(playlistId: Long): Int =
        insertKeptPlaylist(playlistId).also { if (it > 0) startDiscoveryDrain(background = false) }

    override suspend fun keepPlaylistsOffline(playlistIds: List<Long>) {
        if (playlistIds.isEmpty()) return
        playlistIds.forEach { playlistDao.setKeepOffline(it, true) }
        // Every playlist's rows first, then one drain, started like a tap: a drain per playlist
        // would restart it each time and cancel the song in progress (as queueKeptPlaylists says).
        val queued = playlistIds.sumOf { insertKeptPlaylist(it) }
        if (queued > 0) startDiscoveryDrain(background = false)
    }

    override suspend fun setPlaylistDownload(playlistId: Long, on: Boolean): Int {
        // The switch itself is written first, outside the lock, so a flip lands
        // at once, even while an earlier one is still queueing: that one reads
        // it again before inserting. The last position wins.
        playlistDao.setKeepOffline(playlistId, on)
        if (on) return queueKeptPlaylist(playlistId)
        KEEP_OFFLINE_LOCK.withLock {
            // Off stops what hasn't started: the songs still waiting go (a song
            // running now finishes). Songs already downloaded stay (owner's call).
            downloadQueueDao.cancelWaitingForPlaylist(playlistId)
            if (!streamingPreference.current()) {
                // Download mode: a synced playlist downloads through sync, so off
                // has to turn that off too, exactly as the Sync tab's switch does:
                // sync off, then drop sync-queued songs no synced playlist wants.
                // No Home unpin.
                playlistDao.setSyncEnabled(playlistId, false)
                downloadQueueDao.cancelDownloadsWithNoEnabledPlaylist()
            }
        }
        return 0
    }

    /** A playlist kept on the phone (#474) downloads what the user adds to it. Never fails the add. */
    private suspend fun queueIfKeptOffline(playlistId: Long) {
        try {
            if (playlistDao.getById(playlistId)?.keepOffline == true) queueKeptPlaylist(playlistId)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            android.util.Log.w("MusicRepository", "queueIfKeptOffline: playlist $playlistId failed", e)
        }
    }

    override suspend fun removeDownloadsForPlaylist(playlistId: Long): Int {
        val tracks = trackDao.getByPlaylist(playlistId, includeStreamable = true)
            .first()
        val downloaded = tracks.filter { it.isDownloaded && it.source != MusicSource.DEVICE }
        for (entity in downloaded) {
            // Two of the playlist's songs on one file: it goes with the second,
            // once the first's row no longer records it.
            entity.filePath?.let { deleteTrackAudio(entity.id, it) }
            downloadQueueDao.deleteByTrackId(entity.id)
            trackDao.clearDownloadState(entity.id)
        }
        return downloaded.size
    }

    override suspend fun removePlaylist(playlist: Playlist) {
        takeDownSharedLinkIfOwned(playlist.id)
        // A playlist that downloads its songs takes its downloads that haven't started
        // with it, now (#532): the queue has no link to playlists, and an unfollowed mix
        // still downloading would otherwise leave its songs listed as queued until the
        // next cleanup. Under the switch's lock, so a kept playlist's queueing can't add
        // rows between the two.
        KEEP_OFFLINE_LOCK.withLock {
            if (downloadsItsSongs(playlist.id)) downloadQueueDao.cancelWaitingForPlaylist(playlist.id)
            // "Its songs stay", the dialog says: but the delete takes the playlist's song links
            // with it (CASCADE), and a downloaded song left in no playlist is what the orphan
            // sweep deletes under Refresh. Those go to Your Downloads first, as Search downloads do.
            if (playlist.sourceId != YourDownloadsPlaylist.SOURCE_ID) {
                linkTracksToDownloadsMix(trackDao.downloadedSongsOnlyIn(playlist.id))
            }
            playlistDao.delete(playlist.toEntity())
        }
    }

    /** [linkTrackToDownloadsMix] for many songs, counting Your Downloads once at the end. */
    private suspend fun linkTracksToDownloadsMix(trackIds: List<Long>) {
        var playlistId: Long? = null
        trackIds.forEach { trackId ->
            try {
                playlistId = playlistDao.ensurePlaylistAndActiveCrossRef(downloadsMixEntity(), trackId)
            } catch (e: android.database.sqlite.SQLiteConstraintException) {
                // The song was deleted meanwhile (a sync, a delete): nothing left to keep.
                android.util.Log.w("MusicRepository", "Your Downloads: track $trackId raced a delete", e)
            }
        }
        playlistId?.let { id ->
            playlistDao.updateTrackCount(id, trackDao.countByPlaylist(id, includeStreamable = true))
        }
    }

    override suspend fun keepUnlistedInYourDownloads(trackIds: List<Long>): Int {
        val unlisted = trackIds.distinct().chunkedForBind { trackDao.idsInNoPlaylistRaw(it) }
        if (unlisted.isNotEmpty()) linkTracksToDownloadsMix(unlisted)
        return unlisted.size
    }

    /**
     * Whether [playlistId]'s own switch downloads its songs (#474): kept on the phone, or a
     * followed mix with "Download this mix" on. Only then does removing it cancel anything
     * (#532): removing any other playlist changes nothing the user asked for, and cancelling
     * there deleted failed taps from before v0.9.110 that the leftover cleanup keeps for their
     * Retry. A followed mix is told by its source id, not its follow: unfollow deletes the
     * follow before the playlist. Read from the database: the caller's copy can be stale.
     */
    private suspend fun downloadsItsSongs(playlistId: Long): Boolean {
        val playlist = playlistDao.getById(playlistId) ?: return false
        return playlist.keepOffline || (playlist.syncEnabled && playlist.sourceId.startsWith("share:"))
    }

    /**
     * The shared_mixes row (and its edit key) cascades away with the playlist, so an owned, still
     * active share must queue its server DELETE first or the link stays live forever. Followers
     * never qualify: unfollowing must not take the owner's mix down.
     */
    private suspend fun takeDownSharedLinkIfOwned(playlistId: Long) {
        val row = sharedMixDao.forPlaylist(playlistId) ?: return
        val key = row.editKey ?: return
        if (row.role == com.stash.core.data.db.entity.SharedMixEntity.ROLE_OWNER &&
            row.status == com.stash.core.data.db.entity.SharedMixEntity.STATUS_ACTIVE
        ) {
            com.stash.core.data.share.SharedMixUnshareWorker.enqueue(context, row.shareId, key)
        }
    }

    override suspend fun updatePlaylistArtUrl(playlistId: Long, artUrl: String?) {
        // The picture file the cover named before goes with the change (a pick, a removal), unless it is the new one.
        val old = playlistDao.swapArtUrl(playlistId, artUrl)
        com.stash.core.data.db.PlaylistCoverFiles.deleteIfOwn(old, artUrl)
    }

    override suspend fun setPlaylistPinned(playlistId: Long, pinned: Boolean) {
        playlistDao.setPinned(playlistId, pinned)
    }

    override suspend fun setPlaylistPinnedToHome(playlistId: Long, pinnedAt: Long?) {
        playlistDao.setPinnedToHome(playlistId, pinnedAt)
    }

    override suspend fun setMixFavorite(playlistId: Long, favorite: Boolean) {
        playlistDao.setHomeVisibility(
            playlistId,
            hidden = false,
            pinnedAt = if (favorite) System.currentTimeMillis() else null,
        )
    }

    // ── Custom playlist management ──────────────────────────────────────

    override suspend fun createPlaylist(name: String): Long {
        val entity = com.stash.core.data.db.entity.PlaylistEntity(
            name = name,
            source = com.stash.core.model.MusicSource.BOTH,
            sourceId = "custom_${java.util.UUID.randomUUID()}",
            type = com.stash.core.model.PlaylistType.CUSTOM,
            isActive = true,
            syncEnabled = true,
        )
        return playlistDao.insert(entity)
    }

    override suspend fun renamePlaylist(playlistId: Long, name: String): Boolean {
        val wanted = name.trim()
        val playlist = playlistDao.getById(playlistId) ?: return false
        if (wanted.isEmpty() || !OwnPlaylists.canRename(playlist.type, playlist.source, playlist.sourceId)) return false
        val shared = sharedMixDao.forPlaylist(playlistId)
        // An active follow is named by its owner: their next version would write the old name back.
        if (shared?.role == com.stash.core.data.db.entity.SharedMixEntity.ROLE_FOLLOWER &&
            shared.status == com.stash.core.data.db.entity.SharedMixEntity.STATUS_ACTIVE
        ) {
            return false
        }
        if (playlist.name == wanted) return true
        playlistDao.updateName(playlistId, wanted)
        if (shared?.role == com.stash.core.data.db.entity.SharedMixEntity.ROLE_OWNER && shared.name == playlist.name.trim()) {
            sharedMixDao.renameOwned(playlistId, wanted)
            com.stash.core.data.share.SharedMixPublishWorker.enqueue(context, delaySeconds = 30)
        }
        return true
    }

    override suspend fun ensureCustomPlaylist(name: String, sourceId: String, artUrl: String?): Long =
        playlistDao.ensurePlaylist(
            com.stash.core.data.db.entity.PlaylistEntity(
                name = name,
                source = com.stash.core.model.MusicSource.BOTH,
                sourceId = sourceId,
                type = com.stash.core.model.PlaylistType.CUSTOM,
                isActive = true,
                syncEnabled = true,
                artUrl = artUrl,
            ),
        )

    override suspend fun addTrackToPlaylist(trackId: Long, playlistId: Long) {
        insertIntoPlaylist(trackId, playlistId)
        queueIfKeptOffline(playlistId)
    }

    /** One add, without the keep-offline queue, so a batch queues once at the end. */
    private suspend fun insertIntoPlaylist(trackId: Long, playlistId: Long) {
        // Issue #114: this previously inserted the cross-ref unconditionally
        // and crashed the app with SQLITE_CONSTRAINT_FOREIGNKEY when either
        // parent row was missing (track orphaned by cleanup, playlist deleted
        // by a parallel REFRESH-mode sync, stale UI cache after re-sync, etc.).
        // Defensive pre-check + try/catch so the crash becomes a logged no-op
        // and the user can keep using the app.
        val trackExists = trackDao.getById(trackId) != null
        val playlistExists = playlistDao.getById(playlistId) != null
        if (!trackExists || !playlistExists) {
            android.util.Log.w(
                "MusicRepository",
                "addTrackToPlaylist: skipping insert — trackExists=$trackExists " +
                    "(id=$trackId), playlistExists=$playlistExists (id=$playlistId)",
            )
            return
        }
        val position = playlistDao.getNextPosition(playlistId)
        try {
            playlistDao.insertCrossRef(
                com.stash.core.data.db.entity.PlaylistTrackCrossRef(
                    playlistId = playlistId,
                    trackId = trackId,
                    position = position,
                    // v0.9.23: mark as user-added so REFRESH-mode sync of
                    // imported Spotify / YT Music playlists doesn't wipe it.
                    // See issue #42.
                    locallyAdded = true,
                )
            )
        } catch (e: android.database.sqlite.SQLiteConstraintException) {
            // Pre-check raced with a delete (orphan cleanup, sync REFRESH, blocklist).
            // The user-visible effect is the same as a missing-parent no-op: the
            // tap appears to do nothing, but the app stays alive.
            android.util.Log.w(
                "MusicRepository",
                "addTrackToPlaylist: FK constraint failed after pre-check " +
                    "(trackId=$trackId, playlistId=$playlistId) — likely race with delete",
                e,
            )
            return
        }
        afterMembersAdded(playlistId)
    }

    /** Recount the badge and republish an owned shared mix, once per add or batch. */
    private suspend fun afterMembersAdded(playlistId: Long) {
        // v0.9.37 — count downloaded + streamable. Stream-only tracks
        // (e.g. Liked Songs added from the Now Playing heart on a
        // streaming track) are first-class playlist members under the
        // streaming-engine model and must be reflected in the badge,
        // or the Library card lies ("1 tracks" but the detail shows 4).
        playlistDao.updateTrackCount(playlistId, trackDao.countByPlaylist(playlistId, includeStreamable = true))
        if (sharedMixDao.forPlaylist(playlistId)?.role == com.stash.core.data.db.entity.SharedMixEntity.ROLE_OWNER) {
            com.stash.core.data.share.SharedMixPublishWorker.enqueue(context, delaySeconds = 30)
        }
    }

    /**
     * Adds a multi-select batch with one write and one recount.
     *
     * This used to run the single-add path per song: an autocommit (each one
     * re-running every observing Flow — Home, the open playlist) and a full
     * reload of the playlist just to take its size, so 1,000 songs cost ~2,000
     * writes and ~500k row loads. Now each id is still checked on its own (a
     * missing or failing track is skipped and logged, never fatal), but the
     * survivors go in as one insert at consecutive positions, then the badge
     * is recounted once.
     */
    override suspend fun addTracksToPlaylist(trackIds: List<Long>, playlistId: Long) {
        // ponytail: no app-wide scope exists, so NonCancellable keeps the batch alive.
        withContext(NonCancellable) {
            if (playlistDao.getById(playlistId) == null) {
                android.util.Log.w("MusicRepository", "addTracksToPlaylist: playlist $playlistId is gone")
                return@withContext
            }
            val present = trackIds.filter { id ->
                runCatching { trackDao.getById(id) != null }
                    .onFailure { e -> android.util.Log.w("MusicRepository", "addTracksToPlaylist: track $id failed", e) }
                    .getOrDefault(false)
            }
            // Callers launch this unguarded in viewModelScope, so like the old
            // per-song loop it logs a failed write instead of throwing.
            if (present.isNotEmpty()) {
                try {
                    insertBatch(present, playlistId)
                    afterMembersAdded(playlistId)
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    android.util.Log.w("MusicRepository", "addTracksToPlaylist: batch into $playlistId failed", e)
                }
            }
            queueIfKeptOffline(playlistId)
        }
    }

    /** One insert of [trackIds] at consecutive positions after the playlist's last member. */
    private suspend fun insertBatch(trackIds: List<Long>, playlistId: Long) {
        val start = playlistDao.getNextPosition(playlistId)
        val refs = trackIds.mapIndexed { i, id ->
            com.stash.core.data.db.entity.PlaylistTrackCrossRef(
                playlistId = playlistId,
                trackId = id,
                position = start + i,
                // Issue #42: user-added, so a REFRESH sync keeps it.
                locallyAdded = true,
            )
        }
        try {
            playlistDao.insertAllCrossRefs(refs)
        } catch (batchFailure: android.database.sqlite.SQLiteConstraintException) {
            // A track or the playlist was deleted after the checks (orphan
            // cleanup, REFRESH sync, blocklist) and the single insert rolled
            // back as a whole: save the rest one by one.
            android.util.Log.w("MusicRepository", "addTracksToPlaylist: batch insert raced a delete", batchFailure)
            refs.forEach { ref ->
                try {
                    playlistDao.insertCrossRef(ref)
                } catch (e: android.database.sqlite.SQLiteConstraintException) {
                    android.util.Log.w("MusicRepository", "addTracksToPlaylist: track ${ref.trackId} raced a delete", e)
                }
            }
        }
    }

    // Queues through addTracksToPlaylist (a brand-new playlist is never kept offline, so it's a no-op today).
    override suspend fun createPlaylistWithTracks(name: String, trackIds: List<Long>): Long =
        withContext(NonCancellable) { createPlaylist(name).also { addTracksToPlaylist(trackIds, it) } }

    override suspend fun ensureDownloadsMixSeeded(): Long {
        return playlistDao.ensurePlaylist(downloadsMixEntity())
    }

    override suspend fun linkTrackToDownloadsMix(trackId: Long) {
        val playlistId = playlistDao.ensurePlaylistAndActiveCrossRef(
            playlist = downloadsMixEntity(),
            trackId = trackId,
        )
        // A COUNT, not a load of every member: a multi-select Download of N songs links N
        // times, and loading Your Downloads each time grew with every song it added.
        playlistDao.updateTrackCount(playlistId, trackDao.countByPlaylist(playlistId, includeStreamable = true))
    }

    private fun downloadsMixEntity() = YourDownloadsPlaylist.entity()

    override suspend fun removeTrackFromPlaylist(trackId: Long, playlistId: Long) {
        playlistDao.softDeleteTrackFromPlaylist(playlistId, trackId)
        // v0.9.37 — count downloaded + streamable. Stream-only tracks
        // (e.g. Liked Songs added from the Now Playing heart on a
        // streaming track) are first-class playlist members under the
        // streaming-engine model and must be reflected in the badge,
        // or the Library card lies ("1 tracks" but the detail shows 4).
        val count = trackDao.getByPlaylist(playlistId, includeStreamable = true).first().size
        playlistDao.updateTrackCount(playlistId, count)
        if (sharedMixDao.forPlaylist(playlistId)?.role == com.stash.core.data.db.entity.SharedMixEntity.ROLE_OWNER) {
            com.stash.core.data.share.SharedMixPublishWorker.enqueue(context, delaySeconds = 30)
        }
    }

    override fun getUserCreatedPlaylists(): Flow<List<com.stash.core.model.Playlist>> =
        playlistDao.getUserCreatedPlaylists().map { entities -> entities.map { it.toDomain() } }

    override fun getPickablePlaylists(): Flow<List<com.stash.core.model.Playlist>> =
        playlistDao.getPickablePlaylists().map { entities -> entities.map { it.toDomain() } }

    // ── Unmatched tracks ────────────────────────────────────────────────

    override fun getUnmatchedTracks(): Flow<List<com.stash.core.data.db.dao.UnmatchedTrackView>> =
        downloadQueueDao.getUnmatchedTracks()

    override fun getUnmatchedCount(): Flow<Int> =
        downloadQueueDao.getUnmatchedCount()

    override suspend fun dismissMatch(trackId: Long) {
        trackDao.dismissMatch(trackId)
        downloadQueueDao.deleteByTrackId(trackId)
    }

    // ── Wrong-match flagging ────────────────────────────────────────────

    override suspend fun setMatchFlagged(trackId: Long, flagged: Boolean) {
        trackDao.updateMatchFlagged(trackId, flagged)
    }

    override fun getFlaggedTracks(): Flow<List<com.stash.core.data.db.entity.TrackEntity>> =
        trackDao.getFlaggedTracks()

    override fun getFlaggedCount(): Flow<Int> =
        trackDao.getFlaggedCount()

    // ── Blacklist + cascade deletion ────────────────────────────────────

    override suspend fun removeTrackFromPlaylistAndMaybeDelete(
        trackId: Long,
        fromPlaylistId: Long,
        alsoBlacklist: Boolean,
    ): MusicRepository.CascadeRemovalSummary =
        removeAndMaybeDelete(trackId, fromPlaylistId, alsoBlacklist, withItsPlaylist = false).also {
            // Every path detaches the track, so the Library card's count must follow.
            // A block also recounts every other playlist that held it (BlocklistGuard.block).
            val count = trackDao.getByPlaylist(fromPlaylistId, includeStreamable = true).first().size
            playlistDao.updateTrackCount(fromPlaylistId, count)
        }

    private suspend fun removeAndMaybeDelete(
        trackId: Long,
        fromPlaylistId: Long,
        alsoBlacklist: Boolean,
        withItsPlaylist: Boolean,
    ): MusicRepository.CascadeRemovalSummary {
        // Shared mixes (spec §5): at the top, before the early returns below. The job waits 30 s.
        if (sharedMixDao.forPlaylist(fromPlaylistId)?.role == com.stash.core.data.db.entity.SharedMixEntity.ROLE_OWNER) {
            com.stash.core.data.share.SharedMixPublishWorker.enqueue(context, delaySeconds = 30)
        }
        // v0.9.15: explicit-block override. If the user picked this very song and
        // ticked "Block this track" on the delete dialog, that intent always wins —
        // we tear down the file + every cross-ref + insert the blocklist entry,
        // even if the track is in Liked Songs or another playlist, and the dialog
        // says so. An explicit block should never silently no-op.
        // A song that only goes along with its deleted playlist isn't picked: that
        // dialog promises that songs also in Liked Songs or another playlist stay,
        // so it passes the two steps below first, and is blocked in step 4.
        if (alsoBlacklist && !withItsPlaylist) {
            val track = trackDao.getById(trackId) ?: return MusicRepository.CascadeRemovalSummary(
                deleted = 0, keptProtected = 0, keptElsewhere = 0, blacklisted = 0,
            )
            return blockForGood(track)
        }

        // Step 1: always detach from the target playlist.
        playlistDao.removeTrackFromPlaylist(fromPlaylistId, trackId)

        // Step 2: protected-playlist escape hatch. Liked Songs and in-app
        // custom playlists count as user-curated data — we refuse to let a
        // cascade from elsewhere destroy them.
        if (trackDao.isTrackInProtectedPlaylist(trackId)) {
            return MusicRepository.CascadeRemovalSummary(
                deleted = 0,
                keptProtected = 1,
                keptElsewhere = 0,
                blacklisted = 0,
            )
        }

        // Step 3: another non-protected playlist still claims it. Keep.
        val otherClaims = trackDao.countOtherPlaylistsClaimingTrack(
            trackId = trackId,
            excludePlaylistId = fromPlaylistId,
        )
        if (otherClaims > 0) {
            return MusicRepository.CascadeRemovalSummary(
                deleted = 0,
                keptProtected = 0,
                keptElsewhere = 1,
                blacklisted = 0,
            )
        }

        // Step 4: nothing else claims the track. Hard delete the row + file.
        val track = trackDao.getById(trackId) ?: return MusicRepository.CascadeRemovalSummary(
            deleted = 0, keptProtected = 0, keptElsewhere = 0, blacklisted = 0,
        )
        // Not blocked when another row of the song stays in Liked Songs or a playlist: the
        // block goes by the song's words, so it would hide that one and sync it away too.
        if (alsoBlacklist && !blocklistGuard.reachesSongInAnotherPlaylist(track, fromPlaylistId)) {
            return blockForGood(track)
        }
        // The user's own file stays in the library when its playlist goes.
        if (track.source == MusicSource.DEVICE) return MusicRepository.CascadeRemovalSummary(
            deleted = 0, keptProtected = 0, keptElsewhere = 1, blacklisted = 0,
        )
        track.filePath?.let { deleteTrackAudio(trackId, it) }
        track.albumArtPath?.let { deleteTrackArt(trackId, it) }
        trackDao.delete(track)
        _trackDeletions.emit(trackId)
        return MusicRepository.CascadeRemovalSummary(
            deleted = 1, keptProtected = 0, keptElsewhere = 0, blacklisted = 0,
        )
    }

    /** Blocks [track], which takes it out of every playlist and deletes its row and file ([BlocklistGuard.block]). */
    private suspend fun blockForGood(track: com.stash.core.data.db.entity.TrackEntity): MusicRepository.CascadeRemovalSummary {
        blocklistGuard.block(track, com.stash.core.data.blocklist.BlockSource.PLAYLIST_DELETE)
        _trackDeletions.emit(track.id)
        return MusicRepository.CascadeRemovalSummary(
            deleted = 1, keptProtected = 0, keptElsewhere = 0, blacklisted = 1,
        )
    }

    /**
     * Runs to the end even when its caller is cancelled (a screen closed mid-delete), as the other long
     * batches here do: the playlist is hidden first, so a cut-short cascade would leave it hidden and
     * half-emptied, beyond a retry. A process death is finished by [finishInterruptedPlaylistDeletes] at
     * the next launch; a cascade that fails shows the playlist again (last look L-N1).
     */
    override suspend fun deletePlaylistWithCascade(
        playlistId: Long,
        alsoBlacklist: Boolean,
    ): MusicRepository.CascadeRemovalSummary = withContext(NonCancellable + Dispatchers.IO) {
        recordDeleteStarted(playlistId, alsoBlacklist)
        try {
            cascadeDelete(playlistId, alsoBlacklist).also { deleteJournal.edit().remove(playlistId.toString()).commit() }
        } catch (e: Exception) {
            runCatching { playlistDao.setActiveById(playlistId, true) }
            deleteJournal.edit().remove(playlistId.toString()).commit()
            throw e
        }
    }

    override suspend fun deleteMix(playlistId: Long): Unit = withContext(NonCancellable + Dispatchers.IO) {
        val playlist = playlistDao.getById(playlistId) ?: return@withContext
        // Read before the playlist goes: that clears the recipe's link to it (SET NULL).
        val recipe = stashMixRecipeDao.findByPlaylistId(playlistId)
        removePlaylist(playlist.toDomain())
        if (recipe == null || recipe.isBuiltin) return@withContext
        // Downloads among the songs the mix found and later swapped out can be in no playlist: only the recipe's finds spare
        // them from the orphan sweep, and those go with the recipe (CASCADE).
        keepUnlistedInYourDownloads(discoveryQueueDao.getDoneTrackIdsForRecipe(recipe.id, limit = Int.MAX_VALUE))
        stashMixRecipeDao.deleteCustom(recipe.id)
    }

    /**
     * Playlist deletes started and not finished: id → alsoBlacklist. One for each library ([LibrarySwaps]): a restore gives the
     * id to another playlist, and that one must not be deleted for it, with its songs' files.
     */
    private val deleteJournal by lazy {
        context.getSharedPreferences(LibrarySwaps.nameFor(context, DELETE_JOURNAL), Context.MODE_PRIVATE)
    }

    /** Notes a delete about to start, so a process death mid-cascade is finished at the next launch. */
    internal fun recordDeleteStarted(playlistId: Long, alsoBlacklist: Boolean) {
        deleteJournal.edit().putBoolean(playlistId.toString(), alsoBlacklist).commit()
    }

    /**
     * At launch: finishes every playlist delete the process died in the middle of (its playlist hidden,
     * part of its songs unlinked). Other hidden playlists (a mix switched off) aren't touched. Returns how
     * many were finished.
     */
    suspend fun finishInterruptedPlaylistDeletes(): Int = withContext(Dispatchers.IO) {
        LibrarySwaps.formerNames(context, DELETE_JOURNAL).forEach(context::deleteSharedPreferences)
        var done = 0
        for ((key, value) in deleteJournal.all) {
            val id = key.toLongOrNull()
            val playlist = id?.let { playlistDao.getById(it) }
            if (playlist == null) {
                deleteJournal.edit().remove(key).commit()
                continue
            }
            val alsoBlacklist = value as? Boolean ?: false
            if (playlist.type == com.stash.core.model.PlaylistType.STASH_MIX && !alsoBlacklist) {
                // Home's Delete mix up to 0.9.129, which took the songs too: the ones it hadn't reached stay ([deleteMix]).
                deleteMix(playlist.id)
                deleteJournal.edit().remove(key).commit()
            } else {
                deletePlaylistWithCascade(playlist.id, alsoBlacklist)
            }
            done++
        }
        done
    }

    private suspend fun cascadeDelete(
        playlistId: Long,
        alsoBlacklist: Boolean,
    ): MusicRepository.CascadeRemovalSummary {
        // Snapshot the track list BEFORE any mutation — iterating a live
        // Flow while deleting would race with cascades.
        val trackIds = playlistDao.getPlaylistWithTracks(playlistId)?.tracks
            ?.map { it.id }
            ?: emptyList()
        // Its downloads that haven't started go now, as in removePlaylist (#532). Before
        // the loop, which unlinks each song: a song kept by another playlist keeps its row.
        // Switched off first, under the switch's lock: a sync's sweep (queueKeptPlaylists)
        // reads the switch again inside that lock, so during the loop it can't queue the
        // songs not unlinked yet, which would outlive the playlist.
        KEEP_OFFLINE_LOCK.withLock {
            if (downloadsItsSongs(playlistId)) {
                playlistDao.setKeepOffline(playlistId, false)
                downloadQueueDao.cancelWaitingForPlaylist(playlistId)
            }
        }

        // Hidden before the first song is unlinked: a mirror run landing during a long cascade
        // then sees the playlist gone, never a shorter list to send (final check F-N3).
        playlistDao.setActiveById(playlistId, false)

        var deleted = 0
        var keptProtected = 0
        var keptElsewhere = 0
        var blacklisted = 0

        for (id in trackIds) {
            // The playlist is deleted below, so skip the per-track recount.
            val result = removeAndMaybeDelete(
                trackId = id,
                fromPlaylistId = playlistId,
                alsoBlacklist = alsoBlacklist,
                withItsPlaylist = true,
            )
            deleted += result.deleted
            keptProtected += result.keptProtected
            keptElsewhere += result.keptElsewhere
            blacklisted += result.blacklisted
        }

        // Finally remove the playlist itself. playlist_tracks rows for it
        // have already been handled per-track above; this just clears the
        // container row. Uses the existing remove path for consistency.
        playlistDao.getById(playlistId)?.let {
            takeDownSharedLinkIfOwned(playlistId)
            playlistDao.delete(it)
        }

        return MusicRepository.CascadeRemovalSummary(
            deleted = deleted,
            keptProtected = keptProtected,
            keptElsewhere = keptElsewhere,
            blacklisted = blacklisted,
        )
    }

    override suspend fun isTrackProtectedExcluding(
        trackId: Long,
        excludePlaylistId: Long,
    ): Boolean = trackDao.isTrackInProtectedPlaylistExcluding(trackId, excludePlaylistId)

    override suspend fun blacklistTrack(trackId: Long) {
        // v0.9.15: Delegate to BlocklistGuard for the atomic transaction
        // (insert blocklist row + delete playlist_tracks + delete queue
        // rows + delete tracks row + delete files). Identity-keyed so a
        // re-like on a different source can't resurrect the track.
        val track = trackDao.getById(trackId) ?: return
        blocklistGuard.block(track, com.stash.core.data.blocklist.BlockSource.OTHER)
        _trackDeletions.emit(trackId)
    }

    override suspend fun unblacklistTrack(trackId: Long) {
        // v0.9.15: After Phase 3 ships, the tracks row is gone for blocked
        // identities so this getById returns null. Settings UI should call
        // BlocklistGuard.unblock(canonicalKey) directly going forward; this
        // method exists only for backward-compat with any pre-rebind caller.
        val track = trackDao.getById(trackId) ?: return
        val key = com.stash.core.data.blocklist.BlocklistKey.of(
            artist = com.stash.core.data.library.FirstNames.artistOf(track),
            title = com.stash.core.data.library.FirstNames.titleOf(track),
            matcher = trackMatcher,
        )
        blocklistGuard.unblock(key)
    }

    // ── Streaming engine ────────────────────────────────────────────────

    override suspend fun applyStreamingMode(enabled: Boolean) {
        // v0.9.30 Path A: Library is downloaded-only regardless of toggle.
        // The pref only gates search-tap streaming behaviour, so the
        // orchestrator collapses to a single pref write.
        streamingPreference.setEnabled(enabled)
    }

    // ── Sync history ────────────────────────────────────────────────────

    override suspend fun getLatestSync(): SyncHistoryEntity? =
        syncHistoryDao.getLatest()

    override fun observeLatestSync(): Flow<SyncHistoryEntity?> =
        syncHistoryDao.observeLatest()

    override fun getAllSyncHistory(): Flow<List<SyncHistoryEntity>> =
        syncHistoryDao.observeAll()

    // ── Download queue cleanup ────────────────────────────────────────────

    override suspend fun cancelPendingDownloadsForSource(source: String): Int {
        val cancelled = downloadQueueDao.cancelDownloadsForSource(source)
        if (cancelled > 0) {
            android.util.Log.i("StashMigrations", "Cancelled $cancelled pending downloads for disconnected source: $source")
        }
        return cancelled
    }

    // ── Cleanup ──────────────────────────────────────────────────────────

    override suspend fun cleanOrphanedMixTracks(): Int {
        // ACCUMULATE = never auto-delete. While any account that counts
        // accumulates (signed in, or its playlists still here; see anyAccumulate),
        // the library is append-only — a deselected playlist, a rotated mix, or a
        // disconnected source must not delete a downloaded track or its files.
        // This single gate covers BOTH callers (DiffWorker per-sync + the startup
        // sweep). See SyncMode / the refresh-accumulate design.
        if (syncPreferencesManager.anyAccumulate()) {
            android.util.Log.d("StashCleanup", "Skipped orphan sweep — accumulate mode active")
            return 0
        }
        // #761: never before the one-time pass that puts hand downloads from before this build in
        // Your Downloads. A sync's sweep can come first on the first launch, and some of those
        // songs (taps from before v0.9.110 marked them) have nothing else sparing them. If the
        // pass failed, this sweep is skipped: cleanup waits a launch, a song is never lost to it.
        if (ownDownloadsBackfill != null && !ownDownloadsBackfill.ensureRan()) {
            android.util.Log.w("StashCleanup", "Skipped orphan sweep — the one-time Your Downloads pass hasn't run")
            return 0
        }
        // Re-evaluate the orphan predicate (membership + active-discovery
        // exclusion) and delete the rows in ONE transaction, so a track
        // re-linked by DiffWorker / the mix materializer in the gap can't be
        // raced and lose its fresh cross-ref + irrecoverable FLAC. Files are
        // removed only AFTER their rows are gone (a crash mid-file-delete
        // leaves a harmless orphaned file, never a row pointing at nothing).
        //
        // A row takes its stored lyrics with it, and those tell Stash's own lyrics
        // file beside the song from the listener's: noted first, for whatever goes.
        val ttmlMarks = lyricsFiles?.let { files ->
            trackDao.selectDeletableOrphans().mapNotNull { t -> files.ttmlMarkOf(t.id)?.let { t.id to it } }.toMap()
        }.orEmpty()
        val sweep = trackDao.deleteOrphanedDownloadedTracks()
        val deleted = sweep.deleted
        if (deleted.isEmpty() && sweep.undownloaded.isEmpty()) return 0

        for (track in deleted) {
            // Delete the audio file from disk (SAF-aware — see deleteTrackFile),
            // unless a song that is not an orphan still plays from it.
            track.filePath?.let { deleteTrackAudio(track.id, it, ttmlMarks[track.id]) }
            // Delete locally-stored album art if present, unless a song that is not an orphan
            // still shows it (an album's songs share one cover file).
            track.albumArtPath?.let { deleteTrackArt(track.id, it) }
            _trackDeletions.emit(track.id)
        }
        // Orphans with listening history kept their row (see
        // deleteOrphanedDownloadedTracks) — only the file goes, as with
        // removeDownload: no trackDeletions emit (the row is alive and streams)
        // and the art stays, since the History row still shows it.
        for (track in sweep.undownloaded) {
            track.filePath?.let { deleteTrackAudio(track.id, it) }
        }

        android.util.Log.i(
            "StashCleanup",
            "Cleaned ${deleted.size + sweep.undownloaded.size} orphaned track(s) and their audio files " +
                "(${sweep.undownloaded.size} kept as stream-only for their listening history)",
        )
        return deleted.size + sweep.undownloaded.size
    }

    companion object {
        /** Prefs of playlist deletes started and not finished (last look L-N1). */
        private const val DELETE_JOURNAL = "playlist_deletes"

        /** Serializes [startDiscoveryDrain]'s read-then-enqueue, across every instance. */
        private val DRAIN_START_LOCK = Mutex()

        /**
         * One Download switch change at a time, across every instance: queueing a
         * kept playlist ([insertKeptPlaylist]) and the switch's off never interleave.
         */
        private val KEEP_OFFLINE_LOCK = Mutex()

        /**
         * WorkManager unique-work names for the Stash Mix workers. Used by
         * [applyStashMixesEnabled], and by the app's cold start, to cancel them
         * all in one shot when the user opts out. Names mirror the `WORK_NAME` /
         * `UNIQUE_WORK_NAME` constants inside each worker — kept in sync by code
         * review.
         */
        val STASH_MIX_WORK_NAMES = listOf(
            "stash_mix_refresh",
            "stash_discovery",
            "stash_tag_enrichment",
            "stash_track_info_enrichment",
            // Not "discovery_download": every row it drains is a download the user asked for
            // (#474), which its query enforces since #532.
        )
    }
}
