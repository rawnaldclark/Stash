package com.stash.core.data.repository

import com.stash.core.data.db.dao.AlbumSummary
import com.stash.core.data.db.dao.ArtistSummary
import com.stash.core.data.db.entity.SyncHistoryEntity
import com.stash.core.model.MusicSource
import com.stash.core.model.Playlist
import com.stash.core.model.Track
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.emptyFlow

/**
 * Primary repository interface for music data operations.
 *
 * All list queries return [Flow] for reactive UI updates. Mutation
 * methods are suspend functions that complete once the database
 * write is committed.
 */
interface MusicRepository {

    // ── Deletion events ─────────────────────────────────────────────────

    /**
     * Emits a track id every time the repository deletes that track's audio
     * file + DB row (or tombstones it via blacklist). Collectors such as
     * `PlayerRepositoryImpl` subscribe once and evict the track from any
     * in-memory queue so playback doesn't continue on a deleted file.
     *
     * Any future delete-entry-point added to the repository MUST emit here
     * after the terminal write — that's what keeps the player eviction
     * hook automatic instead of requiring every ViewModel to remember.
     */
    val trackDeletions: SharedFlow<Long>

    /**
     * Emits [trackId] on [trackDeletions] for a row removed outside this repository's own delete
     * paths, together with its file: the extra copy of a merged duplicate (Library Health →
     * Possible duplicates). The player then drops it from the queue like any deleted song.
     */
    suspend fun announceTrackGone(trackId: Long) {}

    // ── Track queries ───────────────────────────────────────────────────

    /** All tracks ordered by most-recently-added first. */
    fun getAllTracks(): Flow<List<Track>>

    /** Downloaded tracks plus online-only tracks in the user's playlists (Library > Songs). */
    fun getLibraryTracksIncludingOnline(): Flow<List<Track>>

    /** Tracks by a specific artist. */
    fun getTracksByArtist(artist: String): Flow<List<Track>>

    /**
     * The songs on an album card: [album] (ignoring case) whose credits include [artist].
     *
     * Like [getTracksByArtist], it follows the Download switch: every song in Stream only, the
     * downloaded ones in Download, re-applied live when the switch flips, and in Stream only the
     * sort sheet's "In your library" filter as [getAllAlbums] does. The album page and the card's
     * Play and Add to queue all read this.
     */
    fun getTracksByAlbum(album: String, artist: String): Flow<List<Track>>

    /** Tracks belonging to a playlist. */
    fun getTracksByPlaylist(playlistId: Long): Flow<List<Track>>

    /**
     * A playlist's songs, each once: [getTracksByPlaylist], except that a saved album lists a song
     * once even when a copy already on the phone was linked beside the song's own row (the row on
     * the phone wins; [com.stash.core.data.album.SavedAlbums.oneRowPerSong]). What its page lists
     * and counts; saves, syncs and download removal keep [getTracksByPlaylist]'s every row.
     */
    fun getSongsByPlaylist(playlistId: Long): Flow<List<Track>> = getTracksByPlaylist(playlistId)

    /**
     * Takes a synced playlist (a saved album synced from YouTube Music) out of the library for good:
     * hidden, so the next sync leaves it out instead of bringing it back. Its songs and downloads stay.
     */
    suspend fun hidePlaylist(playlistId: Long) {}

    /**
     * The songs a playlist screen shows: all of [getSongsByPlaylist] in Stream only, only
     * the downloaded ones in Download mode, which plays nothing else (owner, 2026-10-29).
     * For lists people see and play; counts, saves and syncs keep [getTracksByPlaylist].
     */
    fun getShownTracksByPlaylist(playlistId: Long): Flow<List<Track>> = getSongsByPlaylist(playlistId)

    /** Distinct artists with track counts and durations. */
    fun getAllArtists(): Flow<List<ArtistSummary>>

    /**
     * Songs grouped by their album text. No longer what Library › Albums lists (that is
     * [getLibraryAlbums], saved albums only, since 2026-11-02).
     */
    fun getAllAlbums(): Flow<List<AlbumSummary>>

    /**
     * Every saved album in the library, one entry per saved copy (an album saved on two services
     * is two entries), with its songs counted. What an album page asks "is this album saved?".
     */
    fun observeSavedAlbums(): Flow<List<com.stash.core.data.album.SavedAlbum>>

