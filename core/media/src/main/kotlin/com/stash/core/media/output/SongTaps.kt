package com.stash.core.media.output

import android.os.Bundle
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.Timeline
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ForwardingRenderer
import androidx.media3.exoplayer.Renderer
import androidx.media3.exoplayer.RendererConfiguration
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.ForwardingAudioSink
import androidx.media3.exoplayer.mediacodec.MediaCodecRenderer
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.SampleStream
import com.stash.core.media.service.StashPlaybackService.Companion.EXTRA_TRACK_ID
import com.stash.core.media.streaming.EXTRA_SONG_KEY
import com.stash.core.media.streaming.isRowOverride
import com.stash.core.media.tuning.SongStreams
import com.stash.core.media.tuning.songKey
import java.nio.ByteBuffer

/**
 * [item] with the name its tuning goes by written on it. For a Listen Together item about to get its stream's
 * address: that says no more that it plays the host's recording, and the row's tuning isn't the host's.
 */
fun namedByRecording(item: MediaItem): MediaItem = item.buildUpon()
    .setMediaMetadata(
        item.mediaMetadata.buildUpon()
            .setExtras(Bundle(item.mediaMetadata.extras ?: Bundle()).apply { putString(EXTRA_SONG_KEY, songKeyOf(item)) })
            .build(),
    )
    .build()

/** The name [item]'s tuning goes by ([songKey]). */
fun songKeyOf(item: MediaItem): String? {
    item.mediaMetadata.extras?.let { if (it.containsKey(EXTRA_SONG_KEY)) return it.getString(EXTRA_SONG_KEY) }
    // getQueryParameter throws on a URI that isn't hierarchical; none of ours is, but a shared one could be.
    val uri = item.localConfiguration?.uri?.takeIf { it.isHierarchical }
    val overridden = uri != null && isRowOverride(uri)
    return songKey(
        mediaId = item.mediaId,
        overridesRow = overridden,
        youtubeId = if (overridden) uri?.getQueryParameter("yt") else null,
        isrc = if (overridden) uri?.getQueryParameter("isrc") else null,
    )
}

/** The number [item]'s song goes by: its library row's, an All Songs file's, or a made-up one; null when it has none. */
fun songIdOf(item: MediaItem): Long? =
    item.mediaMetadata.extras?.getLong(EXTRA_TRACK_ID, 0L)?.takeIf { it != 0L } ?: item.mediaId.toLongOrNull()?.takeIf { it != 0L }

/**
 * An audio renderer that tells [streams] which song each stream it is given belongs to: Media3 hands a renderer
 * the stream's time offset and its period, and the timeline says which item the period is. The offset is the
 * renderer time of the song's top, so a stream that starts after it starts inside the song. Everything else is
 * the wrapped renderer's.
 */
@OptIn(UnstableApi::class)
internal class SongTapRenderer(private val renderer: Renderer, private val streams: SongStreams) : ForwardingRenderer(renderer) {
    private var timeline: Timeline = Timeline.EMPTY
    private val period = Timeline.Period()
    private val window = Timeline.Window()

    override fun setTimeline(timeline: Timeline) {
        this.timeline = timeline
        super.setTimeline(timeline)
    }

    override fun enable(
        configuration: RendererConfiguration,
        formats: Array<Format>,
        stream: SampleStream,
        positionUs: Long,
        joining: Boolean,
        mayRenderStartOfStream: Boolean,
        startPositionUs: Long,
        offsetUs: Long,
        mediaPeriodId: MediaSource.MediaPeriodId,
    ) {
        onStreamRead(offsetUs, mediaPeriodId, fresh = true, resumed = startPositionUs > offsetUs)
        super.enable(configuration, formats, stream, positionUs, joining, mayRenderStartOfStream, startPositionUs, offsetUs, mediaPeriodId)
    }

    override fun replaceStream(
        formats: Array<Format>,
        stream: SampleStream,
        startPositionUs: Long,
        offsetUs: Long,
        mediaPeriodId: MediaSource.MediaPeriodId,
    ) {
        onStreamRead(offsetUs, mediaPeriodId, fresh = false, resumed = startPositionUs > offsetUs)
        super.replaceStream(formats, stream, startPositionUs, offsetUs, mediaPeriodId)
    }

    override fun resetPosition(positionUs: Long, sampleStreamIsResetToKeyFrame: Boolean) {
        // Only MediaCodecRenderer drops the streams it read ahead without telling the sink; the decoder
        // renderers (FFmpeg) still announce each one.
        if (renderer is MediaCodecRenderer) streams.onPositionReset()
        super.resetPosition(positionUs, sampleStreamIsResetToKeyFrame)
    }

    private fun onStreamRead(offsetUs: Long, id: MediaSource.MediaPeriodId, fresh: Boolean, resumed: Boolean) {
        val (key, songId) = try {
            val index = timeline.getIndexOfPeriod(id.periodUid)
            if (index == C.INDEX_UNSET) null to null
            else timeline.getWindow(timeline.getPeriod(index, period).windowIndex, window).mediaItem.let { songKeyOf(it) to songIdOf(it) }
        } catch (e: RuntimeException) {
            null to null // a timeline that changed under the period: the song plays as a standard recording, at no volume of its own
        }
        streams.onStreamRead(offsetUs, key, fresh, resumed, songId)
    }
}

/**
 * The audio sink, telling [streams] when the buffers it is handed start belonging to the next stream, and whether
 * anything was flushed since the last one. Everything else is the wrapped sink's.
 */
@OptIn(UnstableApi::class)
internal class SongTapAudioSink(sink: AudioSink, private val streams: SongStreams) : ForwardingAudioSink(sink) {

    override fun setOutputStreamOffsetUs(outputStreamOffsetUs: Long) {
        streams.onOutputStream(outputStreamOffsetUs)
        super.setOutputStreamOffsetUs(outputStreamOffsetUs)
    }

    override fun handleBuffer(buffer: ByteBuffer, presentationTimeUs: Long, encodedAccessUnitCount: Int): Boolean {
        streams.onBuffer()
        return super.handleBuffer(buffer, presentationTimeUs, encodedAccessUnitCount)
    }

    override fun flush() {
        streams.onFlush()
        super.flush()
    }

    override fun reset() {
        streams.onFlush()
        super.reset()
    }
}
