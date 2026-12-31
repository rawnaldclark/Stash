package com.stash.core.data.files

import com.google.common.truth.Truth.assertThat
import com.stash.core.data.db.dao.LyricsDao
import com.stash.core.data.db.entity.LyricsEntity
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** The lyrics files beside a song go with the song's file: Stash's own, and only then. */
class SongLyricsFilesTest {

    @get:Rule val tmp = TemporaryFolder()

    private val lyricsDao = mockk<LyricsDao>().also { dao -> coEvery { dao.get(any()) } returns null }
    private val files = SongLyricsFiles(mockk(relaxed = true), lyricsDao, LocalFileOps(mockk(relaxed = true)))

    private val song: String get() = File(tmp.root, "Teardrop.flac").path
    private fun beside(name: String, text: String): File = File(tmp.root, name).apply { writeText(text) }

    @Test fun `the lyrics Stash wrote go with the song`() = runTest {
        val lrc = beside("Teardrop.lrc", STASH_LRC)
        val ttml = beside("Teardrop.ttml", TTML)
        storedTtml(TTML)

        files.deleteBeside(1L, song)

        assertThat(lrc.exists()).isFalse()
        assertThat(ttml.exists()).isFalse()
    }

    @Test fun `files that aren't Stash's stay`() = runTest {
        val lrc = beside("Teardrop.lrc", "[ti:Teardrop]\n[00:01.00]Love, love is a verb")
        val ttml = beside("Teardrop.ttml", "<tt>made by hand</tt>")
        storedTtml(TTML)

        files.deleteBeside(1L, song)

        assertThat(lrc.exists()).isTrue()
        assertThat(ttml.exists()).isTrue()
    }

    @Test fun `with no lyrics stored a word-timed file stays`() = runTest {
        val ttml = beside("Teardrop.ttml", TTML)

        files.deleteBeside(1L, song)

        assertThat(ttml.exists()).isTrue()
    }

    /** A row deleted with its song takes its stored lyrics along: what was noted before then tells the file. */
    @Test fun `a word-timed file goes by what was noted before the song's row went`() = runTest {
        val ttml = beside("Teardrop.ttml", TTML)
        storedTtml(TTML)
        val mark = files.ttmlMarkOf(1L)
        coEvery { lyricsDao.get(any()) } returns null

        files.deleteBeside(1L, song, mark)

        assertThat(ttml.exists()).isFalse()
    }

    @Test fun `while the song's file is there its lyrics stay`() = runTest {
        beside("Teardrop.flac", "audio")
        val lrc = beside("Teardrop.lrc", STASH_LRC)

        files.deleteBeside(1L, song)

        assertThat(lrc.exists()).isTrue()
    }

    @Test fun `another song by the same file name keeps them`() = runTest {
        beside("Teardrop.opus", "audio")
        val lrc = beside("Teardrop.lrc", STASH_LRC)

        files.deleteBeside(1L, song)

        assertThat(lrc.exists()).isTrue()
    }

    @Test fun `another song's lyrics aren't touched`() = runTest {
        val other = beside("Angel.lrc", STASH_LRC)

        files.deleteBeside(1L, song)

        assertThat(other.exists()).isTrue()
    }

    private fun storedTtml(text: String) {
        coEvery { lyricsDao.get(1L) } returns LyricsEntity(
            trackId = 1L, plainText = null, syncedLrc = null, instrumental = false, language = null,
            source = "test", sourceLyricsId = null, fetchedAt = 0L, ttml = text,
        )
    }

    private companion object {
        const val STASH_LRC = "[ti:Teardrop]\n[by:Stash]\n[00:01.00]Love, love is a verb\n"
        const val TTML = "<tt><body>Love, love is a verb</body></tt>"
    }
}
