package com.stash.data.download.files

import android.content.Context
import android.util.Base64
import android.util.Log
import com.stash.core.common.AppVersionProvider
import com.stash.core.data.library.FileWords
import com.stash.core.data.library.SongEdits
import com.stash.core.model.Track
import com.stash.data.download.backfill.TagLookupPass
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton

/**
 * What a tag pass came to.
 *
 * @property file the tagged file (the same path it was given).
 * @property lookupBusy the catalogue was too busy to ask about this song (a deep queue, or resting after a
 *   refusal), so its album, year, track number and genre may still be missing and are owed a later lookup.
 */
class EmbedReport(val file: File, val lookupBusy: Boolean)

/**
 * Embeds metadata (TITLE, ARTIST, ALBUMARTIST, ALBUM, ISRC, ENCODER)
 * and optional cover art into audio files using ffmpeg, plus the album,
 * year, track number and genre a catalogue knows when the file lacks
 * them ([ExtraTagSource]). Container-
 * agnostic — `-c copy` muxes the new metadata + picture stream into
 * the original codec without re-encoding.
 *
 * The ffmpeg binary is bundled by youtubedl-android as a native .so.
 * If tagging fails for any reason, the original untagged file is
 * preserved and the failure is reported to the caller.
 *
 * Vorbis-comment casing: writes each key twice (canonical
 * `ALBUMARTIST` + legacy `album_artist`) so both strict Vorbis
 * readers (Symfonium, some car head units) and ID3-style readers
 * (Plex, Foobar) see the value. ffmpeg normalises both forms to a
 * single atom/frame for M4A and MP3 containers, so the duplicate
 * is a no-op there.
 */
