package com.stash.core.media.listen

import android.util.Log
import androidx.media3.common.MediaItem
import com.stash.core.data.db.dao.TrackDao
import com.stash.core.data.mapper.toDomain
import com.stash.core.data.radio.RadioEngines
import com.stash.core.data.radio.RadioSeed
import com.stash.core.data.repository.MusicRepository
import com.stash.core.media.service.StashPlaybackService.Companion.EXTRA_TRACK_DURATION_MS
import com.stash.core.media.service.StashPlaybackService.Companion.EXTRA_TRACK_ID
import com.stash.core.media.service.StashPlaybackService.Companion.EXTRA_TRACK_YOUTUBE_ID
import com.stash.core.media.service.toAutoMediaItem
import com.stash.core.media.streaming.withRowOverride
import com.stash.core.media.trackIdentity
import com.stash.core.model.isScannedTrackId
import com.stash.core.model.share.ShareConfig
import com.stash.core.model.share.SharedTrack
import com.stash.core.model.share.toSharedTrackWithArt
import java.io.File
import java.util.Collections
import javax.inject.Inject
import kotlin.math.abs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Song descriptor ↔ playable item for Listen Together (spec §4 "Which recording is played").
 * A descriptor becomes a row through the EXACT persist (YouTube id, Spotify URI, ISRC — never a
 * fuzzy title match), then plays through the normal resolver: a `stash-resolve://` placeholder
 * that looks up lossless by ISRC and YouTube by id, or the downloaded file when the exact row has
 * one.
 */
