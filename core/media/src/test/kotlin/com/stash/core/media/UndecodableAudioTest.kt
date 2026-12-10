package com.stash.core.media

import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.TrackGroup
import androidx.media3.common.Tracks
import androidx.media3.common.util.UnstableApi
import com.google.common.collect.ImmutableList
import com.google.common.truth.Truth.assertThat
import org.junit.Test

/** #1018: how a song whose audio can't be decoded is recognised, which errors blame a codec, and what the listener is told. */
@androidx.annotation.OptIn(UnstableApi::class)
class UndecodableAudioTest {

    private fun format(mime: String): Format =
        Format.Builder().setSampleMimeType(mime).setChannelCount(2).setSampleRate(44_100).build()

    private fun group(mime: String, support: Int, selected: Boolean = false): Tracks.Group =
        Tracks.Group(TrackGroup(format(mime)), false, intArrayOf(support), booleanArrayOf(selected))

    private fun tracks(vararg groups: Tracks.Group) = Tracks(ImmutableList.copyOf(groups))

    // ── undecodableAudioFormat ──

    @Test fun `audio no renderer supports is undecodable, and named by its format`() {
        val t = tracks(group(MimeTypes.AUDIO_ALAC, C.FORMAT_UNSUPPORTED_SUBTYPE))
        assertThat(undecodableAudioFormat(t)?.sampleMimeType).isEqualTo(MimeTypes.AUDIO_ALAC)
        assertThat(codecDisplayName(undecodableAudioFormat(t)!!)).isEqualTo("ALAC")
    }

    @Test fun `audio that plays, or plays past the decoder's stated limits, is not undecodable`() {
        assertThat(undecodableAudioFormat(tracks(group(MimeTypes.AUDIO_AAC, C.FORMAT_HANDLED, selected = true)))).isNull()
        assertThat(undecodableAudioFormat(tracks(group(MimeTypes.AUDIO_FLAC, C.FORMAT_EXCEEDS_CAPABILITIES, selected = true)))).isNull()
    }

    @Test fun `one playable audio track among unplayable ones is enough`() {
        val t = tracks(
            group(MimeTypes.AUDIO_E_AC3_JOC, C.FORMAT_UNSUPPORTED_SUBTYPE),
            group(MimeTypes.AUDIO_AAC, C.FORMAT_HANDLED, selected = true),
        )
        assertThat(undecodableAudioFormat(t)).isNull()
    }

    @Test fun `unknown tracks, or a song with no audio, are not undecodable`() {
        assertThat(undecodableAudioFormat(Tracks.EMPTY)).isNull()
        assertThat(undecodableAudioFormat(tracks(group(MimeTypes.IMAGE_JPEG, C.FORMAT_UNSUPPORTED_TYPE)))).isNull()
    }

    // ── which errors are about the format, and which name a codec ──

    @Test fun `format errors are the decode and unsupported-container ones, not missing files or reclaimed decoders`() {
        assertThat(isUnplayableFormatError(PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED)).isTrue()
        assertThat(isUnplayableFormatError(PlaybackException.ERROR_CODE_DECODER_INIT_FAILED)).isTrue()
        assertThat(isUnplayableFormatError(PlaybackException.ERROR_CODE_DECODING_FAILED)).isTrue()
        assertThat(isUnplayableFormatError(PlaybackException.ERROR_CODE_DECODING_FORMAT_EXCEEDS_CAPABILITIES)).isTrue()
        assertThat(isUnplayableFormatError(PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED)).isTrue()
        assertThat(isUnplayableFormatError(PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND)).isFalse()
        assertThat(isUnplayableFormatError(PlaybackException.ERROR_CODE_IO_NO_PERMISSION)).isFalse()
        assertThat(isUnplayableFormatError(PlaybackException.ERROR_CODE_DECODING_RESOURCES_RECLAIMED)).isFalse()
        assertThat(isUnplayableFormatError(PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED)).isFalse()
    }

    @Test fun `only an unsupported-format error blames the codec, by the audio the player picked`() {
        val t = tracks(group(MimeTypes.AUDIO_ALAC, C.FORMAT_HANDLED, selected = true))
        assertThat(codecToBlame(PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED, t)).isEqualTo("ALAC")
        // A decoder that failed to start (out of instances mid-crossfade) or partway (a damaged file) says nothing
        // about every other file of that format.
        assertThat(codecToBlame(PlaybackException.ERROR_CODE_DECODER_INIT_FAILED, t)).isNull()
        assertThat(codecToBlame(PlaybackException.ERROR_CODE_DECODING_FAILED, t)).isNull()
        assertThat(codecToBlame(PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED, Tracks.EMPTY)).isNull()
    }

    // ── messages ──

    @Test fun `a skipped song names the codec the phone can't decode, else says it couldn't play`() {
        assertThat(UnplayableMessages.skipped("ALAC", "Hotel California"))
            .isEqualTo("Stash can't play ALAC files on this phone yet, so it skipped “Hotel California”.")
        assertThat(UnplayableMessages.skipped(null, "Hotel California"))
            .isEqualTo("Stash couldn't play “Hotel California” on this phone, so it skipped it.")
        assertThat(UnplayableMessages.skipped("ALAC", null))
            .isEqualTo("Stash can't play ALAC files on this phone yet, so it skipped a song.")
        assertThat(UnplayableMessages.skipped(null, " ")).isEqualTo("Stash couldn't play a song on this phone, so it skipped it.")
    }

    @Test fun `a stop says whether it was the whole queue or a run, and the codec when one is to blame`() {
        assertThat(UnplayableMessages.stopped(run = 1, queueSize = 1, codec = "ALAC"))
            .isEqualTo("Stash can't play ALAC files on this phone yet.")
        assertThat(UnplayableMessages.stopped(run = 3, queueSize = 3, codec = null))
            .isEqualTo("None of the songs in this queue can play right now.")
        assertThat(UnplayableMessages.stopped(run = 3, queueSize = 3, codec = "ALAC"))
            .isEqualTo("Stash can't play ALAC files on this phone yet. None of the songs in this queue can play right now.")
        assertThat(UnplayableMessages.stopped(run = 10, queueSize = 2_000, codec = "ALAC"))
            .isEqualTo("Stash can't play ALAC files on this phone yet. Paused after 10 songs in a row that couldn't play.")
        assertThat(UnplayableMessages.stopped(run = 10, queueSize = 2_000, codec = null))
            .isEqualTo("Paused after 10 songs in a row that couldn't play.")
    }
}