    /**
     * Library › Albums: saved albums only, one card per album, by
     * [com.stash.core.data.album.SavedAlbums.forLibrary]. Follows the Download switch: Stream only
     * lists every saved album, Download mode only one whose songs are all on the phone (owner, 2026-11-02).
     */
    fun getLibraryAlbums(): Flow<List<com.stash.core.data.album.SavedAlbum>>

    /** Most-recently-added tracks. */
    fun getRecentlyAdded(limit: Int = 20): Flow<List<Track>>

    /** Most-played tracks. */
    fun getMostPlayed(limit: Int = 20): Flow<List<Track>>

    /** Full-text search across title, artist, and album, over the library as the mode shows it (Online: songs that stream too). */
    fun search(query: String): Flow<List<Track>>

    /**
     * For a picker that searches while the listener types (the mix builder's "Start from songs?"): the library's
     * songs, as the mode shows it like [search], whose words include every word of [query], the last one as the
     * start of a word. At most [limit], most played first, as the few columns a song card needs: the limit is in
     * the query, so a large library never loads more than that. Empty when [query] has no word to look for.
     */
    fun searchSongCards(query: String, limit: Int): Flow<List<com.stash.core.data.db.dao.SongCardRow>>

    /**
     * Look up multiple [Track] rows by their YouTube videoId in one call.
     *
     * Returns only the subset of [videoIds] that resolve to an existing row;
     * unknown ids are silently dropped. Used by
     * `AlbumDiscoveryViewModel.shuffleDownloaded` to resolve the downloaded
     * subset of an album for playback in a single pass.
     */
    suspend fun findByYoutubeIds(videoIds: Collection<String>): List<Track>

    /**
     * v0.9.26 — set `album` on every [videoIds] row whose current album is
     * empty. No-op for rows with a non-empty album (so a track legitimately
     * cross-referenced to a different album by sync metadata doesn't get
     * clobbered when the user visits a compilation page that includes it).
     * Used by the Album Discovery screen to retroactively group already-
     * downloaded tracks into the album the user is browsing.
     */
    suspend fun backfillAlbumForTracks(
        videoIds: Collection<String>,
        album: String,
        albumArtist: String,
    )

    /**
     * v0.9.26 — apply the user's Stash Mix opt-out toggle. Cancels (or
     * re-schedules) the five background workers that drive the feature
     * (mix refresh, discovery, discovery download, tag enrichment, track
     * info enrichment) and flips `is_active` on the built-in recipes +
     * their materialized playlists so the surfaces disappear from
     * Home/Library without destroying the user's accumulated state.
     *
     * Called from the Settings toggle. The pref itself is stored in
     * [com.stash.core.data.prefs.StashMixPreference]; this method is
     * the side-effect orchestrator.
     */
    suspend fun applyStashMixesEnabled(enabled: Boolean)

    /**
     * v0.9.14: Snapshot of every downloaded, non-blacklisted track. Used by
     * the "Shuffle Library" entry point to seed a queue from the entire
     * on-disk library, and by the auto-grow watcher to refill the queue
     * once the user nears the tail. Returned unordered — caller shuffles.
     */
    suspend fun getAllDownloadedTracks(): List<Track>

    /** Total number of tracks (reactive). */
    fun getTrackCount(): Flow<Int>

    /** Total storage used by all tracks in bytes (reactive). */
    fun getTotalStorageBytes(): Flow<Long>

    /** Count of downloaded FLAC tracks (reactive). */
    fun getFlacTrackCount(): Flow<Int>

    /** Sum of file sizes (bytes) for downloaded FLAC tracks (reactive). */
    fun getFlacStorageBytes(): Flow<Long>

    /**
     * Songs per source (reactive), for the Sync tab's count card and hero. [inLibrary] true: the
     * songs Library lists in Online, downloaded or not; false: downloaded songs only. A source with
     * no songs is missing from the map.
     */
    fun observeSongCountsBySource(inLibrary: Boolean): Flow<Map<MusicSource, Int>>

    // ── Playlist queries ────────────────────────────────────────────────

    /** All active playlists. */
    fun getAllPlaylists(): Flow<List<Playlist>>

    /** A single playlist with its full track list. */
    suspend fun getPlaylistWithTracks(id: Long): Playlist?

