package com.stash.core.data.backcover

import com.google.common.truth.Truth.assertThat
import com.stash.core.data.navigation.MusicPage
import com.stash.core.data.navigation.MusicPageFinder
import com.stash.core.model.Track
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import org.junit.Test

/** The albums of songs that name none, for their back cover. */
class CatalogSongAlbumsTest {

    private val pages: MusicPageFinder = mockk()
    private var clock = 1_000_000_000L
    private val albums = CatalogSongAlbums(pages).also { it.now = { clock } }

    private val video = Track(title = "Feel Good Inc. (Official Video)", artist = "Gorillaz", album = "", youtubeId = "vid")
    private val demonDays = MusicPage.OnlineAlbum("MPREb_x", "Demon Days", null, "Gorillaz")

    @Test fun `a video's album is the one the catalog lists the song on`() = runTest {
        coEvery { pages.albumPage(any()) } returns demonDays
        assertThat(albums.of(video)).isNull()

        val found = albums.lookUp(video)!!

        assertThat(found.title).isEqualTo("Demon Days")
        assertThat(found.artist).isEqualTo("Gorillaz")
        assertThat(albums.of(video)).isEqualTo(found)
        // The same song from another list: the same album, and no second question.
        assertThat(albums.lookUp(video.copy(id = 9))).isEqualTo(found)
        coVerify(exactly = 1) { pages.albumPage(any()) }
    }

    @Test fun `a song that names its album is never looked up`() = runTest {
        val song = video.copy(album = "Plastic Beach")
        assertThat(albums.lookUp(song)!!.title).isEqualTo("Plastic Beach")
        coVerify(exactly = 0) { pages.albumPage(any()) }
    }

    @Test fun `a song no album is found for is left alone for a while`() = runTest {
        coEvery { pages.albumPage(any()) } returns MusicPage.NotFound(MusicPage.Kind.ALBUM)
        assertThat(albums.lookUp(video)).isNull()
        assertThat(albums.lookUp(video)).isNull()
        coVerify(exactly = 1) { pages.albumPage(any()) }

        clock += 31L * 60 * 1000
        coEvery { pages.albumPage(any()) } returns demonDays
        assertThat(albums.lookUp(video)!!.title).isEqualTo("Demon Days")
    }

    @Test fun `the mini player and Now Playing ask once between them`() = runTest {
        coEvery { pages.albumPage(any()) } coAnswers { delay(500); demonDays }
        val both = List(2) { async { albums.lookUp(video) } }.awaitAll()
        assertThat(both.map { it?.title }).containsExactly("Demon Days", "Demon Days")
        coVerify(exactly = 1) { pages.albumPage(any()) }
    }
}
