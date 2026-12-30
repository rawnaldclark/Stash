package com.stash.core.media

import com.stash.core.model.PlayerState
import com.stash.core.model.RepeatMode
import com.stash.core.model.SCANNED_UNKNOWN_ARTIST
import com.stash.core.model.Track
import com.stash.core.model.isScannedSong

internal fun Track.hasRadioTags(): Boolean =
    title.isNotBlank() && artist.isNotBlank() && !artist.equals(SCANNED_UNKNOWN_ARTIST, ignoreCase = true)

/**
 * Whether the player should seed a song radio from the current track right
 * now: the setting is on, nothing else keeps the music going (repeat, a
 * running station, library shuffle), the current track is the LAST one in
 * the queue and is playing, and it has not been tried yet ([triedTrackId]) so a station
 * that cannot be built is not retried on every state tick.
 */
internal fun shouldAutoplayRadio(
    enabled: Boolean,
    radioActive: Boolean,
    libraryShuffleActive: Boolean,
    state: PlayerState,
    triedTrackId: Long?,
    tapped: Boolean = false,
): Boolean {
    if ((!enabled && !tapped) || radioActive || libraryShuffleActive) return false
    // Only while playing: the cold-start restore parks the last session paused,
    // and that must not build a station before anyone presses play.
    if (!state.isPlaying) return false
    if (state.repeatMode != RepeatMode.OFF) return false
    val track = state.currentTrack ?: return false
    // An All Songs file's tags may be missing ("Unknown Artist") or not match anything online;
    // the queue just ends, as it does with the setting off.
    if (track.isScannedSong && !(tapped && track.hasRadioTags())) return false
    if (state.queue.isEmpty() || state.currentIndex != state.queue.lastIndex) return false
    // A big queue's window ends before the queue does: more songs follow, the window brings them in.
    if (state.queueSongsAfter > 0) return false
    return track.id != triedTrackId
}

/** What one autoplay try did (PlayerRepositoryImpl.autoplayRadioAfter), for the log. */
internal enum class AutoplayRadioOutcome {
    /** The station is after the last song, and runs. */
    Started,

    /** The player isn't connected. */
    PlayerNotReady,

    /** Nothing similar was found (or the search failed). */
    NoStation,

    /** Download mode: a station streams, and Download mode plays only what is on the phone. */
    DownloadMode,

    /** Mobile data with Stream on cellular off: the station's songs could not stream. */
    MobileData,

    /** The station came after the queue changed (a song queued after the seed, repeat on, another station): not added. */
    QueueMovedOn,
}
