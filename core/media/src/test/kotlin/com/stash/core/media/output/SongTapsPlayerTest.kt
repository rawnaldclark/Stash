package com.stash.core.media.output

import android.content.Context
import android.net.Uri
import androidx.media3.common.AudioAttributes
import androidx.media3.common.AuxEffectInfo
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.RenderersFactory
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.MediaCodecAudioRenderer
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.test.utils.TestExoPlayerBuilder
import androidx.media3.test.utils.robolectric.TestPlayerRunHelper
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import com.stash.core.media.playTo
import com.stash.core.media.tuning.SongOnStream
import com.stash.core.media.tuning.SongStreams
import org.junit.After
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Collections

/**
 * The wiring Tuning's hold rests on, on a real ExoPlayer with Media3's real audio renderer: for every buffer the
 * renderer hands the sink, [SongStreams] already names the song that buffer belongs to. The songs are WAV files
 * whose every sample is the song's own number, so each buffer says which song it really is.
 *
 * The sink is a stand-in that takes all it is given and counts time by it; the renderer, the player's read-ahead,
 * the stream changes and the taps ([SongTapRenderer], [SongTapAudioSink]) are the real ones.
 *
 * Whether the player joins one song to the next or stops the renderer and starts it again is its own business: it
 * joins when the next song was loaded in time, and its loader runs on a thread of its own. So nothing here expects
 * one or the other. What must hold either way is checked: every buffer is named as its own song, and a play is
 * called a join exactly when the sink was not emptied before it.
 */
