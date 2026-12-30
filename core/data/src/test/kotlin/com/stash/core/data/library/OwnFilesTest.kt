package com.stash.core.data.library

import com.google.common.truth.Truth.assertThat
import com.stash.core.data.db.dao.OwnFile
import com.stash.core.model.MusicSource
import com.stash.core.model.Track
import com.stash.core.model.scannedTrackId
import org.junit.Test

/** Which of the listener's own files plays in place of a song ([OwnFileIndex]). */
class OwnFilesTest {

    private val song = Track(id = 7, title = "Blue Bird", artist = "The Larks", album = "Nests", durationMs = 200_000)

    private fun file(
        title: String = "Blue Bird",
        artist: String = "The Larks",
        durationMs: Long = 201_000,
        format: String = "mp3",
        bytes: Long = 8_000_000,
        uri: String = "content://own/$title-$format",
    ) = OwnFile(uri, title, artist, durationMs, format, bytes)

    private fun standIn(song: Track, vararg files: OwnFile) = OwnFileIndex(files.toList()).standInFor(song)

    @Test
    fun `the same song by title and artist stands in, whatever the case and the feature credit`() {
        assertThat(standIn(song, file())).isEqualTo(file())
        val shouted = file(title = "BLUE BIRD (feat. Wren)", artist = "the larks")
        assertThat(standIn(song, shouted)).isEqualTo(shouted)
    }

    @Test
    fun `another artist, another length or another version does not`() {
        assertThat(standIn(song, file(artist = "The Crows"))).isNull()
        assertThat(standIn(song, file(durationMs = 260_000))).isNull()
        assertThat(standIn(song, file(title = "Blue Bird (Live)"))).isNull()
        assertThat(standIn(song.copy(title = "Blue Bird (Live)"), file())).isNull()
    }

    @Test
    fun `a length nobody knows rules nothing out`() {
        assertThat(standIn(song, file(durationMs = 0))).isNotNull()
        assertThat(standIn(song.copy(durationMs = 0), file())).isNotNull()
    }

    @Test
    fun `of two copies the lossless one plays, then the bigger one`() {
        val small = file(format = "mp3", bytes = 4_000_000, uri = "content://own/small")
        val big = file(format = "mp3", bytes = 9_000_000, uri = "content://own/big")
        val flac = file(format = "flac", bytes = 5_000_000)
        assertThat(standIn(song, small, flac, big)).isEqualTo(flac)
        assertThat(standIn(song, small, big)).isEqualTo(big)
    }

    @Test
    fun `a song with its own audio keeps it`() {
        val index = OwnFileIndex(listOf(file()))
        assertThat(index.standInFor(song.copy(isDownloaded = true, filePath = "/music/a.flac"))).isNull()
        assertThat(index.standInFor(song.copy(id = scannedTrackId(3), filePath = "content://own/x"))).isNull()
        assertThat(index.standInFor(song.copy(source = MusicSource.CLOUD))).isNull()
        assertThat(index.standInFor(song.copy(soundCloudId = "12"))).isNull()
        // The listener picked this song's audio by hand in "Find a better match".
        assertThat(index.standInFor(song.copy(matchPickedAt = 1L))).isNull()
    }

    @Test
    fun `a song the listener renamed still plays from their file, whichever name the file carries`() {
        val renamed = song.copy(title = "Porch song", artist = "Grandpa")
        assertThat(standIn(renamed, file())).isNull()
        FirstNames.keep(mapOf(7L to SongEdit("Blue Bird", "The Larks", "Nests", "")))
        try {
            assertThat(standIn(renamed, file())).isEqualTo(file())
            assertThat(standIn(renamed, file(title = "Blue Bird (Live)"))).isNull()
            val theirs = file(title = "Porch song", artist = "Grandpa")
            assertThat(standIn(renamed, theirs)).isEqualTo(theirs)
        } finally {
            FirstNames.keep(emptyMap())
        }
    }

    @Test
    fun `an empty file and one that failed are not offered`() {
        assertThat(standIn(song, file(bytes = 300))).isNull()
        val flac = file(format = "flac")
        val mp3 = file()
        assertThat(OwnFileIndex(listOf(flac, mp3)).without(setOf(flac.uri)).standInFor(song)).isEqualTo(mp3)
        assertThat(OwnFileIndex(listOf(flac)).without(setOf(flac.uri)).standInFor(song)).isNull()
    }

    @Test
    fun `files with no title or artist match nothing`() {
        assertThat(standIn(song.copy(title = "", artist = ""), file(title = "", artist = ""))).isNull()
        assertThat(OwnFileIndex(emptyList()).isEmpty).isTrue()
    }
}