    /** The playlist row (no tracks), re-emitted whenever it changes: renames, the Download switch. */
    fun observePlaylist(id: Long): Flow<Playlist?>

    /** All active playlists of a given type (e.g. LIKED_SONGS). */
    fun getPlaylistsByType(type: com.stash.core.model.PlaylistType): Flow<List<Playlist>>

    /**
     * v0.9.13: Live-observe a track's Like-state timestamps. Subscribed
     * by Now Playing to keep the heart icon in sync across screen
     * open/close cycles — the player's cached Track is a snapshot
     * taken at track-load time and doesn't refresh from Room.
     */
    fun observeLikeState(trackId: Long): Flow<com.stash.core.data.db.dao.TrackLikeState?>

    /**
     * v0.9.13: Live-observe the full Track domain object by id. Now
     * Playing uses this as the canonical source — the player only
     * carries 5 fields via MediaItem extras (id, title, artist, album,
     * art), so any other Track-derived display (codec, like state,
     * bit-depth, etc.) MUST come from Room or it's stale.
     */
    fun observeTrackById(trackId: Long): Flow<Track?>

    /**
     * Live-observe a Track by its `youtubeId`. Now Playing falls back to
     * this when `observeTrackById` returns null for a v0.9.30 streaming-
     * engine synthetic id, so the heart icon picks up the row inserted
     * by [ensureTrackPersisted] (issue #105 follow-up).
     */
    fun observeTrackByYoutubeId(youtubeId: String): Flow<Track?>

    /**
     * Live status of [trackId]'s download queue row, null while it has none.
     * Lets a screen that started a download (Now Playing's download ring) tell
     * "failed", "cancelled" or "waiting for a lossless copy" from "still
     * going", instead of waiting out a timeout.
     *
     * The default never emits, so test fakes compile without it; a caller must
     * also watch the track itself (and keep a timeout) rather than wait on this.
     */
    fun observeDownloadStatus(trackId: Long): Flow<com.stash.core.model.DownloadStatus?> = emptyFlow()

    // ── Mutations ───────────────────────────────────────────────────────

    /** Record a play event: increments play count and updates last-played. */
    suspend fun recordPlay(trackId: Long)

    /** Insert or replace a track. Returns the row ID. */
    suspend fun insertTrack(track: Track): Long

    /**
     * Ensures a Track row exists in Room for [track], returning its real
     * Room PK. If [track.id] is non-zero and the row exists, returns it
     * unchanged. Otherwise looks up by `youtube_id` (then canonical
     * identity); if none match, inserts a fresh stub and returns the
     * autogen id.
     *
     * Necessary because the v0.9.30 streaming engine synthesises a
     * `videoId.hashCode().toLong()` for transient stream-only tracks
     * (`PlayerRepositoryImpl:805-812`). That id is **not** a real
     * `tracks.id`, so any FK-bearing write keyed on it
     * (Liked-Songs cross-ref, download_queue) FK-violates. Call this
     * first to resolve to a real id.
     *
     * Idempotent. Mirrors `SearchDownloadCoordinator.upsertSearchTrack`.
     */
    suspend fun ensureTrackPersisted(track: Track): Long

    /**
     * Saves [durationMs], the length the player read from the audio, on [trackId] if the row has none. A song a source
     * listed without its length (a video search, an old import) had none for good if it was only ever streamed.
     */
    suspend fun saveLengthIfMissing(trackId: Long, durationMs: Long) = Unit

    /**
     * Listen Together's exact persist (spec 2026-09-24 §4). Matches an existing row ONLY by YouTube
     * id, then Spotify URI, then exact ISRC — never by fuzzy title and artist, which could pick the
     * listener's own different edit and lose the host's ISRC. With no exact match, inserts a
     * stream-only row carrying the descriptor's ISRC, Spotify and YouTube ids. Returns the row id.
     */
    suspend fun ensureExactTrackPersisted(track: com.stash.core.model.share.SharedTrack): Long

    /**
     * Delete a track from the database and remove its audio file from disk.
     *
     * @param track The track to delete. Its [Track.filePath] is used to locate the file on disk.
     * @return True if the database row was removed (file deletion is best-effort).
     */
    suspend fun deleteTrack(track: Track): Boolean

