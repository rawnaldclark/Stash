package com.stash.core.model

data class Track(
    val id: Long = 0,
    val title: String,
    val artist: String,
    val album: String = "",
    val durationMs: Long = 0,
    val filePath: String? = null,
    val fileFormat: String = "opus",
    val qualityKbps: Int = 0,
    val fileSizeBytes: Long = 0,
    val source: MusicSource = MusicSource.SPOTIFY,
    val spotifyUri: String? = null,
    val youtubeId: String? = null,
    val soundCloudId: String? = null,
    val soundCloudPermalink: String? = null,
    val soundCloudPreview: Boolean = false,
    val albumArtUrl: String? = null,
    val albumArtPath: String? = null,
    val dateAdded: Long = System.currentTimeMillis(),
    val lastPlayed: Long? = null,
    val playCount: Int = 0,
    val isDownloaded: Boolean = false,
    val matchConfidence: Float = 0f,
    val matchDismissed: Boolean = false,
    /**
     * International Standard Recording Code — Spotify's per-master unique
     * identifier. Null for YouTube-sourced tracks and for legacy Spotify
     * rows inserted before the matcher started requesting it. Used as the
     * highest-precision signal when matching to canonical YouTube uploads.
     */
    val isrc: String? = null,
    /**
     * Spotify's parental-advisory flag. Null for YouTube-sourced tracks and
     * legacy rows; true/false for Spotify rows synced post-v12. Matcher
     * prefers candidates whose explicitness matches the source.
     */
    val explicit: Boolean? = null,
    /**
     * Bit-depth of the on-disk audio (16, 24, 32). NULL when unknown
     * (lossy codecs, legacy rows pre-backfill, unparseable files).
     */
    val bitsPerSample: Int? = null,
    /**
     * Audio sample rate in Hz (44100, 48000, 96000, 192000). NULL when unknown.
     */
    val sampleRateHz: Int? = null,
    /**
     * v0.9.13 — see TrackEntity.spotifySavedAt KDoc.
     */
    val spotifySavedAt: Long? = null,
    /**
     * When Stash loved this track on Last.fm. NULL = Stash never did, which is
     * what stops an un-heart from deleting a love the user made independently.
     * See TrackEntity.lastFmLovedAt.
     */
    val lastFmLovedAt: Long? = null,
    val ytMusicSavedAt: Long? = null,
    val stashLikedAt: Long? = null,
    /**
     * v0.9.27: cached Kennyy-proxy resolvability. True = the streaming
     * engine can play this track without a downloaded file. Defaults to
     * false so legacy rows surface as "not yet known streamable" until
     * `AvailabilityCheckWorker` drains the backlog. See
     * `TrackEntity.isStreamable`.
     */
    val isStreamable: Boolean = false,
    /**
     * v0.9.27: epoch-millis of the streamability lookup (success OR
     * failure). NULL = never checked; tristate sentinel that pairs with
     * [isStreamable] to distinguish "unavailable on Kennyy" from "we
     * haven't asked yet." Drives the library row's greyed-out treatment
     * — only checked-and-unavailable rows go grey. See
     * `TrackEntity.isStreamableCheckedAt`.
     */
    val isStreamableCheckedAt: Long? = null,
    /**
     * Resolver origin that produced the *currently active* stream URL
     * for this track, when it's playing. Set on the in-memory Track
     * reconstructed by `PlayerRepositoryImpl.MediaItem.toTrack` from
     * the playing `MediaItem`'s extras. Never persisted to Room.
     *
     * Conventional values: `"qbdlx"` (`"kennyy"` / `"squid"` parked) for
     * Qobuz, `"tidal"` (FLAC or AAC), `"jiosaavn"`, `"youtube"`. NULL when
     * playback is from a downloaded file or no extras were attached.
     *
     * Used by `NowPlayingScreen` to render a "via YT" / "via JioSaavn"
     * suffix on the quality line for the lossy fallbacks, and (through
     * `StreamService.displayName`) to name the service at the head of the
     * signal-path sheet's Source row.
     */
    val streamOrigin: String? = null,
    /**
     * Album-level artist for grouping multi-artist releases in Plex /
     * Foobar / Symfonium. Distinct from [artist] (the track-level
     * credit) — a feature credit may say `artist = "Drake, 21 Savage"`
     * while `albumArtist = "Drake"`. Empty string when unknown.
     * Mirror of `TrackEntity.album_artist`, added v0.9.26 but only
     * surfaced through the domain layer in v0.9.35.
     */
    val albumArtist: String = "",
    /**
     * Epoch-millis of the most recent successful tag + art embedding
     * pass. NULL = never tagged (legacy v0.9.34 rows, or rows whose
     * embed step failed); 0L = backfill tried and failed
     * unrecoverably (file missing, ffmpeg error). Non-null non-zero
     * = the file on disk carries the v0.9.35 tag set.
     */
    val metadataEmbeddedAt: Long? = null,
    /**
     * Epoch-millis of the most recent lyrics fetch attempt that produced a result.
     * NULL = never tried; 0L = tried, none available; non-zero = success epoch-millis.
     * Mirrors `tracks.lyrics_fetched_at` (v27 → v28 migration).
     */
    val lyricsFetchedAt: Long? = null,
    /**
     * When the user picked this track's audio themselves (Failed Matches,
     * #531). Mirrors `tracks.match_picked_at`. While set, nothing automatic
     * replaces the audio with a lossless or "canonical" match: a re-download
     * fetches the picked video.
     */
    val matchPickedAt: Long? = null,
    /**
     * YouTube Music's classification of this row's video ("ATV" official audio, "OMV", "UGC"...),
     * when known. Mirrors `tracks.music_video_type`. The lossless lookups read it to tell an
     * official audio upload (whose length is the song's) from a music video.
     */
    val musicVideoType: String? = null,
    /**
     * Where a [MusicSource.CLOUD] song streams from:
     * `stash-cloud://onedrive/<accountId>/<itemId>?v=<cTag>`. Null for every other source.
     */
    val cloudUri: String? = null,
    /**
     * What this song shows while it plays, when the audio being heard came from a trusted catalog
     * match (Tidal, the user's own Qobuz, an official add-on, or a file tagged from one): that
     * catalog's title, artist, album and cover ([CatalogDisplay]). Null when the row's own words
     * are what is shown.
     *
     * Set only on the in-memory Track rebuilt from the playing queue's items; never stored. The
     * other fields ([title], [artist], [album]) stay the row's: they name the song for likes,
     * sharing, scrobbles, history, radio seeds and searches. Read it through [shownTitle],
     * [shownArtist] and [shownAlbum] where the song is drawn.
     */
    val playingAs: CatalogDetails? = null,
)

/** The title to draw for this song: the playing catalog's when it plays from one, else the row's. */
val Track.shownTitle: String get() = playingAs?.title ?: title

/** The artist to draw for this song: the playing catalog's when it plays from one, else the row's. */
val Track.shownArtist: String get() = playingAs?.artist?.takeIf { it.isNotBlank() } ?: artist

/** The album to draw for this song: the playing catalog's when it said one, else the row's. */
val Track.shownAlbum: String get() = playingAs?.album?.takeIf { it.isNotBlank() } ?: album

/**
 * The cover to draw for this song: the one shown with the playing catalog's details, else the
 * cover kept on the phone, else the cover's address.
 */
val Track.shownArt: String? get() = playingAs?.coverArtUrl?.takeIf { it.isNotBlank() } ?: albumArtPath ?: albumArtUrl
