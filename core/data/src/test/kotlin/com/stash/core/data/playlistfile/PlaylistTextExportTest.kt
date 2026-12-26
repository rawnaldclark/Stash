package com.stash.core.data.playlistfile

import com.google.common.truth.Truth.assertThat
import com.stash.core.data.weblink.handoff.WireSong
import com.stash.core.model.Track
import org.junit.Test

/** Issue #1111: a playlist saved as a text file, a song a line. */
class PlaylistTextExportTest {
    private fun track(artist: String, title: String) = Track(title = title, artist = artist)

    @Test fun `each song is one Artist - Title line, in the playlist's order`() {
        val text = PlaylistTextExport.text(
            listOf(
                track("Radiohead", "Paranoid Android"),
                track("Daft Punk, Pharrell Williams", "Get Lucky - Radio Edit"),
                track("Björk", "Jóga"),
            ),
        )
        assertThat(text).isEqualTo(
            "Radiohead - Paranoid Android\n" +
                "Daft Punk, Pharrell Williams - Get Lucky - Radio Edit\n" +
                "Björk - Jóga\n",
        )
    }

    @Test fun `line breaks and tabs in a song's words never split it over two lines`() {
        val text = PlaylistTextExport.text(listOf(track("The\tBand ", "Up on\r\nCripple   Creek")))
        assertThat(text).isEqualTo("The Band - Up on Cripple Creek\n")
    }

    @Test fun `a song with no artist is its title alone, one with no title is left out`() {
        val tracks = listOf(track("", "Voice memo"), track("Someone", "  "), track("Air", "La femme d'argent"))
        assertThat(PlaylistTextExport.text(tracks)).isEqualTo("Voice memo\nAir - La femme d'argent\n")
        assertThat(PlaylistTextExport.count(tracks)).isEqualTo(2)
    }

    @Test fun `an empty playlist is an empty file with no songs`() {
        assertThat(PlaylistTextExport.text(emptyList())).isEmpty()
        assertThat(PlaylistTextExport.count(emptyList())).isEqualTo(0)
    }

    @Test fun `Stash's own import reads the file back as the same songs`() {
        val tracks = listOf(
            track("Radiohead", "Paranoid Android"),
            track("Daft Punk", "Digital Love - 2001 Remaster"),
            track("Earth, Wind & Fire", "September"),
            track("10cc", "I'm Not in Love"),
            track("Земфира", "Хочешь?"),
        )
        val bytes = PlaylistTextExport.text(tracks).toByteArray(Charsets.UTF_8)
        val file = PlaylistFileParser.parse(bytes, PlaylistTextExport.fileName("Road trip"))
        assertThat(file.format).isEqualTo(PlaylistFileFormat.TEXT)
        assertThat(file.songs).containsExactly(
            WireSong("Paranoid Android", "Radiohead", null, null),
            WireSong("Digital Love - 2001 Remaster", "Daft Punk", null, null),
            WireSong("September", "Earth, Wind & Fire", null, null),
            WireSong("I'm Not in Love", "10cc", null, null),
            WireSong("Хочешь?", "Земфира", null, null),
        ).inOrder()
    }

    @Test fun `the file is named for the playlist, without characters a file name can't hold`() {
        assertThat(PlaylistTextExport.fileName("Road trip")).isEqualTo("Road trip.txt")
        assertThat(PlaylistTextExport.fileName("AC/DC: best of *live*?")).isEqualTo("AC DC best of live.txt")
        assertThat(PlaylistTextExport.fileName("  ...  ")).isEqualTo("Playlist.txt")
        assertThat(PlaylistTextExport.fileName("")).isEqualTo("Playlist.txt")
        assertThat(PlaylistTextExport.fileName("x".repeat(300))).isEqualTo("x".repeat(100) + ".txt")
    }
}