    /**
     * Queue [trackId] for a user-initiated download. Inserts a row into
     * `download_queue` with `sync_id = null` (distinguishing it from
     * sync-time downloads) and kicks the discovery download worker.
     *
     * Returns true when a row was inserted and the worker enqueued;
     * false when the track row is missing, already downloaded, or
     * already has a non-terminal queue entry. Callers should base
     * "Queued for download." toasts on this return — emitting the
     * toast unconditionally lies to the user when the track id is a
     * v0.9.30 streaming-engine synthetic and the row doesn't exist
     * (issue #105). Use [ensureTrackPersisted] beforehand to convert
     * a synthetic id to a real one.
     */
    suspend fun queueDownload(trackId: Long): Boolean

    /**
     * [queueDownload] that says what happened, for a tap that tells the user:
     * [DownloadRequestResult.ALREADY_ON_PHONE] when another row of the song
     * already holds its audio ([com.stash.core.data.library.findLibraryCopy]),
     * so nothing is downloaded a second time. [queueDownload] is
     * `requestDownload(trackId) == QUEUED`.
     *
     * A song the user asks for joins Your Downloads ([linkTrackToDownloadsMix]) before
     * anything downloads, as does the phone's copy when it is already there, so Refresh
     * cleanup never deletes it (#761). [DownloadRequestResult.NOT_QUEUED] when that link
     * can't be written.
     */
    suspend fun requestDownload(trackId: Long): DownloadRequestResult

    /** Why [trackId]'s download waits in the queue (its row keeps it), or null when it doesn't. */
    suspend fun downloadWaitReason(trackId: Long): com.stash.core.model.DownloadWaitReason?

    /**
     * Remove the on-disk file for [trackId] and clear its download flags.
     * The row is preserved so the track remains streamable. Safe to call
     * while the track is playing — ExoPlayer's open file descriptor keeps
     * playback alive until the next track or until the user navigates
     * away (Unix unlink semantics).
     */
    suspend fun removeDownload(trackId: Long)

    /**
     * Bulk queueDownload for every undownloaded track in [playlistId].
     * Returns the number of tracks queued (those already downloaded are
     * skipped). Caller can show "Queued N tracks" snackbar.
     *
     * Only for a playlist whose download switch is on: a followed mix with
     * "Download this mix" on (a kept playlist goes through [setPlaylistDownload]).
     * The rows are not marked as taps, so for any other playlist nothing downloads
     * them and the next background start drops them as leftovers (#532).
     *
     * [background] is for work nobody tapped (a followed mix's update): the
     * download then follows the Sync tab's "Wi-Fi only", like a sync's own
     * downloads, instead of starting on any network.
     */
    suspend fun queueDownloadsForPlaylist(playlistId: Long, background: Boolean = false): Int

    /**
     * After a sync: queue what every playlist kept on the phone (#474) is
     * missing, then start ONE background download for all of it. Returns the
     * number of songs queued. [manualSync]: the user tapped "Sync now", so
     * these download on any network, like that sync's own downloads. First drops
     * the waiting downloads nobody asks for any more (#532). [runningSync]: the
     * sync this pass ends; a song cancelled since it started (Clear queue during
     * the sync) is left out until the next one.
     */
    suspend fun queueKeptPlaylists(manualSync: Boolean = false, runningSync: Long? = null): Int

    /**
     * Starts the download run for songs the user asked for that are waiting in
     * the queue, and does nothing when none are. [tap]: the user just asked
     * (Library Health's "Re-download missing"), so it goes on any network like a
     * tap, still never cancelling a song in progress. Otherwise (cold start) it
     * follows the Sync tab's Wi-Fi only. First drops the waiting downloads nobody
     * asked for (#532).
     */
    suspend fun resumeWaitingDownloads(tap: Boolean = false)

    /**
     * The playlist page's Download switch (#474). On keeps [playlistId] on the
     * phone in either mode: everything not yet downloaded is queued now, and
     * every later sync (plus every add to it) queues what it gains. Off stops
     * new downloads and deletes nothing; in Download mode it also turns the
     * playlist's sync off, since a synced playlist downloads through sync.
     * Returns how many songs on queued now (0 for off).
     */
    suspend fun setPlaylistDownload(playlistId: Long, on: Boolean): Int