@androidx.annotation.OptIn(UnstableApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class SongTapsPlayerTest {
    @get:Rule val tmp = TemporaryFolder()

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val streams = SongStreams()
    private var player: ExoPlayer? = null

    /** One buffer as it reached the sink: the song its samples say it is, and what [SongStreams] said then. */
    private class Heard(val really: Int, val said: SongOnStream, val afterEmptied: Boolean)

    // Both are written on the player's playback thread and read on the test's: every access holds the list's lock,
    // and what is checked is a copy ([heardNow], [eventsNow]).
    private val heard: MutableList<Heard> = Collections.synchronizedList(ArrayList())

    /** What the player did to the renderer and the sink, in order: shown when an expectation fails. */
    private val events: MutableList<String> = Collections.synchronizedList(ArrayList())

    private fun heardNow(): List<Heard> = synchronized(heard) { heard.toList() }
    private fun eventsNow(): String = synchronized(events) { events.joinToString() }

    private inner class Logged(renderer: androidx.media3.exoplayer.Renderer) : androidx.media3.exoplayer.ForwardingRenderer(renderer) {
        override fun enable(
            configuration: androidx.media3.exoplayer.RendererConfiguration,
            formats: Array<Format>,
            stream: androidx.media3.exoplayer.source.SampleStream,
            positionUs: Long,
            joining: Boolean,
            mayRenderStartOfStream: Boolean,
            startPositionUs: Long,
            offsetUs: Long,
            mediaPeriodId: androidx.media3.exoplayer.source.MediaSource.MediaPeriodId,
        ) {
            events += "enable(start ${startPositionUs - offsetUs} past offset $offsetUs)"
            super.enable(configuration, formats, stream, positionUs, joining, mayRenderStartOfStream, startPositionUs, offsetUs, mediaPeriodId)
        }

        override fun replaceStream(
            formats: Array<Format>,
            stream: androidx.media3.exoplayer.source.SampleStream,
            startPositionUs: Long,
            offsetUs: Long,
            mediaPeriodId: androidx.media3.exoplayer.source.MediaSource.MediaPeriodId,
        ) {
            events += "replaceStream(offset $offsetUs)"
            super.replaceStream(formats, stream, startPositionUs, offsetUs, mediaPeriodId)
        }

        override fun resetPosition(positionUs: Long, sampleStreamIsResetToKeyFrame: Boolean) {
            events += "resetPosition($positionUs)"
            super.resetPosition(positionUs, sampleStreamIsResetToKeyFrame)
        }

        override fun disable() {
            events += "disable"
            super.disable()
        }
    }

    /** Takes every buffer, and is at the end of what it has taken. */
    private inner class CountingSink : AudioSink {
        private var startUs = C.TIME_UNSET
        private var frames = 0L
        private var rate = RATE
        private var toEnd = false
        private var parameters = PlaybackParameters.DEFAULT

        /** Nothing taken since the sink was last emptied (or ever). */
        private var emptied = true

        override fun handleBuffer(buffer: ByteBuffer, presentationTimeUs: Long, encodedAccessUnitCount: Int): Boolean {
            if (startUs == C.TIME_UNSET) startUs = presentationTimeUs
            synchronized(events) {
                if (events.lastOrNull()?.startsWith("buffers") != true) events += "buffers of ${streams.current.key}"
            }
            if (buffer.remaining() >= 2) {
                val sample = buffer.duplicate().order(ByteOrder.LITTLE_ENDIAN).short.toInt()
                heard += Heard(really = sample / 1000, said = streams.current, afterEmptied = emptied)
                emptied = false
            }
            frames += buffer.remaining() / 2
            buffer.position(buffer.limit())
            return true
        }

        override fun getCurrentPositionUs(sourceEnded: Boolean): Long =
            if (startUs == C.TIME_UNSET) AudioSink.CURRENT_POSITION_NOT_SET else startUs + frames * 1_000_000L / rate

        override fun setOutputStreamOffsetUs(outputStreamOffsetUs: Long) {
            events += "outputStream(offset $outputStreamOffsetUs)"
        }

        override fun flush() {
            events += "flush"
            emptied = true
            startUs = C.TIME_UNSET
            frames = 0
            toEnd = false
        }

        override fun reset() = flush()
        override fun configure(inputFormat: Format, specifiedBufferSize: Int, outputChannels: IntArray?) {
            rate = inputFormat.sampleRate
        }
        override fun supportsFormat(format: Format) = format.sampleMimeType == MimeTypes.AUDIO_RAW && format.pcmEncoding == C.ENCODING_PCM_16BIT
        override fun getFormatSupport(format: Format) =
            if (supportsFormat(format)) AudioSink.SINK_FORMAT_SUPPORTED_DIRECTLY else AudioSink.SINK_FORMAT_UNSUPPORTED
        override fun playToEndOfStream() {
            toEnd = true
        }
        override fun isEnded() = toEnd
        override fun hasPendingData() = false
        override fun setListener(listener: AudioSink.Listener) = Unit
        override fun play() = Unit
        override fun pause() = Unit
        override fun handleDiscontinuity() = Unit
        override fun setPlaybackParameters(playbackParameters: PlaybackParameters) {
            parameters = playbackParameters
        }
        override fun getPlaybackParameters() = parameters
        override fun setSkipSilenceEnabled(skipSilenceEnabled: Boolean) = Unit
        override fun getSkipSilenceEnabled() = false
        override fun setAudioAttributes(audioAttributes: AudioAttributes) = Unit
        override fun getAudioAttributes(): AudioAttributes? = null
        override fun setAudioSessionId(audioSessionId: Int) = Unit
        override fun setAuxEffectInfo(auxEffectInfo: AuxEffectInfo) = Unit
        override fun getAudioTrackBufferSizeUs() = 250_000L
        override fun enableTunnelingV21() = Unit
        override fun disableTunneling() = Unit
        override fun setVolume(volume: Float) = Unit
    }

    private fun player(): ExoPlayer {
        val sink = SongTapAudioSink(CountingSink(), streams)
        val renderers = RenderersFactory { handler, _, audioListener, _, _ ->
            arrayOf(Logged(SongTapRenderer(MediaCodecAudioRenderer(context, MediaCodecSelector.DEFAULT, handler, audioListener, sink), streams)))
        }
        return TestExoPlayerBuilder(context)
            .setRenderersFactory(renderers)
            .setMediaSourceFactory(DefaultMediaSourceFactory(context))
            .build()
            .also { player = it }
    }

    @After fun release() {
        player?.release()
    }

    /** Song [n]: [seconds] of mono 16-bit audio, every sample n thousand. */
    private fun song(n: Int, seconds: Int = 3): MediaItem {
        val data = ByteBuffer.allocate(RATE * seconds * 2).order(ByteOrder.LITTLE_ENDIAN)
        repeat(RATE * seconds) { data.putShort((n * 1000).toShort()) }
        val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray()); putInt(36 + data.capacity()); put("WAVE".toByteArray())
            put("fmt ".toByteArray()); putInt(16); putShort(1); putShort(1); putInt(RATE); putInt(RATE * 2); putShort(2); putShort(16)
            put("data".toByteArray()); putInt(data.capacity())
        }
        val file = File(tmp.root, "song$n.wav")
        file.outputStream().use {
            it.write(header.array())
            it.write(data.array())
        }
        return MediaItem.Builder().setMediaId("$n").setUri(Uri.fromFile(file)).build()
    }

    private fun assertEveryBufferNamedRight() {
        val heard = heardNow()
        assertThat(heard).isNotEmpty()
        for (h in heard) {
            assertWithMessage(eventsNow()).that(h.said.key).isEqualTo("${h.really}")
            assertWithMessage(eventsNow()).that(h.said.songId).isEqualTo(h.really.toLong())
        }
    }

    /** The plays, in the order their first buffers reached the sink. */
    private fun plays(from: Int = 0): List<Heard> = heardNow().drop(from).distinctBy { it.said.serial }

    /** A play is a join exactly when the sink still held the song before it. */
    private fun assertJoinsAreWhatTheSinkSaw(from: Int = 0) {
        for (first in plays(from)) {
            assertWithMessage(eventsNow()).that(first.said.joined).isEqualTo(!first.afterEmptied)
        }
    }

    /** [keys] with runs of the same song as one: a song the player had to start twice is still one song here. */
    private fun songsInOrder(plays: List<Heard>): List<String?> =
        plays.map { it.said.key }.fold(ArrayList<String?>()) { acc, key -> if (acc.lastOrNull() != key) acc.add(key); acc }

    @Test fun `three songs back to back - every buffer is named as its own song, and a join is called a join`() {
        val p = player()
        p.setMediaItems(listOf(song(1), song(2), song(3)))
        p.prepare()
        p.play()
        TestPlayerRunHelper.runUntilPlaybackState(p, Player.STATE_ENDED)

        assertEveryBufferNamedRight()
        assertThat(heardNow().map { it.really }.distinct()).containsExactly(1, 2, 3).inOrder()
        assertThat(songsInOrder(plays())).containsExactly("1", "2", "3").inOrder()
        assertJoinsAreWhatTheSinkSaw()
        assertThat(plays().first().said.joined).isFalse()
        for (first in plays()) assertThat(first.said.resumed).isFalse() // each from its top
    }

    @Test fun `started inside a later song - it is named, and known to be picked up mid-way`() {
        val p = player()
        p.setMediaItems(listOf(song(1), song(2), song(3)))
        p.seekTo(1, 1_500)
        p.prepare()
        p.play()
        TestPlayerRunHelper.runUntilPlaybackState(p, Player.STATE_ENDED)

        assertEveryBufferNamedRight()
        assertThat(songsInOrder(plays())).containsExactly("2", "3").inOrder()
        assertJoinsAreWhatTheSinkSaw()
        assertThat(plays().first().said.joined).isFalse()
        for (first in plays()) {
            // The second song was picked up inside it; the third starts at its top, joined or not.
            assertWithMessage(eventsNow()).that(first.said.resumed).isEqualTo(first.said.key == "2")
        }
    }

    @Test fun `a skip to another song mid-way - a fresh start, not a join`() {
        val p = player()
        p.setMediaItems(listOf(song(1, seconds = 30), song(2), song(3)))
        p.prepare()
        p.play()
        playTo(p, 1_000)
        // The renderer may still fill the sink with the first song until the skip: what came before it is at least this.
        val before = heardNow().size
        p.seekTo(2, 0)
        p.play()
        TestPlayerRunHelper.runUntilPlaybackState(p, Player.STATE_ENDED)

        assertEveryBufferNamedRight()
        assertJoinsAreWhatTheSinkSaw()
        val after = plays(from = before).first { it.said.key == "3" }
        assertThat(after.afterEmptied).isTrue() // the skip emptied the sink
        assertThat(after.said.joined).isFalse()
        assertThat(after.said.resumed).isFalse()
    }

    @Test fun `repeat-one - the same song after itself is a new play each time round`() {
        val p = player()
        p.setMediaItem(song(1))
        p.repeatMode = Player.REPEAT_MODE_ONE
        p.prepare()
        p.play()
        TestPlayerRunHelper.runUntilPositionDiscontinuity(p, Player.DISCONTINUITY_REASON_AUTO_TRANSITION)
        TestPlayerRunHelper.runUntilPositionDiscontinuity(p, Player.DISCONTINUITY_REASON_AUTO_TRANSITION)
        p.stop()
        // The stop is the playback thread's to carry out: until it has, it may still be handing the sink buffers.
        TestPlayerRunHelper.runUntilPendingCommandsAreFullyHandled(p)

        assertEveryBufferNamedRight()
        val plays = plays()
        assertThat(plays.size).isAtLeast(2) // each time round is a play of its own
        assertThat(plays.map { it.said.key }.distinct()).containsExactly("1")
        assertJoinsAreWhatTheSinkSaw()
        for (i in 1 until plays.size) assertThat(plays[i].said.serial).isGreaterThan(plays[i - 1].said.serial)
    }

    private companion object {
        const val RATE = 44_100
    }
}
