package com.stash.core.media

import android.content.Context
import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.Player
import androidx.media3.common.Tracks
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.test.utils.TestExoPlayerBuilder
import androidx.media3.test.utils.robolectric.ShadowMediaCodecConfig
import androidx.media3.test.utils.robolectric.TestPlayerRunHelper
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import org.junit.After
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * #1018, through a real player: Media3's own MP4 extractor and its MediaCodec audio renderer, on a
 * phone whose decoders are AAC only (as on most phones, which have no ALAC decoder). The file is a
 * real two-second ALAC .m4a (`resources/alac`, made with ffmpeg's `alac` encoder).
 *
 * What it pins: such a song raises no error at all. The player selects no audio track, "plays"
 * the song in silence for its whole length and ends, so the error handler never hears of it; only
 * the tracks say so, which is what [undecodableAudioFormat] reads.
 */
@androidx.annotation.OptIn(UnstableApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class UndecodableAudioPlayerTest {
    @get:Rule val codecs: ShadowMediaCodecConfig =
        ShadowMediaCodecConfig.withCodecs(listOf(ShadowMediaCodecConfig.CODEC_INFO_AAC), emptyList())

    @get:Rule val tmp = TemporaryFolder()

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private var player: ExoPlayer? = null

    @After fun tearDown() {
        player?.release()
    }

    private fun alacFile(): File {
        val file = tmp.newFile("silence_alac.m4a")
        javaClass.getResourceAsStream("/alac/silence_alac.m4a")!!.use { input -> file.outputStream().use { input.copyTo(it) } }
        return file
    }

    /** A real player with Media3's default renderers, playing the ALAC file; [seen] gets every non-empty Tracks. */
    private fun playAlac(seen: MutableList<Tracks>): ExoPlayer {
        val p = TestExoPlayerBuilder(context)
            .setRenderersFactory(DefaultRenderersFactory(context))
            .setMediaSourceFactory(DefaultMediaSourceFactory(context))
            .build()
        player = p
        p.addListener(object : Player.Listener {
            override fun onTracksChanged(tracks: Tracks) {
                if (!tracks.isEmpty) seen += tracks
            }
        })
        p.setMediaItem(MediaItem.fromUri(Uri.fromFile(alacFile())))
        p.prepare()
        p.play()
        return p
    }

    @Test fun `an ALAC song on a phone without an ALAC decoder plays to its end in silence, with no error`() {
        val seen = mutableListOf<Tracks>()
        val p = playAlac(seen)

        // Throws if the player reports any error on the way.
        TestPlayerRunHelper.run(p).untilState(Player.STATE_ENDED)

        assertThat(p.playerError).isNull()
        val tracks = seen.last()
        assertThat(tracks.containsType(C.TRACK_TYPE_AUDIO)).isTrue()
        assertThat(tracks.isTypeSupported(C.TRACK_TYPE_AUDIO, /* allowExceedsCapabilities = */ true)).isFalse()
        assertThat(tracks.isTypeSelected(C.TRACK_TYPE_AUDIO)).isFalse()
        val format = undecodableAudioFormat(tracks)
        assertThat(format?.sampleMimeType).isEqualTo(MimeTypes.AUDIO_ALAC)
        assertThat(codecDisplayName(format!!)).isEqualTo("ALAC")
    }

    @Test fun `on a phone with an ALAC decoder the same file's audio is selected, and nothing is reported`() {
        codecs.addDecoders(ShadowMediaCodecConfig.CODEC_INFO_ALAC)
        val seen = mutableListOf<Tracks>()
        val p = playAlac(seen)

        TestPlayerRunHelper.run(p).untilState(Player.STATE_READY)

        val tracks = seen.last()
        assertThat(tracks.isTypeSelected(C.TRACK_TYPE_AUDIO)).isTrue()
        assertThat(undecodableAudioFormat(tracks)).isNull()
    }

    @Test fun `tracks not known yet, or with no audio, are not called undecodable`() {
        assertThat(undecodableAudioFormat(Tracks.EMPTY)).isNull()
    }
}
