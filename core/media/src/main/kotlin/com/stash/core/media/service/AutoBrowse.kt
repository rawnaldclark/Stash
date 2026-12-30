package com.stash.core.media.service

import android.net.Uri
import androidx.core.net.toUri
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import com.stash.core.common.ArtUrlSizer
import com.stash.core.data.album.SavedAlbum
import com.stash.core.data.album.SavedAlbums
import com.stash.core.data.album.toSavedAlbum
import com.stash.core.data.db.dao.SavedAlbumRow
import com.stash.core.data.db.dao.SavedAlbumSlot
import com.stash.core.data.db.entity.PlaylistEntity
import com.stash.core.data.db.entity.TrackEntity
import com.stash.core.data.mapper.toDomain
import com.stash.core.media.putRemoteArt
import com.stash.core.media.putSoundCloudMetadata
import com.stash.core.media.putTrackOrigin
import com.stash.core.media.service.StashPlaybackService.Companion.EXTRA_TRACK_DURATION_MS
import com.stash.core.media.service.StashPlaybackService.Companion.EXTRA_TRACK_ID
import com.stash.core.media.service.StashPlaybackService.Companion.EXTRA_TRACK_IS_STREAMABLE
import com.stash.core.media.service.StashPlaybackService.Companion.EXTRA_TRACK_YOUTUBE_ID
import com.stash.core.media.streaming.stashResolveUri
import com.stash.core.model.PlaylistType

/**
 * Track eligibility + MediaItem construction for the Android Auto browse
 * tree, shared by every [StashPlaybackService.StashSessionCallback] surface
 * (children listing, shuffle play, browse-tap queueing, search, getItem).
 *
 * Top-level and internal so the exact predicates Android Auto sees are unit
 * testable on the JVM — the car surface can't be manually tested here (no
 * AA hardware; the DHU is dated), so these tests ARE the regression net.
 */

/**
 * Whether a track may appear/play in the car.
 *
 * `is_streamable = 0` alone does NOT mean unplayable: the column defaults to
 * 0 meaning "not checked yet" (a background worker drains the checks), so a
 * bare-flag gate silently drops every synced, not-yet-downloaded row — the
 * "playlists open empty in Android Auto" bug, and the same lesson as the
 * v0.9.44 prefetch gate. A row is excluded only when a check CONFIRMED it
 * unstreamable (`is_streamable = 0` with a non-null checked-at) and it has
 * no download — the mirror of `Track.isUnavailableForDisplay`.
 */
/**
 * A likes list: the in-app Liked Songs (STASH_LIKED) or a synced one
 * (LIKED_SONGS — Spotify, YouTube Music, Last.fm). Both are named "Liked
 * Songs", and the first head-unit test of #251 listed them as two rows.
 * The car shows ONE, built from [mergeLikedForAuto].
 */
internal fun PlaylistEntity.isLikedPlaylist(): Boolean =
    type == PlaylistType.STASH_LIKED || type == PlaylistType.LIKED_SONGS

/**
 * A saved album (Spotify's or YouTube Music's synced ones, one saved in Stash): the car lists it
 * under Albums ([albumsForAuto]), never among the Playlists, as Library does (item 5, 2026-11-02).
 */
internal fun PlaylistEntity.isSavedAlbumForAuto(): Boolean = SavedAlbums.isSavedAlbum(type, source, sourceId)

/** A radio or mix, synced or made by Stash. Your Downloads (DOWNLOADS_MIX) is a playlist, not a mix. */
private fun PlaylistEntity.isMixForAuto(): Boolean =
    type == PlaylistType.DAILY_MIX || type == PlaylistType.STASH_MIX

/** The car's Playlists tab: everything but the mixes ([mixesForAuto]) and the saved albums ([albumsForAuto]). */
internal fun playlistsForAuto(all: List<PlaylistEntity>): List<PlaylistEntity> =
    all.filterNot { it.isMixForAuto() || it.isSavedAlbumForAuto() }

/** The car's Mixes tab: Daily Discover, Stash Mixes and the synced mixes and radios. */
internal fun mixesForAuto(all: List<PlaylistEntity>): List<PlaylistEntity> = all.filter { it.isMixForAuto() }

