package com.stash.data.download.lossless.qbdlx

import com.stash.core.model.StatedLevel
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

// ── catalog/search ─────────────────────────────────────────────────────
@Serializable
data class QbdlxSearchResponse(val tracks: QbdlxTrackList = QbdlxTrackList())

@Serializable
data class QbdlxTrackList(val items: List<QbdlxTrack> = emptyList())

@Serializable
data class QbdlxTrack(
    val id: Long = 0,
    val title: String = "",
    val isrc: String? = null,
    val duration: Int = 0,                        // seconds
    val streamable: Boolean = true,
    val performer: QbdlxPerformer? = null,
    @SerialName("maximum_bit_depth") val maximumBitDepth: Int = 0,
    @SerialName("maximum_sampling_rate") val maximumSamplingRate: Float = 0f,  // kHz
    val album: QbdlxAlbum? = null,
    /** The recording's version, kept out of [title] by Qobuz (e.g. "Retro Mix", "Acoustic"). */
    val version: String? = null,
    /**
     * Qobuz's parental advisory: which of a song's clean and explicit twins (same title, album
     * and length, so the same score) this is. The matcher breaks ties on it
     * ([com.stash.data.download.lossless.qobuz.QobuzCandidateMatcher.pickBest]). Null when absent.
     */
    @SerialName("parental_warning") val explicit: Boolean? = null,
    /**
     * Qobuz's ReplayGain of the recording: `replaygain_track_gain` (dB) and `replaygain_track_peak` (1 = full scale).
     * Kept as it came and read by [level]: whatever it holds, it must not fail the whole search.
     */
    @SerialName("audio_info") val audioInfo: JsonElement? = null,
) {
    /** How loud Qobuz says the recording is, or null when it doesn't. */
    val level: StatedLevel?
        get() {
            val info = audioInfo as? JsonObject ?: return null
            fun number(name: String) = (info[name] as? JsonPrimitive)?.content?.toFloatOrNull()
            return StatedLevel.ofReplayGain(number("replaygain_track_gain"), number("replaygain_track_peak"))
        }
}

@Serializable data class QbdlxPerformer(val name: String = "")
@Serializable data class QbdlxAlbum(val image: QbdlxImage? = null, val title: String? = null)
@Serializable data class QbdlxImage(val large: String? = null, val small: String? = null, val thumbnail: String? = null)

// ── track/getFileUrl ───────────────────────────────────────────────────
@Serializable
data class QbdlxFileUrl(
    val url: String? = null,
    @SerialName("format_id") val formatId: Int = 0,
    @SerialName("bit_depth") val bitDepth: Int = 0,
    @SerialName("sampling_rate") val samplingRate: Float = 0f, // kHz
    val sample: Boolean = false,
    val restrictions: List<QbdlxRestriction> = emptyList(),
)

@Serializable data class QbdlxRestriction(val code: String = "")