class DefaultSessionCatalog @Inject constructor(
    private val musicRepository: MusicRepository,
    private val trackDao: TrackDao,
    private val radioEngines: com.stash.core.data.radio.RadioEngines,
) : SessionCatalog {

    /**
     * Descriptor → row id. Holds descriptors this phone built from its own rows (such a descriptor
     * IS that row, which matters for the host's local-only files: no id the exact persist could
     * match) and every descriptor already persisted here, so one with no yt/sp/isrc, which never
     * matches exactly, inserts its row once rather than on every play.
     * ponytail: an in-memory LRU of 500; a miss just falls back to the exact persist.
     */
    private val own: MutableMap<SharedTrack, Long> = Collections.synchronizedMap(
        object : LinkedHashMap<SharedTrack, Long>(64, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<SharedTrack, Long>?) = size > 500
        },
    )

    override suspend fun mediaItemFor(track: SharedTrack): MediaItem? = withContext(Dispatchers.IO) {
        try {
            // Keyed without the adder and the cover: the room echoes our own descriptors back with `by`
            // added, and the cover is decoration, not identity.
            val key = track.copy(addedBy = null, artUrl = null)
            val id = own[key] ?: musicRepository.ensureExactTrackPersisted(track).also { own[key] = it }
            val row = trackDao.getById(id) ?: return@withContext null
            // An exact match may be this phone's download: the same recording, so play the file.
            // A download whose file has gone streams instead of failing, and so does one whose
            // length is more than 2 s off the host's (likely a different edit), so the listener
            // hears the host's recording: the stream takes the descriptor's ids and length (the
            // copy is never persisted).
            val path = row.filePath
            val hostMs = track.durationMs?.takeIf { it > 0 }
            val sameLength = hostMs == null || row.durationMs <= 0 || abs(row.durationMs - hostMs) <= MAX_LENGTH_GAP_MS
            val fileOk = row.isDownloaded && sameLength && !path.isNullOrBlank() &&
                (path.startsWith("content://") || File(path.removePrefix("file://")).length() > 0)
            val playable = if (fileOk) row else row.copy(
                isDownloaded = false,
                youtubeId = track.youtubeId ?: row.youtubeId,
                isrc = track.isrc ?: row.isrc,
                durationMs = hostMs ?: row.durationMs,
            )
            val item = playable.toAutoMediaItem()
            val overridden = !fileOk && (playable.youtubeId != row.youtubeId || playable.isrc != row.isrc ||
                playable.durationMs != row.durationMs)
            // The placeholder resolves by row id, and the row exists, so without the
            // override flag the resolver read the row's own ids and length (and its
            // cached URL) and the copy above never reached it.
            if (overridden) item.buildUpon().setUri(item.localConfiguration!!.uri.withRowOverride()).build() else item
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "exact persist failed for '${track.title}'", e)
            null
        }
    }

    override suspend fun sharedTrackFor(item: MediaItem): SharedTrack? = withContext(Dispatchers.IO) {
        val extras = item.mediaMetadata.extras
        // An All Songs file is only on this phone and has no ids: the room would stream whatever
        // its title and artist match, so it doesn't travel at all.
        val rawId = item.mediaId.toLongOrNull() ?: extras?.getLong(EXTRA_TRACK_ID, 0L) ?: 0L
        if (isScannedTrackId(rawId)) return@withContext null
        val id = item.mediaId.toLongOrNull()?.takeIf { it > 0 } ?: extras?.getLong(EXTRA_TRACK_ID, -1L)?.takeIf { it > 0 }
        // The cover the player shows (a search or radio row's thumbnail), when the row has none of its own to send.
        val shown = item.mediaMetadata.artworkUri?.toString()?.takeIf(ShareConfig::isAllowedCover)
        id?.let { trackDao.getById(it) }?.let { row ->
            val shared = row.toDomain().toSharedTrackWithArt()
            own[shared.copy(artUrl = null)] = row.id
            return@withContext shared.copy(artUrl = shared.artUrl ?: shown ?: youtubeCover(shared.youtubeId))
        }
        // Radio and search rows can carry synthetic ids with no Room row: fall back to the metadata.
        // The song's own words (the room finds the music by them), not a catalog's it may be showing.
        val title = com.stash.core.media.streaming.PlayingAs.rowTitle(item.mediaMetadata)?.toString()?.takeIf { it.isNotBlank() } ?: return@withContext null
        val artist = com.stash.core.media.streaming.PlayingAs.rowArtist(item.mediaMetadata)?.toString()?.takeIf { it.isNotBlank() } ?: return@withContext null
        val youtubeId = extras?.getString(EXTRA_TRACK_YOUTUBE_ID)
        SharedTrack(
            title = title,
            artist = artist,
            durationMs = extras?.getLong(EXTRA_TRACK_DURATION_MS, 0L)?.takeIf { it > 0 },
            youtubeId = youtubeId,
            artUrl = shown ?: youtubeCover(youtubeId),
        )
    }

    /**
     * A song with no cover link but a YouTube id: its video's thumbnail, as the room itself gives such a song (share Worker
     * room.js `withCover`), so the listeners and Live now never show a blank square.
     */
    private fun youtubeCover(youtubeId: String?): String? =
        youtubeId?.takeIf { YOUTUBE_ID.matches(it) }?.let { "https://i.ytimg.com/vi/$it/hqdefault.jpg" }

    override suspend fun radioAfter(track: SharedTrack): List<SharedTrack> = try {
        val (_, batch) = radioEngines.start(RadioSeed.Song(track.title, track.artist, track.youtubeId))
        // Drop the seed itself, matched by title and artist like PlayerRepositoryImpl.startRadio's keepCurrent.
        val seed = trackIdentity(track.title, track.artist)
        batch.filter { trackIdentity(it.title, it.artist) != seed }.map { it.toSharedTrackWithArt() }.take(MAX_STATION)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.w(TAG, "radio for '${track.title}' failed", e)
        emptyList()
    }

    private companion object {
        const val TAG = "ListenTogether"
        const val MAX_STATION = 200
        val YOUTUBE_ID = Regex("[A-Za-z0-9_-]{11}")
        const val MAX_LENGTH_GAP_MS = 2_000L
    }
}
