package com.stash.app

import coil3.ImageLoader
import coil3.ImageSource
import coil3.decode.DataSource
import coil3.fetch.FetchResult
import coil3.fetch.Fetcher
import coil3.request.Options
import com.stash.core.model.EmbeddedArtSource
import com.stash.data.download.files.EmbeddedPictureReader
import okio.Buffer
import okio.FileSystem
import java.io.FileNotFoundException

/**
 * Draws a cover addressed INTO a downloaded audio file (`embedded:<path>`,
 * [EmbeddedArtSource] — the address the "Read from audio files" and
 * "Embedded picture, copy as backup" storage modes record, #928): the
 * picture embedded in the file's own tags, read with the same
 * [EmbeddedPictureReader] the downloaded-art backfill mines files with.
 *
 * Registered app-wide in [CoilConfiguration], so every Coil surface —
 * library rows, Now Playing, the ambient palette, the widget — draws these
 * addresses through the one pipeline, and Coil's memory cache keeps a
 * decoded copy per address, so a cover already on screen costs no re-read.
 * The read is IO-bound and runs on Coil's dispatchers, never the UI
 * thread; a file with no picture (or a gone file) is a failed fetch, so
 * the row shows its placeholder and a later successful read is not served
 * stale — Coil does not cache failures.
 */
class EmbeddedArtFetcher private constructor(
    private val data: String,
    private val reader: EmbeddedPictureReader,
) : Fetcher {

    override val cacheKey: String = data

    override suspend fun fetch(): FetchResult {
        val audioPath = EmbeddedArtSource.audioPathOf(data)
        val bytes = reader.read(audioPath)
            ?: throw FileNotFoundException("no embedded picture in $audioPath")
        return FetchResult.OfSource(
            source = ImageSource(source = Buffer().write(bytes), fileSystem = FileSystem.SYSTEM),
            mimeType = null,
            dataSource = DataSource.LOCAL,
        )
    }

    /** Claims exactly the `embedded:` addresses; every other model passes through untouched. */
    class Factory(private val reader: EmbeddedPictureReader) : Fetcher.Factory<String> {
        override fun create(data: String, options: Options, imageLoader: ImageLoader): Fetcher? =
            if (EmbeddedArtSource.isEmbedded(data)) EmbeddedArtFetcher(data, reader) else null
    }
}