    /**
     * How many of [playlistId]'s songs a Download on it would queue now, by the rule
     * [setPlaylistDownload] and [queueDownloadsForPlaylist] queue with: not a SoundCloud preview,
     * not a song whose copy on the phone is linked instead, not one with a row it leaves alone.
     * The page's "Download N more" counts with it, so it never offers songs a tap wouldn't queue.
     */
    suspend fun countSongsToQueue(playlistId: Long): Int

    /**
     * [setPlaylistDownload] on for every one of [playlistIds] (the account page's Save all): each
     * kept on the phone, their songs queued together and downloaded by one run, never a run per
     * playlist.
     */
    suspend fun keepPlaylistsOffline(playlistIds: List<Long>) {
        playlistIds.forEach { setPlaylistDownload(it, true) }
    }

    /**
     * Bulk removeDownload for every downloaded track in [playlistId].
     * Returns the number of tracks whose downloads were removed.
     */
    suspend fun removeDownloadsForPlaylist(playlistId: Long): Int

    /** Remove a playlist from the library without deleting its tracks from disk. */
    suspend fun removePlaylist(playlist: Playlist)

    /**
     * Ensures exactly one "Your Downloads" playlist exists for this install.
     * Idempotent — safe to call on every app launch. Returns the playlist's id.
     *
     * The seeded playlist has type = [PlaylistType.DOWNLOADS_MIX], source =
     * [MusicSource.BOTH], and a reserved `sourceId` ("stash_downloads_mix")
     * that guarantees the unique `source_id` index holds.
     *
     * Called from [com.stash.app.StashApplication.onCreate]; also called
     * defensively by [linkTrackToDownloadsMix] so a track download never
     * fails due to a missing-playlist race.
     */
    suspend fun ensureDownloadsMixSeeded(): Long

    /**
     * Links [trackId] to the seeded DOWNLOADS_MIX playlist. Idempotent — a
     * re-link of an already-linked track is a no-op; one the user took out is
     * linked again. Called for every download the user asks for: a tap
     * ([requestDownload]), and a Search download as its file lands or when it
     * has to wait for a lossless copy, so manual downloads survive the orphan
     * sweep (#761).
     */
    suspend fun linkTrackToDownloadsMix(trackId: Long)

    /**
     * Links the songs among [trackIds] that no playlist holds to Your Downloads, for
     * Library & Storage's "Download N again": brought back by the user's own ask, such a
     * song would otherwise be a downloaded song in no playlist, which Refresh cleanup
     * deletes (#761). A song a playlist holds stays that playlist's. Returns how many it linked.
     */
    suspend fun keepUnlistedInYourDownloads(trackIds: List<Long>): Int

    /** Update a playlist's cover art URL (local file path or remote URL). */
    suspend fun updatePlaylistArtUrl(playlistId: Long, artUrl: String?)

    suspend fun setPlaylistPinned(playlistId: Long, pinned: Boolean)

    /** Pin/unpin a playlist on Home's "Your playlists" rail. Null clears the pin. */
    suspend fun setPlaylistPinnedToHome(playlistId: Long, pinnedAt: Long?)

    /**
     * A mix's Favorite (its Home pin), as Home's long-press sets it: on stamps the pin now,
     * off clears it, and either way the mix shows on Home again if it was hidden.
     */
    suspend fun setMixFavorite(playlistId: Long, favorite: Boolean)

    // ── Cleanup ──────────────────────────────────────────────────────────

    /**
     * Deletes tracks that have no playlist membership left after a mix refresh.
     *
     * Only deletes tracks that:
     * 1. Have is_downloaded = true (have files on disk)
     * 2. Are NOT in ANY active playlist_tracks entry (removed_at IS NULL)
     * 3. Are NOT of source BOTH (custom adds) or LOCAL (device imports)
     *
     * This prevents accidentally deleting tracks the user wants to keep. An
     * orphan with listening history only loses its file: its row stays as a
     * stream-only track so its plays, pending scrobbles and skips survive.
     *
     * @return The number of orphaned tracks cleaned up (deleted or un-downloaded).
     */
    suspend fun cleanOrphanedMixTracks(): Int

    // ── Download queue cleanup ────────────────────────────────────────────

    /** Cancel pending downloads when a service is disconnected. */
    suspend fun cancelPendingDownloadsForSource(source: String): Int

