package com.stash.core.media.streaming

import android.net.Uri
import android.os.Bundle
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import com.google.common.truth.Truth.assertThat
import com.stash.core.media.service.StashPlaybackService.Companion.EXTRA_TRACK_ID
import com.stash.core.model.CatalogDetails
import com.stash.core.model.CatalogDisplay
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** A song the listener named shows their words while a catalog's match plays. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class PlayingAsOwnWordsTest {
    @After fun tearDown() {
        PlayingAs.hasOwnWords = { false }
        PlayingAs.hasOwnCover = { false }
    }

    /** A file tagged from a catalog: what a catalog says is shown over the row for any other song. */
    private val catalog = Heard(CatalogDisplay.ORIGIN_FILE, CatalogDetails.of("Catalog title", "Catalog artist", "Catalog album", null), cover = null)

    private val item = MediaItem.Builder().setMediaId("7").setUri("file:///music/7.flac").setMediaMetadata(
        MediaMetadata.Builder().setTitle("Row title").setArtist("Row artist").setAlbumTitle("Row album").setArtworkUri(Uri.parse("/art/row.jpg"))
            .setExtras(Bundle().apply { putLong(EXTRA_TRACK_ID, 7) }).build(),
    ).build()

    private fun MediaItem.says() = mediaMetadata.let { "${it.title}|${it.artist}|${it.albumTitle}|${it.artworkUri}" }

    @Test fun `the listener's words stay over a catalog's`() {
        assertThat(PlayingAs.showing(item, catalog)!!.mediaMetadata.title.toString()).isEqualTo("Catalog title")
        PlayingAs.hasOwnWords = { it == 7L }
        assertThat(PlayingAs.showing(item, catalog)).isNull()
    }

    @Test fun `an edit takes the catalog's words off a song that is playing, and putting back lets them on again`() {
        val playing = PlayingAs.showing(item, catalog)!!

        // Before the service has heard of the edit: the slot itself says whose words it has.
        val edited = PlayingAs.edited(playing, "My title", "My artist", "", "/art/mine.jpg", words = true, cover = true)
        assertThat(edited.says()).isEqualTo("My title|My artist||/art/mine.jpg")
        assertThat(edited.localConfiguration!!.uri).isEqualTo(item.localConfiguration!!.uri)
        assertThat(PlayingAs.isShowingOther(edited)).isFalse()
        assertThat(PlayingAs.rowTitle(edited.mediaMetadata)).isEqualTo("My title")
        assertThat(PlayingAs.showing(edited, catalog)).isNull()

        val back = PlayingAs.edited(edited, "Row title", "Row artist", "Row album", "/art/row.jpg", words = false, cover = false)
        assertThat(back.says()).isEqualTo(item.says())
        assertThat(PlayingAs.showing(back, catalog)!!.mediaMetadata.title.toString()).isEqualTo("Catalog title")
    }

    /** A catalog with a cover of its own. */
    private val covered = Heard(CatalogDisplay.ORIGIN_FILE, CatalogDetails.of("Catalog title", "Catalog artist", "Catalog album", "https://covers/catalog.jpg"), cover = null)

    @Test fun `a cover chosen for a song stays, and its names stay the catalog's`() {
        assertThat(PlayingAs.showing(item, covered)!!.says()).isEqualTo("Catalog title|Catalog artist|Catalog album|https://covers/catalog.jpg")
        PlayingAs.hasOwnCover = { it == 7L }
        assertThat(PlayingAs.showing(item, covered)!!.says()).isEqualTo("Catalog title|Catalog artist|Catalog album|/art/row.jpg")
    }

    @Test fun `a song put back while its changed file plays shows its first words`() {
        // The file was opened with the edit in it, and is read again only when it is played again.
        val changed = Heard(CatalogDisplay.ORIGIN_FILE, CatalogDetails.of("My title", "My artist", "", null), cover = null)
        val back = PlayingAs.edited(PlayingAs.showing(item, changed)!!, "Row title", "Row artist", "Row album", "/art/row.jpg", words = true, cover = true)
        assertThat(back.says()).isEqualTo(item.says())
        assertThat(PlayingAs.showing(back, changed)).isNull()
    }
}
