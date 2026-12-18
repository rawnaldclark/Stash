package com.stash.data.download.files

import com.google.common.truth.Truth.assertThat
import com.stash.core.common.AppVersionProvider
import com.stash.core.model.CatalogDetails
import com.stash.core.model.CatalogDisplay
import com.stash.core.model.Track
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File

/**
 * The tags of a file downloaded from a trusted catalog: the catalog's words over the row's
 * ([CatalogFileTags.over]), the mark a FLAC carries ([MetadataEmbedder.buildFfmpegArgs]), and the
 * mark read back from a file ([FlacCatalogTagReader]) so a later tag pass keeps them.
 */
class CatalogFileTagsTest {

    @get:Rule val tmp = TemporaryFolder()

    private val version = object : AppVersionProvider {
        override val versionName: String = "test"
        override val versionCode: Int = 1
    }

    private val row = Track(
        id = 9, title = "Artist - Song (Official Video)", artist = "ArtistVEVO", album = "",
        albumArtUrl = "https://i.ytimg.com/vi/abc/maxresdefault.jpg", isrc = "USRC17607839",
    )

    // ── The catalog's words over the row's ──────────────────────────────────

    @Test fun `the catalog's title, artist and album go over the row's, and nothing else changes`() {
        val tagged = CatalogFileTags("tidal", CatalogDetails("Song (Remastered 2011)", "Artist", "The Album", "https://c/x.jpg")).over(row)

        assertThat(tagged.title).isEqualTo("Song (Remastered 2011)")
        assertThat(tagged.artist).isEqualTo("Artist")
        assertThat(tagged.album).isEqualTo("The Album")
        assertThat(tagged.copy(title = row.title, artist = row.artist, album = row.album)).isEqualTo(row)
    }

    @Test fun `what the catalog did not say stays the row's`() {
        val albumRow = row.copy(album = "Row Album")
        val tagged = CatalogFileTags("tidal", CatalogDetails("Song")).over(albumRow)

        assertThat(tagged.title).isEqualTo("Song")
        assertThat(tagged.artist).isEqualTo("ArtistVEVO")
        assertThat(tagged.album).isEqualTo("Row Album")
    }

    @Test fun `no details or no source means no catalog tags`() {
        assertThat(CatalogFileTags.of("tidal", null)).isNull()
        assertThat(CatalogFileTags.of(null, CatalogDetails("Song"))).isNull()
        assertThat(CatalogFileTags.of(" ", CatalogDetails("Song"))).isNull()
        assertThat(CatalogFileTags.of("qbdlx", CatalogDetails("Song"))).isEqualTo(CatalogFileTags("qbdlx", CatalogDetails("Song")))
    }

    // ── The mark in the ffmpeg arguments ────────────────────────────────────

    private fun args(ext: String, source: String?, track: Track = row) = MetadataEmbedder.buildFfmpegArgs(
        audioFile = File("/tmp/in.$ext"), outputFile = File("/tmp/out.$ext"), track = track,
        albumArtFile = null, appVersion = version, catalogSource = source,
    )

    @Test fun `a FLAC tagged from a catalog carries the mark`() {
        val args = args("flac", "tidal")
        assertThat(args.zipWithNext()).contains("-metadata" to "${CatalogDisplay.FILE_TAG}=tidal")
        assertThat(args("flac", "addon:official")).contains("${CatalogDisplay.FILE_TAG}=addon:official")
    }

    @Test fun `no other container takes the mark, and no file is marked without a source`() {
        for (ext in listOf("m4a", "opus", "ogg", "mp3", "webm", "wav")) {
            assertThat(args(ext, "tidal").none { it.startsWith(CatalogDisplay.FILE_TAG) }).isTrue()
        }
        assertThat(args("flac", null).none { it.startsWith(CatalogDisplay.FILE_TAG) }).isTrue()
        assertThat(args("flac", " ").none { it.startsWith(CatalogDisplay.FILE_TAG) }).isTrue()
        assertThat(CatalogFileTags.marks("flac")).isTrue()
        assertThat(CatalogFileTags.marks("FLAC")).isTrue()
        assertThat(CatalogFileTags.marks("m4a")).isFalse()
    }

    @Test fun `the catalog's words are what the file's tags say`() {
        val catalog = CatalogFileTags("tidal", CatalogDetails("Song (Live at Wembley)", "Artist", "Live Album"))
        val args = args("flac", catalog.source, catalog.over(row))

        assertThat(args).contains("title=Song (Live at Wembley)")
        assertThat(args).contains("artist=Artist")
        assertThat(args).contains("album=Live Album")
        assertThat(args).contains("ISRC=USRC17607839")
        assertThat(args.none { "Official Video" in it || "VEVO" in it }).isTrue()
    }

    // ── The mark read back from a file ──────────────────────────────────────

