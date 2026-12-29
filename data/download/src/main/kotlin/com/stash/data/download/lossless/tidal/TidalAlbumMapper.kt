package com.stash.data.download.lossless.tidal

import com.stash.addons.contract.Album
import com.stash.addons.contract.Track
import com.stash.core.data.db.entity.AddonRefEntity
import com.stash.core.data.discography.TidalAlbumException
import com.stash.core.addons.AddonFailure
import com.stash.addons.contract.ErrorCode
import com.stash.core.model.MusicSource
import com.stash.data.download.lossless.TrackQuery
import com.stash.data.download.lossless.forLibrarySource
import com.stash.data.ytmusic.model.AlbumDetail
import com.stash.data.ytmusic.model.TrackSummary

/**
 * The Tidal add-on's album ([Album], `GET album/td:<n>`) as the album page shows one, and the failures a call can come
 * to as the reasons the page words. Pure, so it is tested off-device.
 */
object TidalAlbumMapper {

    /** The Tidal id without the add-on's `td:` prefix (`td:58990523` -> `58990523`). */
    fun bare(id: String): String = id.removePrefix("td:")

    /**
     * [a] as an [AlbumDetail]. Songs are grouped by disc (a stable sort: the add-on's order within a disc stands), each
     * carries its own `td:` id, number and disc. A song with no artist wears the album's. The cover is the widest art.
     */
    fun toDetail(a: Album): AlbumDetail {
        val cover = cover(a.artwork)
        val ordered = a.tracks.sortedBy { it.volumeNumber ?: 1 }
        val discs = maxOf(a.volumeCount ?: 1, ordered.maxOfOrNull { it.volumeNumber ?: 1 } ?: 1, 1)
        return AlbumDetail(
            id = bare(a.id),
            title = a.title,
            artist = a.artist,
            artistId = null,
            thumbnailUrl = cover,
            year = a.year?.toString(),
            tracks = ordered.map { t ->
                TrackSummary(
                    videoId = "",
                    title = t.title,
                    artist = t.artist.ifBlank { a.artist },
                    album = a.title,
                    durationSeconds = (t.durationMs ?: 0L) / 1000.0,
                    thumbnailUrl = cover(t.artwork) ?: cover,
                    explicit = t.explicit,
                    isrc = t.isrc?.takeIf { it.isNotBlank() },
                    remoteId = t.id,
                    trackNumber = t.trackNumber?.takeIf { it > 0 },
                    discNumber = t.volumeNumber?.takeIf { it > 0 },
                )
            },
            moreByArtist = emptyList(),
            discCount = discs,
            complete = a.complete != false,
        )
    }

    private fun cover(art: List<com.stash.addons.contract.Artwork>?): String? =
        art?.filter { it.url.isNotBlank() }?.maxByOrNull { it.width ?: 0 }?.url

    /**
     * The `addon_refs` row that makes [t]'s first play ask `/stream` for its own `td:` id with no `/search`
     * ([TidalClient.lookup] step 5). Keyed exactly as the play will key the song the album page queues: the page's
     * song (artist, title, album, length, ISRC, explicit) read as a YouTube-source row with no video id, which is how
     * [com.stash.core.media.streaming.TidalStreamResolver] queries it.
     */
    fun refFor(summary: TrackSummary, albumTitle: String, nowMs: Long): AddonRefEntity? {
        val id = summary.remoteId ?: return null
        val query = TrackQuery(
            artist = summary.artist,
            title = summary.title,
            album = albumTitle.takeIf { it.isNotBlank() },
            isrc = summary.isrc,
            durationMs = (summary.durationSeconds * 1000L).toLong(),
            explicit = summary.explicit,
        ).forLibrarySource(MusicSource.YOUTUBE, null, hasVideoId = false)
        return AddonRefEntity(
            addonId = TidalClient.REFS_ADDON_ID,
            songKey = TidalClient.cacheKey(query),
            remoteId = id,
            title = summary.title,
            artist = summary.artist,
            artwork = summary.thumbnailUrl,
            confidence = 1f,
            resolvedAt = nowMs,
        )
    }

    /**
     * Of [rows] (the album's songs as cache rows), those to write: a row whose song [known] already holds under the same
     * `td:` id is left alone (its miss stamps say what Tidal has); any other, new or under another id, is written.
     */
    fun rowsToWrite(rows: List<AddonRefEntity>, known: List<AddonRefEntity>): List<AddonRefEntity> {
        val have = known.associate { it.songKey to it.remoteId }
        return rows.filter { have[it.songKey] != it.remoteId }
    }

    /** Why a call to the add-on came to [failure], in the reasons the page words. */
    fun reasonOf(failure: AddonFailure): TidalAlbumException.Reason = when (failure) {
        AddonFailure.NotOffered -> TidalAlbumException.Reason.NO_ADDON
        AddonFailure.Paused, AddonFailure.SteppedAside, AddonFailure.NotReadyYet -> TidalAlbumException.Reason.BUSY
        is AddonFailure.Refused -> when (failure.code) {
            ErrorCode.NOT_FOUND, ErrorCode.QUALITY_UNAVAILABLE -> TidalAlbumException.Reason.NOT_FOUND
            ErrorCode.REGION_UNAVAILABLE -> TidalAlbumException.Reason.REGION
            ErrorCode.RATE_LIMITED, ErrorCode.QUOTA_EXCEEDED, ErrorCode.UNAVAILABLE -> TidalAlbumException.Reason.BUSY
            else -> TidalAlbumException.Reason.FAILED
        }
        else -> TidalAlbumException.Reason.FAILED
    }
}
