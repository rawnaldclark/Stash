package com.stash.data.download.shared

import android.util.Log
import com.stash.core.data.audio.AudioDurationExtractor
import com.stash.core.data.audio.AudioMetadata
import com.stash.core.model.Track
import com.stash.data.download.files.AlbumArtCache
import com.stash.data.download.files.DownloadedArtRecorder
import com.stash.data.download.files.FileOrganizer
import com.stash.data.download.files.FileOrganizer.CommittedTrack
import com.stash.data.download.files.MetadataEmbedder
import com.stash.data.download.lossless.AudioFormat
import com.stash.data.download.lossless.FlacRateLimit
import kotlinx.coroutines.CancellationException
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Shared file-side finalisation for downloaded audio. Used by sync
 * ([com.stash.data.download.DownloadManager.tryLosslessDownload])
 * and search ([com.stash.data.download.search.SearchDownloadCoordinator]).
 *
 * Steps:
 *  0. Bring a FLAC above the download quality the listener picked down to it ([FlacRateLimit]).
 *  1. Embed title/artist/album metadata into the file via ffmpeg.
 *  2. Move the temp file to the canonical library path.
 *  3. Probe the on-disk file for codec/bitrate/sample-rate/bit-depth.
 *
 * Returns [FinalizeResult]. **No DB writes** — caller does its own
 * row insert/update so sync preserves spotifyUri/isrc/album/explicit
 * and search runs `linkTrackToDownloadsMix` on its own path (a tap on Download links in
 * `MusicRepositoryImpl.requestDownload`, before anything downloads: #761).
 *
 * Loudness measurement is intentionally NOT part of this flow anymore
 * (v0.9.26 hotfix). The synchronous ffmpeg ebur128 pass added ~25–50 s
 * per track and serialised entire albums behind a single measurement
 * mutex. Callers now trigger
 * [com.stash.core.data.audio.LoudnessMeasurer.measureAndPersistInBackground]
 * after their DB write so the download returns immediately and the
 * measurement happens off-thread.
 */
@Singleton
class TrackFinalizer @Inject constructor(
    private val metadataEmbedder: MetadataEmbedder,
    private val fileOrganizer: FileOrganizer,
    private val audioExtractor: AudioDurationExtractor,
    private val albumArtCache: AlbumArtCache,
    /** A song saved without its catalogue lookup and without a library row yet is owed one by its file's path. */
    private val owed: com.stash.data.download.files.OwedTagLookups? = null,
    /** Keeps the embedded cover on the phone ([FinalizeResult.Success.keptArtPath]). */
    private val artRecorder: DownloadedArtRecorder? = null,
    /** Holds a FLAC to the picked download quality. */
    private val rateLimit: FlacRateLimit? = null,
    /** Makes a FLAC smaller a little later, when the listener chose light FLAC or Opus for new downloads. */
    private val shrinkNew: com.stash.data.download.shrink.ShrinkNewSongs? = null,
) {
    /**
     * Embed metadata, commit to library, probe. Caller passes a [Track]
     * built from whatever shape they have ([com.stash.core.model.Track]
     * for sync; a stub built from a TrackItem for search). A caller whose
     * row has no cover address passes the source's own cover in
     * [Track.albumArtUrl] (`withArtFallback`), so the file is never
     * left without one.
     *
     * Embedding is non-fatal — file remains playable on failure, and
     * [FinalizeResult.Success.tagged] says so.
     * The probe in [FinalizeResult.Success.meta] may be null if the
     * committed file cannot be opened by [MediaMetadataRetriever].
     */
    suspend fun finalizeFile(
        sourceFile: File,
        track: Track,
        format: AudioFormat,
        embedMetadata: Boolean = true,
        /**
         * What the catalog the file came from says it is, for a download from one Stash trusts
         * ([com.stash.data.download.files.CatalogFileTags.of] a match's source and its
         * [com.stash.data.download.lossless.SourceResult.catalog]). The file is then tagged with the
         * catalog's title, artist and album, and embeds (and keeps) the catalog's cover, whatever
         * cover the row has: a row still holding a YouTube video frame no longer puts that frame in
         * a FLAC. The file is still FILED under the row's own words ([track]), and the row is not
         * renamed.
         */
        catalog: com.stash.data.download.files.CatalogFileTags? = null,
    ): FinalizeResult = try {
        // Before the tags go in, so that they and the probe below are of the file as it is kept.
        rateLimit?.apply(sourceFile)
        var lookupBusy = false
        var tagged = false
        var art: File? = null
        if (embedMetadata) {
            val catalogCover = catalog?.details?.coverArtUrl?.takeIf { it.isNotBlank() }?.let { track.copy(albumArtUrl = it) }
            suspend fun resolve(of: Track): File? = runCatching { albumArtCache.resolveArt(of) }
                .onFailure { e ->
                    if (e is CancellationException) throw e
                    Log.w(TAG, "art resolve failed: ${e.message}")
                }
                .getOrNull()
            // The catalog's cover first; the row's own when the catalog has none or it can't be fetched.
            art = catalogCover?.let { resolve(it) } ?: resolve(track)
            runCatching { metadataEmbedder.embedMetadataReporting(sourceFile, track, art, catalog = catalog) }
                .onSuccess {
                    lookupBusy = it.lookupBusy
                    tagged = true
                }
                .onFailure { e ->
                    if (e is CancellationException) throw e
                    Log.w(TAG, "metadata embed failed: ${e.message}")
                }
        }
        val committed: CommittedTrack = fileOrganizer.commitDownload(
            tempFile = sourceFile,
            artist = track.artist,
            album = track.album.takeIf { it.isNotBlank() },
            title = track.title,
            // Library files get a lower-case extension, whatever case the source reports.
            format = format.fileExtension.ifBlank { format.codec.ifBlank { "flac" } }.lowercase(),
            // Lets the Per-playlist layout (#198) file the track under its
            // playlist folder; null/unknown ids fall back gracefully.
            trackId = track.id.takeIf { it > 0 },
        )
        val meta: AudioMetadata? = audioExtractor.extract(committed.filePath)
        runCatching { shrinkNew?.onSaved(committed.filePath.substringAfterLast('.').lowercase()) }.onFailure {
            if (it is CancellationException) throw it
            Log.w(TAG, "new song not queued to be made smaller: ${it.message}")
        }
        // A song with a row was marked by the embedder (by id). One without (search, single downloads) is marked
        // now, by the path it was committed to: the row is written right after, well before the pass looks.
        if (lookupBusy && track.id <= 0 && owed != null) {
            runCatching { owed?.addPath(committed.filePath) }.onFailure {
                if (it is CancellationException) throw it
                Log.w(TAG, "owed lookup not recorded for ${committed.filePath}: ${it.message}")
            }
        }
        // The cover just embedded, kept on the phone now that the file is in the library: the caller records it
        // with the row. Kept even when the tag pass failed: the cover is the song's all the same.
        val keptArtPath = artRecorder?.keep(art)
        FinalizeResult.Success(committed, meta, tagged = tagged, keptArtPath = keptArtPath)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        FinalizeResult.Failed(e.message ?: "finalize failed")
    }

    sealed interface FinalizeResult {
        /**
         * File was committed and probed.
         * [meta] is null only if [AudioDurationExtractor] could not
         * open the committed file (rare; file is still on disk and playable).
         *
         * @property tagged the tag pass succeeded. False when it failed or was skipped: the caller then
         *   leaves `metadata_embedded_at` unset, so the background re-tag tries the file again.
         * @property keptArtPath the embedded cover's copy kept on the phone (DownloadedArtRecorder), for
         *   the caller to record in the row; null when there was none.
         */
        data class Success(
            val committed: CommittedTrack,
            val meta: AudioMetadata?,
            val tagged: Boolean = true,
            val keptArtPath: String? = null,
        ) : FinalizeResult

        /** A fatal step (commit) failed; the temp file has been deleted by the caller. */
        data class Failed(val message: String) : FinalizeResult
    }

    companion object {
        private const val TAG = "TrackFinalizer"
    }
}