    // ── Custom playlist management ────────────────────────────────────────

    /** Create a new empty custom playlist. Returns the playlist ID. */
    suspend fun createPlaylist(name: String): Long

    /**
     * Rename one of the listener's own playlists ([OwnPlaylists.canRename]). A link they share it by takes the new name too,
     * unless the link was given a name of its own. False, and nothing changes, for a blank name or a playlist that takes its
     * name from elsewhere.
     */
    suspend fun renamePlaylist(playlistId: Long, name: String): Boolean

    /**
     * #304: the custom playlist keyed by [sourceId], created on first use with
     * [name] and [artUrl]. Every later call returns the existing one, so a
     * "Save" of the same album is idempotent.
     */
    suspend fun ensureCustomPlaylist(name: String, sourceId: String, artUrl: String?): Long

    /** Add a track to a playlist. */
    suspend fun addTrackToPlaylist(trackId: Long, playlistId: Long)

    /**
     * Add each of [trackIds] to a playlist, in order. #479: the batch finishes
     * even if the caller's scope is cancelled (e.g. the user leaves the screen).
     * One track failing doesn't stop the rest.
     */
    suspend fun addTracksToPlaylist(trackIds: List<Long>, playlistId: Long)

    /**
     * Create a playlist named [name] holding [trackIds] and return its ID. Like
     * [addTracksToPlaylist] it finishes even if the caller's scope is cancelled,
     * so leaving mid-create can't strand an empty playlist.
     */
    suspend fun createPlaylistWithTracks(name: String, trackIds: List<Long>): Long

    /** Remove a track from a playlist (soft delete). */
    suspend fun removeTrackFromPlaylist(trackId: Long, playlistId: Long)

    /** Get all user-created custom playlists. */
    fun getUserCreatedPlaylists(): Flow<List<Playlist>>

    /**
     * Playlists the user can pick as a "Save to Playlist" destination:
     * custom playlists plus imported Spotify / YT Music playlists.
     * Excludes Stash Mix / Downloads Mix / daily-mix surfaces.
     */
    fun getPickablePlaylists(): Flow<List<Playlist>>

    // ── Unmatched tracks ────────────────────────────────────────────────

    /** Unmatched tracks (matching failures, not dismissed). */
    fun getUnmatchedTracks(): Flow<List<com.stash.core.data.db.dao.UnmatchedTrackView>>

    /** Count of unmatched tracks. */
    fun getUnmatchedCount(): Flow<Int>

    /** Dismiss a track from matching — marks TrackEntity and deletes queue entry. */
    suspend fun dismissMatch(trackId: Long)

    // ── Wrong-match flagging (user-initiated from Now Playing) ──────────

    /**
     * Flag the currently-playing track as the wrong song. Surfaces it in
     * the Failed Matches screen alongside unmatched tracks. Set [flagged]
     * to `false` to clear a previously-set flag (used by approve/dismiss).
     */
    suspend fun setMatchFlagged(trackId: Long, flagged: Boolean)

    /**
     * Flagged tracks — i.e. successfully downloaded tracks that the user
     * said are the wrong song. Used by the Failed Matches screen.
     */
    fun getFlaggedTracks(): Flow<List<com.stash.core.data.db.entity.TrackEntity>>

    /** Count of flagged tracks. Drives the Sync-tab warning card. */
    fun getFlaggedCount(): Flow<Int>

    // ── Blacklist (never-download list) ─────────────────────────────────

    /**
     * Outcome summary returned by [removeTrackFromPlaylistAndMaybeDelete]
     * and its batch wrapper. Used by the UI to render a post-delete
     * snackbar so the user sees exactly what happened and why.
     *
     * @property deleted Track rows whose audio file + DB entry were removed.
     * @property keptProtected Tracks still belonging to Liked Songs or an
     *   in-app custom playlist; only unlinked from the deleted playlist.
     * @property keptElsewhere Tracks still belonging to some *other* non-
     *   protected playlist; file stays because another list claims it.
     * @property blacklisted Subset of [deleted] that was also marked as
     *   never-download-again. Always ≤ [deleted].size.
     */
    data class CascadeRemovalSummary(
        val deleted: Int,
        val keptProtected: Int,
        val keptElsewhere: Int,
        val blacklisted: Int,
    )

