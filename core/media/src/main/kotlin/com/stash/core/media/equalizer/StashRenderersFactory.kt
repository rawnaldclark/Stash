// StashRenderersFactory.kt
package com.stash.core.media.equalizer

import android.content.Context
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.common.MimeTypes
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector  
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.AudioTrackAudioOutputProvider
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink.AudioTrackBufferSizeProvider
import com.stash.core.media.equalizer.dsp.FloatDspChain
import com.stash.core.media.equalizer.dsp.PitchStageFactory
import com.stash.core.media.output.HiResOutputController
import com.stash.core.media.output.OutputSession
import com.stash.core.media.output.SongTapAudioSink
import com.stash.core.media.output.SongTapRenderer
import com.stash.core.media.output.StashAudioOutputProvider
import com.stash.core.media.tuning.TuningController


/**
 * Samsung's own audio decoders (`c2.sec.*`, and `OMX.SEC.*` on older phones: the Note 9 on Android 10) answer a request for
 * float PCM by going on with 16-bit while saying float, so 16-bit FLAC plays as loud static and the sink sees time jump
 * (UnexpectedDiscontinuityException, #705). Their names are matched whatever the case (the Note 9's is upper case), for
 * every audio format, and passed over while another decoder can play it.
 */
internal fun isSamsungAudioDecoder(name: String): Boolean =
    name.startsWith("c2.sec.", ignoreCase = true) || name.startsWith("OMX.sec.", ignoreCase = true)

/** [all] without Samsung's audio decoders ([isSamsungAudioDecoder]), unless they are all there is. */
internal fun <T> withoutSamsungAudio(mimeType: String, all: List<T>, name: (T) -> String): List<T> {
    if (!MimeTypes.isAudio(mimeType)) return all
    val safe = all.filterNot { isSamsungAudioDecoder(name(it)) }
    return safe.ifEmpty { all }
}

@OptIn(UnstableApi::class)
private val samsungSafeSelector = MediaCodecSelector { mimeType, secure, tunneling ->
    withoutSamsungAudio(mimeType, MediaCodecSelector.DEFAULT.getDecoderInfos(mimeType, secure, tunneling)) { it.name }
}
/**
 * RenderersFactory that builds Stash's audio sink: Media3's [DefaultAudioSink]
 * in float, feeding Stash's own output stage
 * ([com.stash.core.media.output.StashAudioOutput]).
 *
 * Why not Media3 AudioProcessors any more: `DefaultAudioSink` only runs
 * user-supplied processors on 16-bit audio — with float output on it routes
 * high-resolution PCM down a branch that skips them. So keeping the EQ meant
 * keeping float off, and every 24-bit FLAC was truncated to 16 bits before
 * the EQ (or the DAC) ever saw it. Now:
 *
 * - **Float output on.** Decoders deliver float (Media3 asks MediaCodec for it
 *   once the sink takes float directly), 24-bit content keeps all 24 bits,
 *   and the AudioTrack is opened at the song's own sample rate.
 * - **A song's own volume, Tuning, the EQ, bass, loudness, volume boost and limiter run in the output stage**, in
 *   float, only while one of them is actually doing something ([FloatDspChain]).
 *   Off, the samples pass through untouched. Every player built here gets
 *   Tuning (the search and Recap previews included): it lives in this stage.
 * - **Speed goes to the AudioTrack** (`setEnableAudioOutputPlaybackParameters`):
 *   Media3's Sonic time-stretcher lives in the processor chain the float
 *   branch skips. AudioFlinger's time-stretch is the same algorithm, applied
 *   instantly (good for Listen Together's drift correction too).
 * - **Hi-res USB**: the output stage asks [HiResOutputController] how to open
 *   each stream — rate-matched or bit-perfect on a USB DAC (Android 14+).
 *
 * One factory per player; [outputSession] carries that player's source format
 * and speed to its output stage.
 *
 * @param mainPlayback true for the playback service's players, false for any
 *   other (the search preview): see [OutputSession.mainPlayback].
 * @param songVolumes the volumes the listener gave single songs; null for the previews, which play a song as it is.
 */
