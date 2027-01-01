package com.stash.core.media

import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.PlaybackException
import androidx.media3.common.Tracks
import com.stash.core.common.onThisDevice
import com.stash.core.media.output.toSourceFormat

/**
 * The audio format of [tracks] that nothing on this phone can decode: the song has audio, and not
 * one of its audio tracks can play. Null while the tracks aren't known yet (an empty [Tracks]),
 * for a song with no audio at all, and whenever some audio track can play.
 *
 * Media3 raises no error for such a song (#1018: ALAC in an .m4a, on the many phones without an
 * ALAC decoder). With no renderer able to take the track it selects none, and the player "plays"
 * the song in silence on its own clock for its whole length before moving on. So the player's
 * listener has to notice it from the tracks.
 */
internal fun undecodableAudioFormat(tracks: Tracks): Format? {
    val audio = tracks.groups.filter { it.type == C.TRACK_TYPE_AUDIO }
    if (audio.isEmpty()) return null
    if (audio.any { it.isSupported(/* allowExceedsCapabilities = */ true) }) return null
    return audio.first().getTrackFormat(0)
}

/** The codec's short name for a message ("ALAC", "FLAC", "Dolby Digital"), as the signal path names it. */
internal fun codecDisplayName(format: Format): String = format.toSourceFormat().codec

/**
 * Error codes that mean this file's format couldn't be played here: a container no extractor
 * reads, or audio the phone's decoder refused or couldn't decode. Not the transient ones (a
 * decoder whose resources were taken back, a failed query of the codec list), and not the
 * file's absence or an unreadable folder: those are another kind of failure.
 */
internal fun isUnplayableFormatError(errorCode: Int): Boolean = when (errorCode) {
    PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED,
    PlaybackException.ERROR_CODE_DECODER_INIT_FAILED,
    PlaybackException.ERROR_CODE_DECODING_FAILED,
    PlaybackException.ERROR_CODE_DECODING_FORMAT_EXCEEDS_CAPABILITIES,
    PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED,
    -> true
    else -> false
}

/**
 * The codec a decode error may blame, by name: only [PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED]
 * says the phone can't decode the format at all. A decoder that failed to start (it may have run out
 * of instances while two songs cross-fade), or failed partway (a damaged file), or a file past the
 * decoder's limits says nothing about the format's other files, so those name no codec.
 */
internal fun codecToBlame(errorCode: Int, tracks: Tracks): String? {
    if (errorCode != PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED) return null
    val audio = tracks.groups.filter { it.type == C.TRACK_TYPE_AUDIO }
    val group = audio.firstOrNull { it.isSelected } ?: audio.firstOrNull() ?: return null
    val index = (0 until group.length).firstOrNull { group.isTrackSelected(it) } ?: 0
    return codecDisplayName(group.getTrackFormat(index))
}

/**
 * What the listener is told when a song is skipped because it couldn't play here, or when a run of
 * songs that couldn't play is stopped. One notice per run: the guard decides when
 * ([StreamErrorCascadeGuard.firstNoticeInRun]).
 */
internal object UnplayableMessages {
    /** A song skipped for its format; [codec] names it when the phone can't decode that format at all. */
    fun skipped(codec: String?, title: String?): String {
        val song = title?.takeIf { it.isNotBlank() }?.let { "“$it”" }
        return when {
            codec != null -> "Stash can't play $codec files on this phone yet, so it skipped ${song ?: "a song"}."
            song != null -> "Stash couldn't play $song on this phone, so it skipped it."
            else -> "Stash couldn't play a song on this phone, so it skipped it."
        }.onThisDevice()
    }

    /**
     * A song skipped because only YouTube could have it, and YouTube refuses this phone's searches just now. Android shows
     * two lines of a toast (about 37 letters each on a Pixel 5) and cuts off the rest: the reason fills one, the song the other.
     */
    fun searchRefused(title: String?): String {
        val song = title?.trim()?.takeIf { it.isNotEmpty() }?.let { "“${shortTitle(it)}”" } ?: "a song"
        return "YouTube isn't answering searches. Skipped $song."
    }

    private fun shortTitle(title: String): String {
        if (title.length <= TITLE_MOST) return title
        val cut = title.take(TITLE_MOST - 1)
        return (if (cut.last().isHighSurrogate()) cut.dropLast(1) else cut).trimEnd() + "…"
    }

    private const val TITLE_MOST = 24

    /** Playback stopped for that reason: several songs in a row, or the last one of the queue. Two lines, as above. */
    const val SEARCH_REFUSED_STOPPED = "YouTube isn't answering searches. Try again in a few minutes."

    /**
     * Playback paused after [run] songs in a row couldn't play: the whole queue ([queueSize]), or a
     * run long enough that skipping on would only race through the queue. [codec] names the last
     * one's format when the phone can't decode that format at all.
     */
    fun stopped(run: Int, queueSize: Int, codec: String?): String {
        val why = codec?.let { "Stash can't play $it files on this phone yet.".onThisDevice() }
        return when {
            run >= queueSize && queueSize <= 1 && why != null -> why
            run >= queueSize -> listOfNotNull(why, "None of the songs in this queue can play right now.").joinToString(" ")
            else -> listOfNotNull(why, "Paused after $run songs in a row that couldn't play.").joinToString(" ")
        }
    }
}