    /**
     * Removes [trackId]'s membership from [fromPlaylistId] and applies the
     * protected-playlist cascade policy:
     *
     * 1. Row `(trackId, fromPlaylistId)` is always deleted from playlist_tracks.
     * 2. If the track still lives in at least one protected playlist (Liked
     *    Songs or an in-app custom playlist), nothing else happens — file
     *    stays.
     * 3. Otherwise, if another non-protected playlist still claims it,
     *    the file stays and the track stays in the DB. Only the one
     *    membership row is gone.
     * 4. Otherwise the file + album art + DB row are deleted.
     *
     * With [alsoBlacklist] none of that spares it: the user picked this song to
     * block, so it goes from every playlist and Liked Songs with its file, and
     * future syncs skip its identity.
     */
    suspend fun removeTrackFromPlaylistAndMaybeDelete(
        trackId: Long,
        fromPlaylistId: Long,
        alsoBlacklist: Boolean,
    ): CascadeRemovalSummary

    /**
     * Batch wrapper: run [removeTrackFromPlaylistAndMaybeDelete] for every
     * track currently in [playlistId], then remove the playlist entity
     * itself. Summary aggregates the counts across all tracks so the UI
     * can tell the user "12 deleted, 3 kept in Liked Songs, 2 blacklisted."
     *
     * [alsoBlacklist] blocks only the songs it deletes. One that is also in
     * Liked Songs or another playlist stays there with its file and isn't
     * blocked: a blocked song is hidden everywhere, so it can't be both.
     */
    suspend fun deletePlaylistWithCascade(
        playlistId: Long,
        alsoBlacklist: Boolean,
    ): CascadeRemovalSummary

    /**
     * Deletes a mix, and only the mix: its songs, their downloads and their listening history stay. A mix is made of songs
     * the listener already had as well as new ones, so it goes the way [removePlaylist] takes a playlist (a download left in
     * no other playlist moves to Your Downloads), never with its songs ([deletePlaylistWithCascade]). The recipe behind it
     * goes too, unless it is one of Stash's own.
     */
    suspend fun deleteMix(playlistId: Long)

    /**
     * Is [trackId] in at least one protected playlist OTHER than
     * [excludePlaylistId]? Used by delete-confirmation UIs to preview how
     * many tracks would actually be destroyed by a playlist delete and
     * how many would stay because they're also in Liked Songs / custom.
     */
    suspend fun isTrackProtectedExcluding(trackId: Long, excludePlaylistId: Long): Boolean

    /**
     * Standalone blacklist: mark a track as never-download-again without
     * going through the playlist cascade. Used for future single-track
     * "block" actions outside of playlist deletion.
     */
    suspend fun blacklistTrack(trackId: Long)

    /** Clear the blacklist on a previously-blocked track (looks up by id, derives canonical key). */
    suspend fun unblacklistTrack(trackId: Long)

    // ── Sync history ────────────────────────────────────────────────────

    /** The most recent sync record, or null. */
    suspend fun getLatestSync(): SyncHistoryEntity?

    /** Reactive stream of the most recent sync record. Emits null when no history exists. */
    fun observeLatestSync(): Flow<SyncHistoryEntity?>

    /** Reactive stream of all sync history records. */
    fun getAllSyncHistory(): Flow<List<SyncHistoryEntity>>

    // ── Streaming engine ────────────────────────────────────────────────

    /**
     * v0.9.30 Path A: persists the master streaming-mode preference.
     *
     * Library remains downloaded-only regardless of the toggle. The flag
     * gates only the search-tap streaming behaviour (see
     * [com.stash.feature.search.SearchViewModel.onResultTap]) and the Now
     * Playing wifi indicator. No worker scheduling, no bulk download or
     * release side-effects — those concepts belonged to the pre-Path-A
     * "mix streamable rows into Library" model that was reverted.
     */
    suspend fun applyStreamingMode(enabled: Boolean)
}

/** What [MusicRepository.requestDownload] did with a tap on Download. */
enum class DownloadRequestResult {
    /** A download was queued (or one already running was left to finish). */
    QUEUED,

    /** The song is already on the phone as another row: nothing was downloaded. */
    ALREADY_ON_PHONE,

    /** Nothing queued: the row is missing, already downloaded, or a SoundCloud preview. */
    NOT_QUEUED,
}