@OptIn(UnstableApi::class)
class StashRenderersFactory(
    context: Context,
    private val eqController: EqController,
    private val loudnessController: LoudnessController,
    private val hiResOutputController: HiResOutputController,
    private val tuningController: TuningController,
    mainPlayback: Boolean,
    private val songVolumes: SongVolumes? = null,
) : DefaultRenderersFactory(context) {

    /** This factory's player's facts for its output stage (fed by the service's analytics listener). */
    val outputSession = OutputSession(mainPlayback)

    /** Where [songMonitor]'s readings go: the playback service sets it. Called on a background thread. */
    @Volatile var onSongReading: ((com.stash.core.media.tuning.TuningMonitor.Reading) -> Unit)? = null

    /** Measures this player's song itself while it has no settled reading ([com.stash.core.media.tuning.SongShift.measure]). */
    val songMonitor: com.stash.core.media.tuning.TuningMonitor? =
        if (mainPlayback) com.stash.core.media.tuning.TuningMonitor { _, reading -> if (reading != null) onSongReading?.invoke(reading) } else null

    /** Measures what this player's pitch stage puts out; only the playback service's players are checked. */
    val tuningMonitor: com.stash.core.media.tuning.TuningMonitor? =
        if (mainPlayback) com.stash.core.media.tuning.TuningMonitor(onReading = tuningController::reportOutput) else null
    init {
        setMediaCodecSelector(samsungSafeSelector)
        // The FFmpeg audio renderer (media3-ffmpeg-decoder) goes AFTER the phone's own decoders, so it only takes what
        // they cannot play: ALAC on most phones (#1018). It uses this factory's audio sink, so EQ, Tuning and hi-res stay.
        setExtensionRendererMode(EXTENSION_RENDERER_MODE_ON)
    }

    override fun buildAudioSink(
        context: Context,
        enableFloatOutput: Boolean,
        enableAudioTrackPlaybackParams: Boolean,
    ): AudioSink {
        val audioTrackProvider = AudioTrackAudioOutputProvider.Builder(context)
            .setAudioTrackBufferSizeProvider(OneXBufferSizeProvider)
            .build()
        val sink = DefaultAudioSink.Builder(context)
            .setEnableFloatOutput(true)
            .setEnableAudioOutputPlaybackParameters(true)
            .setAudioOutputProvider(
                StashAudioOutputProvider(audioTrackProvider, hiResOutputController, outputSession) {
                    FloatDspChain(
                        eqPlan = { eqController.plan.value }, // worked out off this thread
                        loudnessState = {
                            // This player's own song gain (see OutputSession.trackGainDb); no boost on a DAC kept bit-perfect.
                            val shared = loudnessController.state.value.heard(eqController.keepsBitPerfect.value)
                            val own = outputSession.trackGainDb
                            if (own == null || own == shared.currentTrackGainDb) shared
                            else shared.copy(currentTrackGainDb = own)
                        },
                        tuningHz = tuningController::outputHz,
                        pitchStages = PitchStageFactory(tuningController::newStage),
                        song = outputSession.shift,
                        monitor = tuningMonitor,
                        songMonitor = songMonitor,
                        songVolume = songVolumes?.onStream(outputSession.songs) { eqController.keepsBitPerfect.value } ?: SongVolume.NONE,
                    )
                },
            )
            .build()
        // Tuning needs to know which song each frame belongs to: the sink says when the next stream's buffers start.
        return SongTapAudioSink(sink, outputSession.songs)
    }

    /** As Media3 builds them, each telling [OutputSession.songs] which song the streams it is given belong to. */
    override fun buildAudioRenderers(
        context: Context,
        extensionRendererMode: Int,
        mediaCodecSelector: MediaCodecSelector,
        enableDecoderFallback: Boolean,
        audioSink: AudioSink,
        eventHandler: android.os.Handler,
        eventListener: androidx.media3.exoplayer.audio.AudioRendererEventListener,
        out: ArrayList<androidx.media3.exoplayer.Renderer>,
    ) {
        val from = out.size
        super.buildAudioRenderers(
            context, extensionRendererMode, mediaCodecSelector, enableDecoderFallback, audioSink, eventHandler, eventListener, out,
        )
        for (i in from until out.size) out[i] = SongTapRenderer(out[i], outputSession.songs)
    }

    /**
     * Media3's 1x buffer size (250–750 ms for PCM), whatever top speed it asks
     * for. Media3 asks for 8x once the AudioTrack time-stretches, and the DSP
     * runs *before* that buffer, so an EQ slider would take seconds to be
     * heard. The output stage doubles the real AudioTrack's buffer above 2x
     * ([com.stash.core.media.output.TrackBufferSizing]); this size stays put,
     * because `DefaultAudioSink` compares configs (buffer size included) to
     * decide whether the next song can keep the track, and one that moved with
     * Listen Together's speed nudges would open a new track at a gapless seam.
     */
    private object OneXBufferSizeProvider : AudioTrackBufferSizeProvider {
        override fun getBufferSizeInBytes(
            minBufferSizeInBytes: Int,
            encoding: Int,
            outputMode: Int,
            pcmFrameSize: Int,
            sampleRate: Int,
            bitrate: Int,
            maxAudioTrackPlaybackSpeed: Double,
        ): Int = AudioTrackBufferSizeProvider.DEFAULT.getBufferSizeInBytes(
            minBufferSizeInBytes,
            encoding,
            outputMode,
            pcmFrameSize,
            sampleRate,
            bitrate,
            /* maxAudioTrackPlaybackSpeed = */ 1.0,
        )
    }
}
