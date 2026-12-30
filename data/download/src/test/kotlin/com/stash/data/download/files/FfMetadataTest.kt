package com.stash.data.download.files

import com.google.common.truth.Truth.assertThat
import com.stash.core.data.library.FileWords
import org.junit.Test

/** A file's names, as ffmpeg writes them out. */
class FfMetadataTest {
    @Test fun `the names are read whatever their case, their escapes undone`() {
        val text = """
            ;FFMETADATA1
            major_brand=M4A
            title=A \= "b"\; \#c \\d
            ARTIST=Mira Okafor
            Album=Night\
            Market
            ALBUM_ARTIST=Mira
            ALBUMARTIST=Somebody
            encoder=Lavf60.16.101
            [CHAPTER]
            title=Side two
        """.trimIndent()
        assertThat(FfMetadata.names(text)).isEqualTo(FileWords("A = \"b\"; #c \\d", "Mira Okafor", "Night\nMarket", "Mira"))
    }

    @Test fun `a file with no names has none, and the first of a repeated one counts`() {
        assertThat(FfMetadata.names(";FFMETADATA1\nencoder=Lavf60.16.101\n")).isEqualTo(FileWords())
        assertThat(FfMetadata.names(";FFMETADATA1\r\nTITLE=One\r\ntitle=Two\r\nALBUMARTIST=A")).isEqualTo(FileWords(title = "One", albumArtist = "A"))
    }

    @Test fun `Ogg and Opus files keep their names on the audio stream`() {
        assertThat(FfMetadata.args("/m/a.opus", "/c/n.txt", onStream = true)).containsAtLeast("-map_metadata", "0:s:a:0").inOrder()
        assertThat(FfMetadata.args("/m/a.flac", "/c/n.txt", onStream = false)).containsAtLeast("-map_metadata", "0").inOrder()
    }
}