    @Test fun `a marked FLAC gives its catalog tags back`() {
        val file = flac(comments("TITLE=Song (Acoustic)", "ARTIST=Artist", "ALBUM=The Album", "${CatalogDisplay.FILE_TAG}=tidal", "ENCODER=Stash 1"))

        assertThat(FlacCatalogTagReader.read(file))
            .isEqualTo(CatalogFileTags("tidal", CatalogDetails("Song (Acoustic)", "Artist", "The Album")))
    }

    @Test fun `comment names are read whatever their case, and the first of a repeated one counts`() {
        val file = flac(comments("title=Song", "Artist=First", "ARTIST=Second", "stash_catalog=qbdlx"))

        assertThat(FlacCatalogTagReader.read(file)).isEqualTo(CatalogFileTags("qbdlx", CatalogDetails("Song", "First")))
    }

    @Test fun `the comments are found after other blocks, a picture included`() {
        val file = flac(comments("TITLE=Song", "ARTIST=Artist", "${CatalogDisplay.FILE_TAG}=addon:official"), before = listOf(0 to ByteArray(34), 6 to ByteArray(50_000), 3 to ByteArray(18)))

        assertThat(FlacCatalogTagReader.read(file)?.source).isEqualTo("addon:official")
    }

    @Test fun `a file with no mark, no title, or that is not a FLAC gives nothing`() {
        assertThat(FlacCatalogTagReader.read(flac(comments("TITLE=Song", "ARTIST=Artist")))).isNull()
        assertThat(FlacCatalogTagReader.read(flac(comments("ARTIST=Artist", "${CatalogDisplay.FILE_TAG}=tidal")))).isNull()
        assertThat(FlacCatalogTagReader.read(flac(comments("TITLE=Song", "${CatalogDisplay.FILE_TAG}=")))).isNull()
        assertThat(FlacCatalogTagReader.read(flac(null))).isNull()
        // The same bytes under another extension are not read: only a FLAC is marked.
        val asOpus = flac(comments("TITLE=Song", "${CatalogDisplay.FILE_TAG}=tidal")).let { f -> File(f.parentFile, "x.opus").also { f.copyTo(it) } }
        assertThat(FlacCatalogTagReader.read(asOpus)).isNull()
        val notFlac = tmp.newFile("fake.flac").apply { writeText("ID3 this is not a flac file at all") }
        assertThat(FlacCatalogTagReader.read(notFlac)).isNull()
        assertThat(FlacCatalogTagReader.read(File(tmp.root, "missing.flac"))).isNull()
    }

    @Test fun `a cut-off or lying file gives nothing and does not throw`() {
        val whole = flac(comments("TITLE=Song", "ARTIST=Artist", "${CatalogDisplay.FILE_TAG}=tidal")).readBytes()
        // 56: inside the comment block (4 + a 38-byte STREAMINFO block + the 4-byte header + 10).
        for (cut in listOf(3, 4, 6, 8, 20, 56)) {
            val file = tmp.newFile("cut$cut.flac").apply { writeBytes(whole.copyOf(cut)) }
            assertThat(FlacCatalogTagReader.read(file)).isNull()
        }
        // A comment count and lengths that point past the block.
        assertThat(FlacCatalogTagReader.parse(byteArrayOf(4, 0, 0, 0, 'a'.code.toByte()))).isNull()
        assertThat(FlacCatalogTagReader.parse(le(0) + le(5) + le(1000) + "TITLE=x".toByteArray())).isNull()
        assertThat(FlacCatalogTagReader.parse(ByteArray(0))).isNull()
    }

    // ── A FLAC's metadata blocks, by hand ───────────────────────────────────

    private var n = 0

    /** A FLAC file: the marker, [before] blocks (type to body), then the VORBIS_COMMENT block [comments] when given. */
    private fun flac(comments: ByteArray?, before: List<Pair<Int, ByteArray>> = listOf(0 to ByteArray(34))): File {
        val out = ByteArrayOutputStream()
        out.write("fLaC".toByteArray())
        val blocks = before + listOfNotNull(comments?.let { 4 to it })
        blocks.forEachIndexed { i, (type, body) ->
            val last = if (i == blocks.lastIndex) 0x80 else 0
            out.write(byteArrayOf((last or type).toByte(), (body.size shr 16).toByte(), (body.size shr 8).toByte(), body.size.toByte()))
            out.write(body)
        }
        out.write(ByteArray(64)) // "audio"
        return tmp.newFile("song${n++}.flac").apply { writeBytes(out.toByteArray()) }
    }

    private fun comments(vararg entries: String): ByteArray {
        val out = ByteArrayOutputStream()
        val vendor = "Lavf60".toByteArray()
        out.write(le(vendor.size)); out.write(vendor)
        out.write(le(entries.size))
        for (e in entries) {
            val b = e.toByteArray()
            out.write(le(b.size)); out.write(b)
        }
        return out.toByteArray()
    }

    private fun le(v: Int) = byteArrayOf(v.toByte(), (v shr 8).toByte(), (v shr 16).toByte(), (v shr 24).toByte())
}