/**
 * The car's Albums: Library > Albums as Download mode lists it, one entry per album (copies saved on
 * two services merged), and only an album with every song on the phone, since the car plays what's
 * downloaded ([SavedAlbums.forLibrary]). Newest saved first, at most [limit]: a car list of
 * thousands is no use to a driver, and every entry is a row the head unit has to take.
 */
internal fun albumsForAuto(rows: List<SavedAlbumRow>, limit: Int = MAX_AUTO_ALBUMS): List<SavedAlbum> =
    SavedAlbums.forLibrary(rows.map { it.toSavedAlbum() }, streamOnly = false).take(limit)

/** The most albums the car's Albums lists ([albumsForAuto]). */
internal const val MAX_AUTO_ALBUMS = 500

/**
 * A playlist's rows ([tracks], in order) for the car: a saved album's one per song, a song's own
 * row and a downloaded copy linked beside it being one song ([SavedAlbums.oneRowPerSong]); any
 * other playlist's ([slots] empty) as they are.
 */
internal fun oneRowPerSongForAuto(tracks: List<TrackEntity>, slots: List<SavedAlbumSlot>): List<TrackEntity> {
    if (slots.isEmpty()) return tracks
    val byId = tracks.associateBy { it.id }
    return SavedAlbums.oneRowPerSong(tracks.map { it.toDomain() }, slots).mapNotNull { byId[it.id] }
}

/**
 * Every like source merged into one list: each track once, newest like
 * first — the Library's Liked tab, in the car. A row with no like stamp
 * (older data) falls back to its library add date, the same rule as
 * LibraryViewModel.likedAtOrAdded.
 */
internal fun mergeLikedForAuto(sources: List<List<TrackEntity>>): List<TrackEntity> =
    sources.flatten().distinctBy { it.id }.sortedByDescending { it.likedAtForAuto() }

private fun TrackEntity.likedAtForAuto(): Long =
    listOfNotNull(stashLikedAt, spotifySavedAt, ytMusicSavedAt, lastFmLovedAt).maxOrNull()
        ?: dateAdded.toEpochMilli()

internal fun TrackEntity.isPlayableInAuto(): Boolean =
    isDownloaded || isStreamable || isStreamableCheckedAt == null

/**
 * Playback URI for a car item: the local file when it's on disk, otherwise a
 * `stash-resolve://` placeholder that [com.stash.core.media.streaming.LazyResolvingDataSource]
 * resolves just-in-time at open(). Replaces the old `filePath ?: ""` pattern,
 * whose empty URI made every stream-only track error at play time (the same
 * empty-URI pathology as the v0.9.44 Liked-Songs skip-storm).
 */
internal fun TrackEntity.autoPlaybackUri(): Uri {
    val path = filePath
    if (isDownloaded && !path.isNullOrBlank()) {
        return if (path.startsWith("/")) "file://$path".toUri() else path.toUri()
    }
    // The user's own cloud file streams from their cloud, never from an online match.
    if (source == com.stash.core.model.MusicSource.CLOUD) {
        return com.stash.core.media.streaming.cloudPlaybackUri(cloudUri)
    }
    return stashResolveUri(
        trackId = id,
        youtubeId = youtubeId,
        title = title,
        artist = artist,
        album = album,
        durationMs = durationMs,
        isrc = isrc,
    ).let { uri ->
        if (soundCloudId != null || source == com.stash.core.model.MusicSource.SOUNDCLOUD)
            uri.buildUpon().appendQueryParameter("sc", "1").build() else uri
    }
}

/**
 * Builds the playable MediaItem Android Auto receives for [this] track.
 * Carries the same identity extras as the in-app queue items so downstream
 * consumers (offline silent-skip, scrobbler, notification like, resume)
 * work identically for car-initiated playback.
 *
 * @param mediaId defaults to the track id; browse children pass the
 *   parent-carrying AUTOQ id so a tap can queue the whole playlist.
 * @param tileArt true only for items LISTED in Auto's browse tree: their
 *   artwork is a tile the car fetches itself, so it gets a sized-up URL
 *   ([autoTileArtUri]). Items that PLAY (Auto taps, shuffle, play-all,
 *   resume, Listen Together) show the cover kept on the phone first, as the
 *   in-app queue's items do (#928: a resumed queue's covers, in the app and
 *   in the system's media controls, were blank offline), else the stored URL,
 *   which the session artwork loader sizes with a fallback. Shares send the
 *   library row's URL, never the item's artwork.
 */
