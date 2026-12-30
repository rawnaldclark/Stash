package com.stash.core.ui.selection

import com.google.common.truth.Truth.assertThat
import com.stash.core.model.MusicSource
import com.stash.core.model.Track
import org.junit.Test

/**
 * Library's question before a delete said "deleted from disk" for an imported song whose file a block leaves in its folder,
 * and for a whole selection when one song of it was on the device. For several songs it also said its first half twice.
 */
class DeleteSongsCopyTest {

    private val download = song(MusicSource.SPOTIFY, "/data/user/0/com.stash/files/music/505.opus")
    private val downloadInFolder = song(MusicSource.YOUTUBE, "content://tree/primary%3AMusic/document/505.opus")
    private val imported = song(MusicSource.LOCAL, "content://tree/primary%3AMusic/document/505.flac")
    private val importedCopy = song(MusicSource.LOCAL, "/data/user/0/com.stash/files/music/505.flac")
    private val streamed = song(MusicSource.SPOTIFY, null)

    @Test
    fun `one song says whether its file goes`() {
        val gone = "\"505\" by Arctic Monkeys will be removed from your library and deleted from this device."
        listOf(download, downloadInFolder, importedCopy).forEach {
            assertThat(deleteSongBody(it, alsoBlock = false)).isEqualTo(gone)
            assertThat(deleteSongBody(it, alsoBlock = true)).isEqualTo(gone)
        }
        assertThat(deleteSongBody(streamed, alsoBlock = false))
            .isEqualTo("\"505\" by Arctic Monkeys will be removed from your library.")
    }

    @Test
    fun `an imported song's file goes with Delete and stays with a block`() {
        assertThat(deleteSongBody(imported, alsoBlock = false))
            .isEqualTo("\"505\" by Arctic Monkeys will be removed from your library and deleted from this device.")
        assertThat(deleteSongBody(imported, alsoBlock = true))
            .isEqualTo("\"505\" by Arctic Monkeys will be removed from your library. Its file stays where it is.")
    }

    @Test
    fun `several songs say it once`() {
        assertThat(deleteSongsBody(listOf(download, imported, download), alsoBlock = false))
            .isEqualTo("3 songs will be removed from your library and deleted from this device.")
        assertThat(deleteSongsBody(listOf(streamed, streamed), alsoBlock = true))
            .isEqualTo("2 songs will be removed from your library.")
        assertThat(deleteSongsBody(listOf(download), alsoBlock = false))
            .isEqualTo("1 song will be removed from your library and deleted from this device.")
    }

    @Test
    fun `several songs count the ones whose files go when not all do`() {
        assertThat(deleteSongsBody(listOf(download, streamed, streamed), alsoBlock = false))
            .isEqualTo("3 songs will be removed from your library. 1 of them is also deleted from this device.")
        assertThat(deleteSongsBody(listOf(download, download, streamed), alsoBlock = false))
            .isEqualTo("3 songs will be removed from your library. 2 of them are also deleted from this device.")
    }

    @Test
    fun `several songs count the imported ones whose files stay`() {
        assertThat(deleteSongsBody(listOf(imported, imported), alsoBlock = true))
            .isEqualTo("2 songs will be removed from your library. The 2 files you imported stay where they are.")
        assertThat(deleteSongsBody(listOf(download, download, imported, streamed), alsoBlock = true)).isEqualTo(
            "4 songs will be removed from your library. 2 of them are also deleted from this device. " +
                "The file you imported stays where it is.",
        )
        assertThat(deleteSongsBody(listOf(imported), alsoBlock = true))
            .isEqualTo("1 song will be removed from your library. Its file stays where it is.")
    }

    private fun song(source: MusicSource, path: String?) =
        Track(title = "505", artist = "Arctic Monkeys", source = source, filePath = path, isDownloaded = path != null)
}
