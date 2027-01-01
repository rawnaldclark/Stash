package com.stash.core.ui.selection

import com.google.common.truth.Truth.assertThat
import com.stash.core.model.MusicSource
import com.stash.core.model.Track
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * Library's question before a delete said "deleted from disk" for an imported song whose file a block leaves in its folder,
 * and for a whole selection when one song of it was on the device. For several songs it also said its first half twice.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class DeleteSongsCopyTest {

    private val resources by lazy { RuntimeEnvironment.getApplication().resources }

    private val download = song(MusicSource.SPOTIFY, "/data/user/0/com.stash/files/music/505.opus")
    private val downloadInFolder = song(MusicSource.YOUTUBE, "content://tree/primary%3AMusic/document/505.opus")
    private val imported = song(MusicSource.LOCAL, "content://tree/primary%3AMusic/document/505.flac")
    private val importedCopy = song(MusicSource.LOCAL, "/data/user/0/com.stash/files/music/505.flac")
    private val streamed = song(MusicSource.SPOTIFY, null)

    @Test
    fun `one song says whether its file goes`() {
        val gone = "“505” by Arctic Monkeys will be removed from your library and deleted from this device."
        listOf(download, downloadInFolder, importedCopy).forEach {
            assertThat(deleteSongBody(it, alsoBlock = false, resources)).isEqualTo(gone)
            assertThat(deleteSongBody(it, alsoBlock = true, resources)).isEqualTo(gone)
        }
        assertThat(deleteSongBody(streamed, alsoBlock = false, resources))
            .isEqualTo("“505” by Arctic Monkeys will be removed from your library.")
    }

    @Test
    fun `an imported song's file goes with Delete and stays with a block`() {
        assertThat(deleteSongBody(imported, alsoBlock = false, resources))
            .isEqualTo("“505” by Arctic Monkeys will be removed from your library and deleted from this device.")
        assertThat(deleteSongBody(imported, alsoBlock = true, resources))
            .isEqualTo("“505” by Arctic Monkeys will be removed from your library. Its file stays where it is.")
    }

    @Test
    fun `the listener's own file always stays, and the question says so`() {
        val own = song(MusicSource.DEVICE, "content://tree/primary%3AMusic/document/505.mp3")
        listOf(false, true).forEach {
            assertThat(deleteSongBody(own, alsoBlock = it, resources))
                .isEqualTo("“505” by Arctic Monkeys will be removed from your library. Its file stays where it is.")
        }
    }

    @Test
    fun `several songs say it once`() {
        assertThat(deleteSongsBody(listOf(download, imported, download), alsoBlock = false, resources))
            .isEqualTo("3 songs will be removed from your library and deleted from this device.")
        assertThat(deleteSongsBody(listOf(streamed, streamed), alsoBlock = true, resources))
            .isEqualTo("2 songs will be removed from your library.")
        assertThat(deleteSongsBody(listOf(download), alsoBlock = false, resources))
            .isEqualTo("1 song will be removed from your library and deleted from this device.")
    }

    @Test
    fun `several songs count the ones whose files go when not all do`() {
        assertThat(deleteSongsBody(listOf(download, streamed, streamed), alsoBlock = false, resources))
            .isEqualTo("3 songs will be removed from your library. 1 of them is also deleted from this device.")
        assertThat(deleteSongsBody(listOf(download, download, streamed), alsoBlock = false, resources))
            .isEqualTo("3 songs will be removed from your library. 2 of them are also deleted from this device.")
    }

    @Test
    fun `several songs count the imported ones whose files stay`() {
        assertThat(deleteSongsBody(listOf(imported, imported), alsoBlock = true, resources))
            .isEqualTo("2 songs will be removed from your library. The 2 files you imported stay where they are.")
        assertThat(deleteSongsBody(listOf(download, download, imported, streamed), alsoBlock = true, resources)).isEqualTo(
            "4 songs will be removed from your library. 2 of them are also deleted from this device. " +
                "The file you imported stays where it is.",
        )
        assertThat(deleteSongsBody(listOf(imported), alsoBlock = true, resources))
            .isEqualTo("1 song will be removed from your library. Its file stays where it is.")
    }

    private fun song(source: MusicSource, path: String?) =
        Track(title = "505", artist = "Arctic Monkeys", source = source, filePath = path, isDownloaded = path != null)
}