internal fun TrackEntity.toAutoMediaItem(
    mediaId: String = id.toString(),
    tileArt: Boolean = false,
): MediaItem {
    val playedArt = albumArtPath?.takeIf { it.isNotBlank() } ?: albumArtUrl
    return MediaItem.Builder()
        .setMediaId(mediaId)
        .setUri(autoPlaybackUri())
        .setMediaMetadata(
            MediaMetadata.Builder()
                .setTitle(title)
                .setArtist(artist)
                .setAlbumTitle(album)
                .setArtworkUri(
                    if (tileArt) autoTileArtUri(albumArtUrl) ?: albumArtPath?.toUri() else playedArt?.toUri(),
                )
                .setIsPlayable(true)
                .setIsBrowsable(false)
                .setExtras(android.os.Bundle().apply {
                    putLong(EXTRA_TRACK_ID, id)
                    if (!tileArt) putRemoteArt(playedArt, albumArtUrl)
                    putSoundCloudMetadata(this@toAutoMediaItem.toDomain())
                    youtubeId?.let { putString(EXTRA_TRACK_YOUTUBE_ID, it) }
                    if (durationMs > 0) putLong(EXTRA_TRACK_DURATION_MS, durationMs)
                    // "Will stream" — drives the offline silent-skip for
                    // car-queued items exactly like in-app queue items.
                    putBoolean(EXTRA_TRACK_IS_STREAMABLE, !isDownloaded || filePath.isNullOrBlank())
                    // The song's origin, for the Track Now Playing rebuilds from this item (a
                    // cloud song stays one; a YouTube stream is never a Spotify song).
                    putTrackOrigin(source, spotifyUri)
                    if (source == com.stash.core.model.MusicSource.CLOUD) {
                        putString(com.stash.core.media.EXTRA_CLOUD_FILE_FORMAT, fileFormat)
                    }
                })
                .build(),
        )
        .build()
}

/** Long side Android Auto's browse tiles are fetched at: 512 covers a car tile at any density. */
internal const val AUTO_TILE_PX = 512

/**
 * The artwork URI for an Android Auto browse tile: [url] sized up for a [AUTO_TILE_PX] tile (a
 * stored `=w60` YouTube Music cover becomes `=w512`), but only to a variant every cover on its
 * host has ([ArtUrlSizer.forSizeGuaranteed]). The car fetches tile art itself from this URI, so
 * unlike the session artwork ([SizedArtBitmapLoader]) there is no fallback when a bigger variant
 * is missing; a host whose bigger variant might be missing keeps the stored URL. A multi-cover
 * mosaic (`a|b|c`) is passed through as it always was.
 */
internal fun autoTileArtUri(url: String?): Uri? {
    if (url.isNullOrBlank()) return null
    if ('|' in url) return url.toUri()
    return (ArtUrlSizer.forSizeGuaranteed(url, AUTO_TILE_PX) ?: url).toUri()
}

/**
 * An FTS4 MATCH expression for a car search: every word a quoted prefix match
 * (`"word*"`), all of them required. Null when nothing searchable is left.
 *
 * The raw text used to go in with `*` appended: a double quote or an
 * unbalanced parenthesis made "malformed MATCH expression" (an
 * SQLiteException, so the car showed a search error), and a word like `OR`,
 * `NOT` or `NEAR` became an operator and changed what matched. Everything but
 * letters and digits now splits words, as the tokenizer splits them anyway,
 * and quoting makes each word literal.
 */
internal fun autoSearchMatchQuery(query: String): String? =
    query.split(Regex("[^\\p{L}\\p{N}]+"))
        .filter { it.isNotEmpty() }
        .takeIf { it.isNotEmpty() }
        ?.joinToString(" ") { "\"$it*\"" }
