package com.stash.core.media

import android.net.Uri
import android.os.Bundle
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import com.google.common.truth.Truth.assertThat
import com.stash.core.media.service.StashPlaybackService.Companion.EXTRA_PLAY_NEXT
import com.stash.core.media.service.StashPlaybackService.Companion.EXTRA_STREAM_BIT_DEPTH
import com.stash.core.media.service.StashPlaybackService.Companion.EXTRA_STREAM_CODEC
import com.stash.core.media.service.StashPlaybackService.Companion.EXTRA_STREAM_DASH
import com.stash.core.media.service.StashPlaybackService.Companion.EXTRA_STREAM_ORIGIN
import com.stash.core.media.service.StashPlaybackService.Companion.EXTRA_STREAM_SAMPLE_RATE
import com.stash.core.media.service.StashPlaybackService.Companion.EXTRA_TRACK_DURATION_MS
import com.stash.core.media.service.StashPlaybackService.Companion.EXTRA_TRACK_ID
import com.stash.core.media.service.StashPlaybackService.Companion.EXTRA_TRACK_YOUTUBE_ID
import com.stash.core.media.streaming.StreamUrl
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * "Find a better match" swaps only the stream: the item it puts in the song's slot shows exactly the song the slot
 * held before the first pick (its title, artist, album, cover and YouTube id: what Now Playing, the notification,
 * the lock screen and the widget show and look the song up by), on every pick.
 */
@RunWith(RobolectricTestRunner::class)
class OtherVersionItemTest {

    private val cover = "https://resources.tidal.com/images/in-rainbows/1280x1280.jpg"

    /** Reckoner as the slot held it: Tidal's FLAC, under the library's own words and cover. */
    private val original: MediaItem = MediaItem.Builder()
        .setMediaId("42")
        .setUri("https://tidal.example/reckoner.flac")
        .setMediaMetadata(
            MediaMetadata.Builder()
                .setTitle("Reckoner")
                .setArtist("Radiohead")
                .setAlbumTitle("In Rainbows")
                .setArtworkUri(Uri.parse(cover))
                .setExtras(
                    Bundle().apply {
                        putLong(EXTRA_TRACK_ID, 42L)
                        putString(EXTRA_TRACK_YOUTUBE_ID, "pZ7qPrfKZ1c")
                        putLong(EXTRA_TRACK_DURATION_MS, 290_000L)
                        putString(EXTRA_STREAM_CODEC, "flac")
                        putInt(EXTRA_STREAM_BIT_DEPTH, 24)
                        putInt(EXTRA_STREAM_SAMPLE_RATE, 96_000)
                        putString(EXTRA_STREAM_ORIGIN, "tidal")
                        putBoolean(EXTRA_STREAM_DASH, true)
                        putBoolean(EXTRA_SOUNDCLOUD_PREVIEW, true)
                    },
                )
                .build(),
        )
        .build()

    private fun youtube(videoId: String) = StreamUrl(
        url = "https://rr1---sn.googlevideo.com/videoplayback?id=$videoId",
        expiresAtMs = 0L,
        codec = "opus",
        bitrateKbps = 160,
        // The resolver's cover for a YouTube stream is the video's thumbnail: never shown for a picked version.
        coverArtUrl = "https://i.ytimg.com/vi/$videoId/hqdefault.jpg",
        origin = "youtube",
    )