@Singleton
class MetadataEmbedder @Inject constructor(
    @ApplicationContext private val context: Context,
    private val appVersion: AppVersionProvider,
    private val extraTags: ExtraTagSource = ExtraTagSource.None,
    /** Songs saved without their catalogue lookup because it was busy, for [TagLookupPass] to fill in later. */
    private val owed: OwedTagLookups? = null,
    /** The songs the listener named: their files are tagged as any other's, and [SongFileWriter] puts their words in after. */
    private val songEdits: SongEdits? = null,
) {
    /** Test seam: asks for the later pass to run (WorkManager). */
    internal var scheduleOwedPass: () -> Unit = { TagLookupPass.schedule(context) }

    /** Test seam: asks for the listener's words to go into a file that has just come (WorkManager). */
    internal var scheduleEdits: () -> Unit = { SongFileWork.schedule(context, after = true) }

    /** Test seam: what a file's own tags already say (see [extraTagsFor]). */
    internal var readExisting: (File) -> ExistingTags = ::readExistingTags

    internal var renameFile: (File, File) -> Boolean = { source, target ->
        source.renameTo(target)
    }

    /** Test seam: how long one ffmpeg tag pass may run before it is killed. */
    internal var ffmpegTimeoutSec: Long = FFMPEG_TIMEOUT_SEC

    /** Test seam: the ffmpeg binary to run (the app's bundled one; a test points it at a real ffmpeg). */
    internal var ffmpegBinary: () -> File? = { resolveFfmpegBinary() }

    /** Test seam: the catalog tags a file already carries ([FlacCatalogTagReader]). */
    internal var readCatalogTags: (File) -> CatalogFileTags? = FlacCatalogTagReader::read

    /**
     * @param patient true for a background re-tag nobody waits on ([MetadataBackfillWorker]): the
     *   catalogue lookup may wait for its turn. A download in flight leaves it false and never
     *   waits more than about a second for the catalogue.
     */
    suspend fun embedMetadata(
        audioFile: File,
        track: Track,
        albumArtFile: File? = null,
        patient: Boolean = false,
    ): File = embedMetadataReporting(audioFile, track, albumArtFile, patient).file

    /**
     * [embedMetadata], and whether the catalogue was too busy to be asked (see [EmbedReport.lookupBusy]).
     *
     * @param catalog the tags of a download from a trusted catalog ([CatalogFileTags]): the file
     *   gets that catalog's title, artist and album in place of [track]'s, and, in a FLAC, the mark
     *   that says so. Null for every other tag pass; a FLAC that already carries the mark then
     *   keeps its catalog tags (they are read back and written again), so a later pass over the
     *   file (an owed catalogue lookup, the background re-tag) never puts the row's words over them.
     *
     * A song the listener edited (Edit details) is tagged as if they hadn't, so its new file has names of its own to go back
     * to; [SongFileWriter] is then owed their words. A [patient] pass over a file that has those already leaves its names.
     */
    suspend fun embedMetadataReporting(
        audioFile: File,
        track: Track,
        albumArtFile: File? = null,
        patient: Boolean = false,
        catalog: CatalogFileTags? = null,
    ): EmbedReport {
        val edit = if (track.id > 0) songEdits?.of(track.id) else null
        val first = edit?.let { track.copy(title = it.title, artist = it.artist, album = it.album, albumArtist = it.albumArtist) } ?: track
        val hasTheirs = patient && edit?.written != null
        // The song's cover is the one they chose: a file that was to stay as it was keeps its own.
        val art = albumArtFile.takeUnless { patient && edit?.cover != null && !edit.coverInFile }
        var tagged = false
        try {
            return tag(audioFile, first, art, patient, catalog, words = if (hasTheirs) WordChange.NONE else null).also { tagged = true }
        } finally {
            // A new file, also when it couldn't be tagged: it is kept all the same.
            if (edit != null && !patient && (edit.inFile || edit.cover != null)) withContext(NonCancellable) {
                songEdits?.change(track.id) { it?.copy(coverInFile = tagged && it.cover != null && art != null) }
                songEdits?.oweFile(track.id, cover = false)
                runCatching { scheduleEdits() }
            }
        }
    }

    /** The names [audioFile] carries. An [IOException] when it can't be read: that is not "has none". */
    suspend fun readWords(audioFile: File): FileWords = withContext(Dispatchers.IO) {
        val text = File.createTempFile("names_", ".txt", context.cacheDir)
        try {
            runFfmpeg(FfMetadata.args(audioFile.absolutePath, text.absolutePath, onStream = audioFile.extension.lowercase() in OPUS_OGG_EXTENSIONS), audioFile)
            FfMetadata.names(text.readText())
        } finally {
            text.delete()
        }
    }

    /** Writes [change] into [audioFile], [track]'s, with [cover] when there is one, and leaves its other tags as they are. */
    suspend fun changeWords(audioFile: File, track: Track, change: WordChange, cover: File?) {
        tag(audioFile, track, cover, patient = false, catalog = null, words = change, lookup = false)
    }

    /**
     * One tag pass.
     *
     * @param words the names to write; null for [track]'s, or its catalog's.
     * @param lookup whether the catalogue is asked for what the file lacks.
     */
    private suspend fun tag(
        audioFile: File,
        track: Track,
        albumArtFile: File?,
        patient: Boolean,
        catalog: CatalogFileTags?,
        words: WordChange?,
        lookup: Boolean = true,
    ): EmbedReport = withContext(Dispatchers.IO) {
        val catalogTags = if (words != null) null else catalog ?: runCatching { readCatalogTags(audioFile) }.getOrNull()
        // What the file is tagged with: the catalog's words over the row's, for a file from a catalog.
        val tagTrack = catalogTags?.over(track) ?: track
        val outputFile = File(
            audioFile.parent,
            "${audioFile.nameWithoutExtension}_tagged.${audioFile.extension}",
        )
        var backupFile: File? = null
        var opusPictureMetadataFile: File? = null
        var ownCoverFile: File? = null

        // The catalogue lookup is the one place before ffmpeg where a cancel can land (it suspends),
        // so it runs before anything is written to disk: a cancelled download leaves no sidecar.
        val asked = if (!lookup) Asked(null, false) else extraTagsFor(audioFile, tagTrack, patient)
        val extra = asked.tags

        // The background pass is only here for the lookup: when the catalogue still can't answer, the file is left as it is.
        if (patient && asked.busy) return@withContext EmbedReport(audioFile, true)

        // The catalogue was too busy to ask about this song: it is owed a lookup, for when downloads are quiet.
        // Recorded before anything is written (and so before a failure or cancel can skip it): the pass drops a
        // song that never reached the library.
        // Only a download in flight leaves a debt (the pass itself is patient), and only a song with a row.
        if (asked.busy && !patient && track.id > 0 && owed != null) {
            runCatching { owed.add(track.id) }
                .onSuccess { runCatching { scheduleOwedPass() } }
                .onFailure {
                    if (it is kotlinx.coroutines.CancellationException) throw it
                    Log.w(TAG, "owed lookup not recorded for ${track.id}: ${it.message}")
                }
        }

        try {
            // An Opus or Ogg file's cover is one of its Vorbis comments, and a tag pass rewrites them: a re-tag
            // with no cover to give (the backfill, a lookup pass, when the art can't be had) dropped it. The
            // file's own picture goes back in instead. MP3, M4A and FLAC keep theirs through `-c copy`.
            val art = albumArtFile?.takeIf { it.isFile && it.length() > 0 }
                ?: ownCoverToKeep(audioFile).also { ownCoverFile = it }

            // Issue #118: realistic album art (300–500KB JPEG → 400–700KB base64)
            // can push a single argv entry near or past Linux's MAX_ARG_STRLEN
            // (~128KB on most kernels), and when ffmpeg's exec() truncates that
            // entry the whole metadata pass silently fails — title/artist all
            // come back null. For Opus/Ogg we route the picture block through
            // a sidecar ffmetadata file whenever the base64 would be large, so
            // argv stays small regardless of cover size.
            opusPictureMetadataFile = prepareOpusPictureMetadataFile(audioFile, outputFile, art)

            val args = buildFfmpegArgs(
                audioFile, outputFile, tagTrack, art, appVersion,
                opusPictureMetadataFile = opusPictureMetadataFile,
                extraTags = extra,
                catalogSource = catalogTags?.source,
                words = words,
            )
            runFfmpeg(args, audioFile)

            if (!outputFile.exists() || outputFile.length() <= 0) {
                throw IOException("ffmpeg produced no output for ${audioFile.absolutePath}")
            }

            val backup = File.createTempFile(
                "stash_${audioFile.nameWithoutExtension}_untagged_",
                ".${audioFile.extension}",
                audioFile.parentFile,
            ).apply { delete() }
            backupFile = backup
            if (!renameFile(audioFile, backup)) {
                throw IOException("could not preserve original file ${audioFile.absolutePath}")
            }
            if (!renameFile(outputFile, audioFile)) {
                throw IOException("could not install tagged file ${audioFile.absolutePath}")
            }
            if (!backup.delete()) {
                Log.w(TAG, "could not delete backup file ${backup.absolutePath}")
            }
        } catch (e: Exception) {
            Log.w(TAG, "ffmpeg embed failed for ${audioFile.absolutePath}: ${e.message}", e)
            outputFile.delete()
            backupFile?.let { backup ->
                if (backup.exists() && !audioFile.exists()) {
                    if (!renameFile(backup, audioFile)) {
                        backup.copyTo(audioFile, overwrite = true)
                        backup.delete()
                    }
                }
            }
            throw e
        } finally {
            opusPictureMetadataFile?.delete()
            ownCoverFile?.delete()
        }

        EmbedReport(audioFile, asked.busy)
    }

    /** Runs the bundled ffmpeg with [args] over [audioFile] to its end; an [IOException] when it fails or hangs. */
    private suspend fun runFfmpeg(args: List<String>, audioFile: File) {
        val ffmpegPath = ffmpegBinary()
            ?: throw IOException("ffmpeg binary not found")
        val pb = ProcessBuilder(listOf(ffmpegPath.absolutePath) + args)
        // Keep stderr separate from stdout so we can log it verbatim on
        // failure — merging via redirectErrorStream(true) and then never
        // reading the stream is what hid the Opus `attached_pic` exit-234
        // failure during integration test development. Mirrors the pattern
        // in FFmpegBridgeImpl.measureLoudness.
        // Android's dynamic linker does NOT auto-search the executable's
        // directory for sibling .so files. The bundled ffmpeg needs
        // libc++_shared.so and the libav*.so siblings that youtubedl-android
        // extracts into noBackupFilesDir/youtubedl-android/packages/.
        // Without LD_LIBRARY_PATH the process fails to launch with
        // "CANNOT LINK EXECUTABLE ... library libc++_shared.so not found".
        // Mirrors FFmpegBridgeImpl.ldLibraryPath().
        pb.environment()["LD_LIBRARY_PATH"] = ldLibraryPath()
        val process = pb.start()

        // Drain both streams AT ONCE, each on its own thread. Reading stdout
        // to EOF before touching stderr deadlocked: ffmpeg writes nothing to
        // stdout (the output is a file), so that read only returns at exit,
        // while ffmpeg itself blocks once stderr's ~64 KB pipe fills, which
        // per-packet warnings on a slightly broken file easily do. The stuck
        // thread held one of DownloadManager's download slots for good, and
        // hung MetadataBackfillWorker on the first such file.
        val stdoutDrain = StreamDrain(process.inputStream)
        val stderrDrain = StreamDrain(process.errorStream)
        val exit = try {
            // Interruptible, so a cancelled download or a stopped backfill
            // stops waiting; the finally below then kills ffmpeg.
            val finished = runInterruptible {
                process.waitFor(ffmpegTimeoutSec, TimeUnit.SECONDS)
            }
            if (!finished) {
                throw IOException("ffmpeg timed out after ${ffmpegTimeoutSec}s for ${audioFile.absolutePath}")
            }
            process.exitValue()
        } finally {
            // A no-op once ffmpeg has exited; otherwise (timeout, cancellation)
            // it frees the process and lets the drain threads hit EOF.
            process.destroyForcibly()
        }
        val stdout = stdoutDrain.text()
        val stderr = stderrDrain.text()

        if (exit != 0) {
            Log.w(TAG, "ffmpeg exited $exit for ${audioFile.absolutePath} (args: ${args.take(8)}...)")
            if (stderr.isNotBlank()) {
                Log.w(TAG, "ffmpeg stderr: ${stderr.take(500)}")
            }
            if (stdout.isNotBlank()) {
                Log.d(TAG, "ffmpeg stdout: ${stdout.take(200)}")
            }
            throw IOException("ffmpeg exited $exit for ${audioFile.absolutePath}")
        }
    }

    /**
     * The picture already in [audioFile], copied to a file in the app's cache folder for this pass
     * (not beside the song: a process killed mid-pass leaves no stray picture in the music folder),
     * when it is an Opus or Ogg file that has one ([OggCoverReader]); null otherwise. The caller
     * deletes the file.
     */
    private suspend fun ownCoverToKeep(audioFile: File): File? {
        if (audioFile.extension.lowercase() !in OPUS_OGG_EXTENSIONS) return null
        val picture = OggCoverReader.read(audioFile) ?: return null
        return File.createTempFile("owncover_", ".jpg", context.cacheDir).apply { writeBytes(picture) }
    }

    /**
     * For Opus/Ogg outputs with cover art, decide whether the
     * `METADATA_BLOCK_PICTURE` Vorbis comment should travel through a
     * sidecar ffmetadata file rather than an inline `-metadata` argv
     * entry. Returns the file when the base64 picture block exceeds
     * [MAX_INLINE_PICTURE_BASE64_BYTES], `null` otherwise (M4A/MP3/FLAC
     * always return null — they use `attached_pic` instead).
     */
    private fun prepareOpusPictureMetadataFile(
        audioFile: File,
        outputFile: File,
        albumArtFile: File?,
    ): File? {
        val outputExt = outputFile.extension.lowercase()
        if (outputExt !in OPUS_OGG_EXTENSIONS) return null
        if (albumArtFile == null || !albumArtFile.exists() || albumArtFile.length() <= 0) return null

        return try {
            val pictureBlock = FlacPictureBlock.build(albumArtFile.readBytes())
            val base64Block = Base64.encodeToString(pictureBlock, Base64.NO_WRAP)
            if (base64Block.length <= MAX_INLINE_PICTURE_BASE64_BYTES) return null

            val metaFile = File(audioFile.parent, "${audioFile.nameWithoutExtension}_picmeta.ffmetadata")
            // The leading `;FFMETADATA1` magic line is required by ffmpeg's
            // ffmetadata demuxer. Everything else is a plain key=value pair.
            // METADATA_BLOCK_PICTURE base64 has no newlines (NO_WRAP) and no
            // `;`/`#`/`=` ambiguity past the first `=`, so no escaping needed.
            metaFile.writeText(";FFMETADATA1\nMETADATA_BLOCK_PICTURE=$base64Block\n")
            metaFile
        } catch (e: Exception) {
            Log.w(TAG, "ffmetadata picture-file build failed for ${audioFile.absolutePath}: ${e.message}")
            null
        }
    }

    /**
     * The album, year, track number and genre a catalogue knows and the
     * file does not say: a source that hands over a bare stream leaves a
     * file with only its title and artist, which sorts poorly in any
     * music library. A file that already carries them (a source that
     * tags its own files) is not looked up at all. No answer, or any
     * failure, is `null`: the file is tagged with what Stash knows.
     */
    private suspend fun extraTagsFor(audioFile: File, track: Track, patient: Boolean): Asked {
        if (extraTags === ExtraTagSource.None) return Asked(null, false)
        return try {
            val existing = readExisting(audioFile)
            if (existing.isComplete(track)) return Asked(null, false)
            // The file's own length beats the library's, which is sometimes wrong (283 s for a 309 s file).
            val asking = existing.durationMs.takeIf { it > 0 }?.let { track.copy(durationMs = it) } ?: track
            when (val answer = extraTags.ask(asking, patient)) {
                is CatalogueAnswer.Found -> Asked(answer.tags.onlyBlanks(existing, track).takeUnless { it.isEmpty }, false)
                CatalogueAnswer.NoMatch -> Asked(null, false)
                CatalogueAnswer.Busy -> Asked(null, true)
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "extra tags skipped for ${audioFile.name}: ${e.message}")
            Asked(null, false)
        }
    }

    /** What [extraTagsFor] came to: the tags to write, and whether the catalogue was too busy to ask. */
    private class Asked(val tags: ExtraTags?, val busy: Boolean)

    private fun readExistingTags(file: File): ExistingTags {
        val retriever = android.media.MediaMetadataRetriever()
        return try {
            retriever.setDataSource(file.absolutePath)
            fun raw(key: Int): String? = retriever.extractMetadata(key)
            ExistingTags.fromRaw(
                album = raw(android.media.MediaMetadataRetriever.METADATA_KEY_ALBUM),
                genre = raw(android.media.MediaMetadataRetriever.METADATA_KEY_GENRE),
                year = raw(android.media.MediaMetadataRetriever.METADATA_KEY_YEAR),
                date = raw(android.media.MediaMetadataRetriever.METADATA_KEY_DATE),
                trackNumber = raw(android.media.MediaMetadataRetriever.METADATA_KEY_CD_TRACK_NUMBER),
                extension = file.extension,
                durationMs = raw(android.media.MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull(),
            )
        } catch (e: Exception) {
            // Unreadable here is not "has no tags": claim nothing, add nothing a source may have written.
            ExistingTags(hasGenre = true, hasYear = true, hasTrackNumber = true, album = "?")
        } finally {
            runCatching { retriever.release() }
        }
    }

    private fun resolveFfmpegBinary(): File? {
        val nativeDir = context.applicationInfo.nativeLibraryDir
        val candidates = listOf("libffmpeg.so", "libffmpeg.zip.so")
        return candidates.map { File(nativeDir, it) }.firstOrNull { it.exists() }
    }

    /**
     * Reconstructs the `LD_LIBRARY_PATH` that youtubedl-android sets
     * internally so the bundled ffmpeg can dlopen its sibling .so files
     * (libc++_shared.so, libav*.so). Order mirrors FFmpegBridgeImpl —
     * see core/data/.../FFmpegBridge.kt#ldLibraryPath for the precedent.
     */
    private fun ldLibraryPath(): String {
        val base = File(context.noBackupFilesDir, "youtubedl-android/packages")
        return buildString {
            append(File(base, "python/usr/lib").absolutePath); append(':')
            append(File(base, "ffmpeg/usr/lib").absolutePath); append(':')
            append(File(base, "aria2c/usr/lib").absolutePath)
        }
    }

    /**
     * Reads [stream] to EOF on a daemon thread, keeping the first [MAX_CAPTURE_CHARS]
     * characters for the failure log and discarding the rest, so a chatty ffmpeg
     * can neither block on a full pipe nor grow this buffer without bound.
     */
    private class StreamDrain(stream: InputStream) {
        private val captured = StringBuilder()
        private val thread = Thread {
            try {
                stream.bufferedReader().use { reader ->
                    val buf = CharArray(4096)
                    while (true) {
                        val n = reader.read(buf)
                        if (n < 0) break
                        synchronized(captured) {
                            val room = MAX_CAPTURE_CHARS - captured.length
                            if (room > 0) captured.append(buf, 0, minOf(n, room))
                        }
                    }
                }
            } catch (_: IOException) {
                // Stream closed under us (process destroyed): what we have is enough.
            }
        }.apply { isDaemon = true; start() }

        /** What was captured; waits briefly for the drain to reach EOF. */
        fun text(): String {
            thread.join(DRAIN_JOIN_MS)
            return synchronized(captured) { captured.toString() }
        }
    }

    companion object {
        private const val TAG = "MetadataEmbedder"

        /**
         * Generous: `-c copy` remuxes even a 140 MB hi-res FLAC in seconds. Past
         * this, ffmpeg is hung, and it would otherwise hold a download slot forever.
         */
        private const val FFMPEG_TIMEOUT_SEC = 120L

        /** First characters of each ffmpeg stream kept for logging. */
        private const val MAX_CAPTURE_CHARS = 8 * 1024

        /** How long to wait for a drain thread after ffmpeg exits. */
        private const val DRAIN_JOIN_MS = 2_000L

        // Containers that don't support ffmpeg's `-disposition:v:0 attached_pic`
        // mapping (mux fails with exit 234). Tag writing still works for these.
        private val OPUS_OGG_EXTENSIONS = setOf("opus", "ogg")

        // Containers that take tags but no cover (see buildFfmpegArgs).
        private val NO_PICTURE_EXTENSIONS = setOf("webm")
        private val MP4_EXTENSIONS = setOf("m4a", "mp4", "m4b", "aac")

        // Issue #118 threshold: max base64 length we'll inline into argv before
        // switching to the ffmetadata-file fallback. Linux MAX_ARG_STRLEN is
        // ~128KB on most kernels — 64KB leaves plenty of headroom and keeps
        // realistic Spotify/YT cover art (~400–700KB base64) on the safe path.
        internal const val MAX_INLINE_PICTURE_BASE64_BYTES = 64 * 1024

        private fun sanitize(value: String): String =
            value.replace(Regex("[\\x00-\\x1f]"), "")

        /**
         * Pure helper — builds the ffmpeg argv list for the embed
         * pass. Extracted so unit tests can exercise the tag-writing
         * logic without spawning a process. Internal `companion`
         * visibility intentional: only the embedder + its tests
         * need this.
         *
         * [opusPictureMetadataFile] short-circuits the inline
         * `METADATA_BLOCK_PICTURE` arg in favour of `-i <file>
         * -map_metadata 1`, which side-steps argv length limits when
         * the picture block is large (issue #118).
         */
        internal fun buildFfmpegArgs(
            audioFile: File,
            outputFile: File,
            track: Track,
            albumArtFile: File?,
            appVersion: AppVersionProvider,
            opusPictureMetadataFile: File? = null,
            extraTags: ExtraTags? = null,
            /**
             * The source of a file tagged from a trusted catalog ([CatalogFileTags.source]): written as
             * the [com.stash.core.model.CatalogDisplay.FILE_TAG] comment of a FLAC, which marks the
             * title, artist and album above as that catalog's own. No other container takes the mark.
             */
            catalogSource: String? = null,
            /** The names to write, in place of [track]'s: an edited song's file keeps those the listener didn't change. */
            words: WordChange? = null,
        ): List<String> = buildList {
            add("-i"); add(audioFile.absolutePath)

            // Opus / Ogg containers don't accept attached_pic in current ffmpeg
            // (mux fails with exit 234). For those containers the standard
            // Vorbis-comment way to carry cover art is METADATA_BLOCK_PICTURE:
            // a base64-encoded FLAC Picture block, passed via -metadata. All
            // other containers (M4A, MP3, FLAC) keep using the attached_pic
            // stream mapping. Fixes rawnaldclark/Stash#95.
            //
            // A `.webm` (a YouTube download whose remux to `.opus` failed) takes no picture at all: its muxer
            // refuses an attached picture ("Only VP8 or VP9 or AV1 video ... are supported for WebM"), which
            // failed the whole pass and left YouTube's tags, and Android reads no cover from it either. It
            // gets the tags alone, container-level like Matroska's own; its cover is the one the download
            // keeps on the phone (DownloadedArtRecorder).
            val outputExt = outputFile.extension.lowercase()
            val takesPicture = outputExt !in NO_PICTURE_EXTENSIONS
            val supportsAttachedPic = outputExt !in OPUS_OGG_EXTENSIONS && takesPicture
            val hasArt = takesPicture && albumArtFile != null && albumArtFile.exists() && albumArtFile.length() > 0
            val useMetadataFileFallback = outputExt in OPUS_OGG_EXTENSIONS && opusPictureMetadataFile != null

            // Ogg and Opus files carry their tags (Vorbis comments) on the audio stream. When the source already
            // has some, ffmpeg's muxer writes THOSE and ignores container-level `-metadata`: a file yt-dlp tagged
            // (GENRE=Music, DATE=20160406, TITLE=<the video's>) kept every old value and took none of ours. A
            // stream-level `-metadata:s:a:0 key=value` replaces the key whatever its case (GENRE or genre: one
            // comment is left, not two) and keeps the stream's other tags. Checked with ffmpeg 7.0.1, the version
            // the app bundles, and 8.1. MP3, M4A and FLAC take container-level tags and keep `-metadata`.
            val tagFlag = if (outputExt in OPUS_OGG_EXTENSIONS) "-metadata:s:a:0" else "-metadata"

            if (supportsAttachedPic && hasArt) {
                add("-i"); add(albumArtFile.absolutePath)
                add("-map"); add("0:a")
                add("-map"); add("1:0")
                add("-disposition:v:0"); add("attached_pic")
            } else if (useMetadataFileFallback) {
                // ffmetadata sidecar carries METADATA_BLOCK_PICTURE without
                // bloating argv. `-map_metadata 1` lifts the global tags from
                // the sidecar; the inline `-metadata title=…` flags below
                // still override / extend per-key, which is what we want.
                //
                // The tags go on the audio STREAM here, not the container, and the sidecar is mapped onto
                // the stream too (see [tagFlag]). The stream's own tags come first, so mapping the sidecar
                // does not wipe them: an explicit stream mapping replaces what ffmpeg would copy by itself.
                add("-i"); add(opusPictureMetadataFile.absolutePath)
                add("-map_metadata:s:a:0"); add("0:s:a:0")
                add("-map_metadata:s:a:0"); add("1:g")
            }

            // ffmpeg reads the cover in an Ogg or Opus file's comments as a picture stream. The `.ogg` muxer
            // takes that stream by default and cannot hold it ("Unsupported codec id", exit -22), so a re-tag
            // of a Vorbis file that had a cover failed outright. Only the audio goes through: the cover goes
            // back in as a comment. After every `-i`, since `-map` is an output option.
            if (outputExt in OPUS_OGG_EXTENSIONS) {
                add("-map"); add("0:a")
            }

            if (words != null) {
                words.title?.let { add(tagFlag); add("title=${sanitize(it)}") }
                words.artist?.let { add(tagFlag); add("artist=${sanitize(it)}") }
                words.album?.let { add(tagFlag); add("album=${sanitize(it)}") }
            } else {
                add(tagFlag); add("title=${sanitize(track.title)}")
                add(tagFlag); add("artist=${sanitize(track.artist)}")

                if (track.album.isNotEmpty()) {
                    add(tagFlag); add("album=${sanitize(track.album)}")
                } else if (!extraTags?.album.isNullOrBlank()) {
                    add(tagFlag); add("album=${sanitize(extraTags!!.album)}")
                }
            }

            // What a catalogue added for the file's blanks. ffmpeg writes
            // these under each container's own names (GENRE / DATE /
            // TRACKNUMBER / DISCNUMBER in FLAC and Opus).
            extraTags?.let { extra ->
                if (extra.genre.isNotBlank()) { add(tagFlag); add("genre=${sanitize(extra.genre)}") }
                extra.year?.let { add(tagFlag); add("date=$it") }
                extra.trackNumber?.let { add(tagFlag); add("track=$it") }
                extra.discNumber?.let { add(tagFlag); add("disc=$it") }
            }

            val effectiveAlbumArtist = if (words != null) words.albumArtist else track.albumArtist.ifBlank { track.artist }.ifEmpty { null }
            if (effectiveAlbumArtist != null) {
                add(tagFlag); add("ALBUMARTIST=${sanitize(effectiveAlbumArtist)}")
                add(tagFlag); add("album_artist=${sanitize(effectiveAlbumArtist)}")
            }

            track.isrc?.takeIf { it.isNotBlank() && words == null }?.let {
                add(tagFlag); add("ISRC=${sanitize(it)}")
            }

            add(tagFlag); add("ENCODER=Stash ${appVersion.versionName}")

            if (!catalogSource.isNullOrBlank() && CatalogFileTags.marks(outputExt)) {
                add(tagFlag); add("${com.stash.core.model.CatalogDisplay.FILE_TAG}=${sanitize(catalogSource)}")
            }

            // Opus / Ogg cover art: build a FLAC Picture block from the JPEG
            // bytes, base64-encode it (NO_WRAP — ffmpeg's metadata value parser
            // doesn't tolerate newlines), and ship it as the standard
            // METADATA_BLOCK_PICTURE Vorbis comment. Plex / Foobar2000 /
            // Symfonium / car stereos all read this per the Vorbis-comment
            // spec. Avoids the attached_pic mux path that fails with exit 234
            // on Ogg containers.
            //
            // Skipped when the caller routed the picture through a sidecar
            // ffmetadata file (issue #118 — large base64 blocks overflow argv).
            if (outputExt in OPUS_OGG_EXTENSIONS && hasArt && !useMetadataFileFallback) {
                try {
                    val pictureBlock = FlacPictureBlock.build(albumArtFile.readBytes())
                    val base64Block = Base64.encodeToString(pictureBlock, Base64.NO_WRAP)
                    add(tagFlag); add("METADATA_BLOCK_PICTURE=$base64Block")
                } catch (e: Exception) {
                    Log.w(TAG, "FlacPictureBlock build failed for ${audioFile.absolutePath}: ${e.message}")
                }
            }

            add("-c"); add("copy")
            add("-y")
            add(outputFile.absolutePath)
        }
    }
}
