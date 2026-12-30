package com.stash.data.download.files

import android.util.Log
import com.stash.core.common.ArtUrlUpgrader
import com.stash.core.data.db.dao.TrackDao
import com.stash.core.data.library.SongEdits
import com.stash.core.data.mapper.toDomain
import com.stash.core.model.Track
import com.stash.core.model.YouTubeVideoId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Keeps the cover a download embeds as the song's cover on the phone, at once, with its file.
 *
 * [DownloadedArtKeeper] gives every downloaded song a kept cover, but only on a later pass, and a
 * pass that finds no cover (no connection, a file whose picture was lost) waits for the next start:
 * meanwhile the song is blank offline. Every download already holds the cover it embeds (a file in
 * [AlbumArtCache]), so it keeps the very same bytes in [DownloadedArtStore] and records the copy in
 * the song's row ([TrackDao.setAlbumArtPath]) as soon as the file is in the library: the YouTube
 * download ([com.stash.data.download.DownloadManager]), [com.stash.data.download.shared.TrackFinalizer]
 * (lossless, AAC, search, SoundCloud), the wrong-match swap ([SwapCoordinator]) and the Failed Matches
 * approval.
 *
 * A cover is kept by the store's rules: named by its content (an album's songs share one file), and
 * only a picture that decodes, within [AlbumArtCache.EMBED_PX] ([EmbedArtScaler] passes an embed-sized
 * cover through byte for byte), as [DownloadedArtKeeper] keeps one.
 *
 * Never fails a download: anything that goes wrong here leaves the song for [DownloadedArtKeeper].
 */
@Singleton
class DownloadedArtRecorder @Inject constructor(
    private val store: DownloadedArtStore,
    private val scaler: EmbedArtScaler,
    private val trackDao: TrackDao,
    private val albumArtCache: AlbumArtCache,
    private val songEdits: SongEdits? = null,
) {
    /**
     * Keeps [art], the cover file a download embedded, and returns the kept copy's path; null when
     * there is no cover, it isn't a picture that decodes, or it couldn't be written.
     */
    suspend fun keep(art: File?): String? {
        if (art == null) return null
        return try {
            val bytes = withContext(Dispatchers.IO) { art.takeIf { it.isFile }?.readBytes() }
                ?.takeIf { it.isNotEmpty() } ?: return null
            val fitted = scaler.fit(bytes, AlbumArtCache.EMBED_PX)?.takeIf { it.longSidePx > 0 } ?: return null
            withContext(Dispatchers.IO) { store.save(fitted.bytes) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "a download's cover couldn't be kept: ${e.javaClass.simpleName}: ${e.message}")
            null
        }
    }

    /**
     * Records [path] (a [keep] result) as song [trackId]'s cover file. False when there was nothing to record, it failed, or
     * the listener chose the song's cover: that one stays.
     */
    suspend fun record(trackId: Long, path: String?): Boolean {
        if (path == null || trackId <= 0) return false
        return try {
            songEdits?.of(trackId)?.cover == null && trackDao.setAlbumArtPath(trackId, path) > 0
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "the kept cover of $trackId couldn't be recorded: ${e.message}")
            false
        }
    }

    /** [keep], then [record] for song [trackId]. Returns the kept copy's path, or null. */
    suspend fun keepFor(trackId: Long, art: File?): String? = keep(art)?.also { record(trackId, it) }

    /**
     * For a download that embeds no cover (the Failed Matches approval): fetches song [trackId]'s
     * cover as a download would (its URL, else [fallbackUrl]), keeps it and records it.
     */
    suspend fun fetchAndKeepFor(trackId: Long, fallbackUrl: String?): String? = try {
        val track = trackDao.getById(trackId)?.toDomain()?.withArtFallback(fallbackUrl)
        track?.let { albumArtCache.resolveArt(it) }?.let { keepFor(trackId, it) }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.w(TAG, "the cover of $trackId couldn't be fetched to keep: ${e.message}")
        null
    }

    private companion object {
        const val TAG = "DownloadedArt"
    }
}

/**
 * This track with [url] as its cover address when it has none: what a download embeds (and keeps)
 * when the row is blank, so a blank row never means a file with no cover. The row itself is not changed.
 */
internal fun Track.withArtFallback(url: String?): Track =
    if (albumArtUrl.isNullOrBlank() && !url.isNullOrBlank()) copy(albumArtUrl = url) else this

/** The cover of last resort for a YouTube download: the video's own thumbnail, at the best size it has. */
internal fun youTubeCoverFor(watchUrl: String?): String? =
    YouTubeVideoId.fromWatchUrl(watchUrl)?.let(ArtUrlUpgrader::youTubeThumbnail)