    @Test
    fun `a picked version shows the song the slot held, and plays the picked stream`() {
        val swapped = otherVersionItem(original, original, youtube("Reckoner001"), "Reckoner001")

        assertThat(swapped.mediaId).isEqualTo("42")
        assertThat(swapped.localConfiguration?.uri.toString()).isEqualTo("https://rr1---sn.googlevideo.com/videoplayback?id=Reckoner001")
        val meta = swapped.mediaMetadata
        assertThat(meta.title.toString()).isEqualTo("Reckoner")
        assertThat(meta.artist.toString()).isEqualTo("Radiohead")
        assertThat(meta.albumTitle.toString()).isEqualTo("In Rainbows")
        assertThat(meta.artworkUri.toString()).isEqualTo(cover)
        val extras = meta.extras!!
        // The song's own identity stays; only the marker says which video plays.
        assertThat(extras.getString(EXTRA_TRACK_YOUTUBE_ID)).isEqualTo("pZ7qPrfKZ1c")
        assertThat(extras.getString(EXTRA_OTHER_VERSION)).isEqualTo("Reckoner001")
        assertThat(extras.getLong(EXTRA_TRACK_ID)).isEqualTo(42L)
        assertThat(extras.getLong(EXTRA_TRACK_DURATION_MS)).isEqualTo(290_000L)
        // This stream's stamps, and none of the one it replaced.
        assertThat(extras.getString(EXTRA_STREAM_ORIGIN)).isEqualTo("youtube")
        assertThat(extras.getString(EXTRA_STREAM_CODEC)).isEqualTo("opus")
        assertThat(extras.containsKey(EXTRA_STREAM_BIT_DEPTH)).isFalse()
        assertThat(extras.containsKey(EXTRA_STREAM_SAMPLE_RATE)).isFalse()
        assertThat(extras.containsKey(EXTRA_STREAM_DASH)).isFalse()
        assertThat(extras.containsKey(EXTRA_SOUNDCLOUD_PREVIEW)).isFalse()
    }

    @Test
    fun `a second pick still shows the original song, whatever the slot's item says by then`() {
        // The slot's item after a first pick, as the controller may show it: another cover and video id, and the
        // slot's own Play next tag.
        val first = otherVersionItem(original, original, youtube("Reckoner001"), "Reckoner001")
        val drifted = first.buildUpon()
            .setMediaMetadata(
                first.mediaMetadata.buildUpon()
                    .setArtworkUri(Uri.parse("https://i.ytimg.com/vi/Reckoner001/hqdefault.jpg"))
                    .setTitle("Radiohead - Reckoner (In Rainbows, full album)")
                    .setExtras(
                        Bundle(first.mediaMetadata.extras).apply {
                            putString(EXTRA_TRACK_YOUTUBE_ID, "Reckoner001")
                            putBoolean(EXTRA_PLAY_NEXT, true)
                        },
                    )
                    .build(),
            )
            .build()

        val second = otherVersionItem(drifted, original, youtube("Reckoner002"), "Reckoner002")

        val meta = second.mediaMetadata
        assertThat(meta.title.toString()).isEqualTo("Reckoner")
        assertThat(meta.artist.toString()).isEqualTo("Radiohead")
        assertThat(meta.albumTitle.toString()).isEqualTo("In Rainbows")
        assertThat(meta.artworkUri.toString()).isEqualTo(cover)
        val extras = meta.extras!!
        assertThat(extras.getString(EXTRA_TRACK_YOUTUBE_ID)).isEqualTo("pZ7qPrfKZ1c")
        assertThat(extras.getString(EXTRA_OTHER_VERSION)).isEqualTo("Reckoner002")
        // The slot's own queue word is kept.
        assertThat(extras.getBoolean(EXTRA_PLAY_NEXT)).isTrue()
        assertThat(second.localConfiguration?.uri.toString()).isEqualTo("https://rr1---sn.googlevideo.com/videoplayback?id=Reckoner002")
    }

    @Test
    fun `a song with no YouTube id of its own gets none from the picked version`() {
        val noVideo = original.buildUpon()
            .setMediaMetadata(
                original.mediaMetadata.buildUpon()
                    .setExtras(Bundle(original.mediaMetadata.extras).apply { remove(EXTRA_TRACK_YOUTUBE_ID) })
                    .build(),
            )
            .build()

        val swapped = otherVersionItem(noVideo, noVideo, youtube("Reckoner001"), "Reckoner001")

        assertThat(swapped.mediaMetadata.extras!!.containsKey(EXTRA_TRACK_YOUTUBE_ID)).isFalse()
        assertThat(swapped.mediaMetadata.extras!!.getString(EXTRA_OTHER_VERSION)).isEqualTo("Reckoner001")
    }
}
