package com.stash.core.media

import androidx.media3.common.MediaItem
import com.stash.core.model.PlayerState
import com.stash.core.model.Track
import com.stash.core.model.TrackItem
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow

/**
 * Outcome of a streaming-routing decision when the player is asked to play
 * a track. Surfaced as a return value rather than emitting through an
 * internal SharedFlow so the caller (a ViewModel / screen) can decide how
 * to render each reason — typically a snackbar for the refusal variants
 * and silent no-op for [NotAvailable] rows (which should already be
 * greyed out in the UI).
 *
 * Defined here rather than in `core/model` because the [Item] variant
 * carries a Media3 [MediaItem], a `core/media`-private type.
 */
sealed class StreamRoutingResult {
    /** The track is playable — hand [mediaItem] to the controller. */
    data class Item(val mediaItem: MediaItem) : StreamRoutingResult()

    /**
     * No local file on disk, not marked streamable in the library, OR
     * the resolver couldn't find a stream URL. Library row should be
     * rendered greyed-out; tap is silently ignored.
     */
    data object NotAvailable : StreamRoutingResult()

    /**
     * Streaming is enabled but the device is on cellular and the user
     * has not opted-in to streaming on metered networks. Caller surfaces
     * "Streaming on cellular is off in Settings".
     */
    data object CellularRefused : StreamRoutingResult()

    /**
     * Streaming is enabled but the device has no validated internet
     * connection (airplane mode, captive portal not yet accepted, etc.).
     * Caller surfaces "You're offline — can't stream this track".
     */
    data object NoConnectivity : StreamRoutingResult()

    /** Download mode: the song isn't on the phone, and Download mode never streams. */
    data object DownloadMode : StreamRoutingResult()

    /**
     * Rapid duplicate tap while a prior resolve for the same videoId is
     * still in flight. Caller should NOT emit any user-visible feedback:
     * the original tap is being handled and will produce its own outcome
     * (Item/NotAvailable/etc.) — duplicating the snackbar would just
     * confuse the user with a "Couldn't find this track" message while
     * the track is actually about to start playing.
     */
    data object Deduped : StreamRoutingResult()
}

/** What [PlayerRepository.playOtherVersion] did. Only [Playing] changed anything. */
sealed interface OtherVersionResult {
    /** The picked version plays now in the song's slot, from [positionMs]. */
    data class Playing(val positionMs: Long) : OtherVersionResult

    /**
     * The music isn't this phone's own queue right now (a Listen Together room, a Cast speaker, a linked browser or
     * computer, Download mode), or another song plays by now.
     */
    data object NotHere : OtherVersionResult

    /** No connection. */
    data object Offline : OtherVersionResult

    /** On mobile data, with streaming on mobile data off. */
    data object CellularRefused : OtherVersionResult

    /** The version's stream couldn't be found. */
    data object Failed : OtherVersionResult
}

/**
 * Where a swapped-in version starts: where the song was ([positionMs]), but at least two seconds before the end of a
 * shorter version ([versionDurationMs], 0 when unknown), so a swap late in a song never lands past its end.
 */
internal fun otherVersionStartMs(positionMs: Long, versionDurationMs: Long): Long {
    val position = positionMs.coerceAtLeast(0L)
    if (versionDurationMs <= 0L) return position
    return position.coerceAtMost((versionDurationMs - OTHER_VERSION_END_MARGIN_MS).coerceAtLeast(0L))
}

/** How far before a shorter version's end a swap may start it. */
internal const val OTHER_VERSION_END_MARGIN_MS = 2_000L

/** [PlayerRepository.radioStarting] where nothing starts a station at once: hand-built players in tests. */
private val NotStartingRadio: StateFlow<Boolean> = kotlinx.coroutines.flow.MutableStateFlow(false)

/**
 * Abstraction over the playback engine. Consumers observe [playerState] for UI updates
 * and call the suspend functions to control playback.
 */
interface PlayerRepository {

    /** Current snapshot of playback state, updated in real time. */
    val playerState: StateFlow<PlayerState>

    /**
     * What the listener is hearing, for screens that mark it (the playing song in a list): [playerState], or while this phone
     * is the remote for a computer, what that computer plays. Never for what this phone itself does (history, scrobbles).
     */
    val shownState: StateFlow<PlayerState> get() = playerState

    /**
     * Emits the current playback position in milliseconds at a regular interval
     * (typically ~250 ms) while playback is active.
     */
    val currentPosition: Flow<Long>

    /**
     * Hot SharedFlow of cascade-halt events. Emitted at most once per
     * outage (resets after successful playback or user transport).
     * UI surface: a Toast from MainActivity, on whichever screen is showing.
     */
    val streamingHaltedEvents: kotlinx.coroutines.flow.SharedFlow<StreamingHaltedEvent>

    /**
     * Snackbar-targeted one-shot messages from playback flow. Used for
     * conditions the player layer surfaces directly to the user:
     *
     *  - "Couldn't play this track right now." — `setQueue` couldn't
     *    resolve the tapped track via any source.
     *  - "End of offline Mix" — auto-advance silent-skip exhausted the
     *    queue trying to find a playable item while offline (v0.9.37).
     *
     * Collected once by MainActivity and toasted on whichever screen is
     * showing. (It used to be forwarded into NowPlayingViewModel's own
     * flow, which nothing collected off Now Playing, so a SharedFlow with
     * no subscriber dropped these everywhere else.)
     */
    val userMessages: kotlinx.coroutines.flow.SharedFlow<String>

    /** Start or resume playback. */
    suspend fun play()

    /** Pause playback. */
    suspend fun pause()

    /**
     * Set output volume, 0f (silent) to 1f (full). Used by
     * [com.stash.core.media.SleepTimerController] to fade out before pausing.
     */
    fun setVolume(volume: Float)

    /**
     * Session-only playback speed (1f = normal). Lives here, not in a ViewModel,
     * so it survives Now Playing being dismissed and carries to the next song.
     * Deliberately not persisted: the singleton dies with the process, so it
     * resets to 1x on restart. A Listen Together session puts it back to 1x.
     */
    val playbackSpeed: StateFlow<Float>

    /** Pitch-preserving; held to 0.1x–4x. Ignored during a Listen Together session. */
    fun setPlaybackSpeed(speed: Float)

    /** Skip to the next track in the queue. */
    suspend fun skipNext()

    /**
     * The Back button: restart the current track when it has played more than a few seconds
     * (as the notification's and a headset's Previous do), else go to the previous track.
     */
    suspend fun skipPrevious()

    /**
     * A swipe to the previous track (Now Playing's art, the mini player) and its accessibility
     * action: always the previous track, never a restart, which would spring the swiped art back.
     */
    suspend fun skipToPreviousSong() = skipPrevious()

    /** Seek to the given [positionMs] within the current track. */
    suspend fun seekTo(positionMs: Long)

    /**
     * Replace the current queue with [tracks] and begin playback at [startIndex].
     * [source] records what this queue is playing FROM (a playlist, artist,
     * the library shuffle, etc.) for display and for restoring the label on
     * relaunch. Defaults to [com.stash.core.model.PlaybackSource.Unknown] for
     * call sites that don't yet supply one.
     */
    suspend fun setQueue(
        tracks: List<Track>,
        startIndex: Int = 0,
        source: com.stash.core.model.PlaybackSource = com.stash.core.model.PlaybackSource.Unknown,
    )

    /** A standalone song tap, not an album, playlist, Play all or Shuffle action. */
    suspend fun playSongFromList(
        tracks: List<Track>,
        startIndex: Int,
        source: com.stash.core.model.PlaybackSource,
    ) = setQueue(tracks, startIndex, source)

    /**
     * What the song [trackId] is played from, for its listen ("Your listening" shows an album or a playlist as one
     * card): the queue's source when the song came with it, [com.stash.core.model.PlaybackSource.Unknown] when it
     * didn't (a song added to an album's queue with Play next, a queue another app such as Android Auto put in the
     * player, a Listen Together session). The default trusts the queue's source; the real player checks.
     */
    fun playedFrom(trackId: Long): com.stash.core.model.PlaybackSource = playerState.value.source

    /**
     * Covers learnt after the queue was set (Your record's songs come with their words only, their covers found as they play):
     * each queued track [arts] names by id that has no cover yet takes its URL, on the queue's rows and on the player's items,
     * the playing one and the media session's included. A track's own cover is never replaced. Nothing for tracks not queued.
     */
    suspend fun learnArtwork(arts: Map<Long, String>) = Unit

    /**
     * The listener edited song [trackId] (Edit details), or put it back: the queue and what is playing show its row as it is
     * now. [words], [cover]: the row's names, or its cover, are shown in place of a catalog's.
     */
    suspend fun showEdited(trackId: Long, words: Boolean, cover: Boolean) = Unit

    /**
     * Restore the last-played queue — full queue, saved current track,
     * saved position, and shuffle state — and start playing. Reuses the
     * normal [setQueue] resolution path, so it works in both offline and
     * online modes (downloaded files and streamed tracks) with background
     * queue fill, exactly like a normal playlist tap.
     *
     * Fire-and-forget: the work runs on the repository's own scope so the
     * caller (a no-UI trampoline activity launched from an app shortcut /
     * Bluetooth routine) can finish immediately. Falls back to the most
     * recently played / added track when no queue has been persisted yet.
     */
    fun resumeLastQueue()

    /**
     * When the screen only shows the restored last session (#462: nothing in the player yet), loads it
     * into the player, paused and unprepared, and returns true. Listen Together calls this before
     * hosting, so the room starts from the song the host is looking at instead of from nothing.
     */
    suspend fun loadRestoredQueue(): Boolean = false

    /**
     * "Pick up where you left off" (link-sync spec §8.3): replaces the queue with one continued from a linked browser.
     * [plan]'s first songs play at once from its position; the rest is matched in the background and put around them
     * without interrupting, with the other device's shuffle order and repeat. False when the player can't take it now
     * (no controller, a Listen Together session).
     */
    suspend fun restoreHandoff(plan: com.stash.core.media.handoff.HandoffQueuePlan): Boolean = false

    /**
     * v0.9.14: Replace the queue with a freshly-shuffled snapshot of the
     * user's entire downloaded library, begin playback, and arm the
     * auto-grow watcher so the queue refills from the unused remainder
     * once the user nears the tail. No-op if no tracks are downloaded.
     */
    /** Shuffle-play every downloaded track. Returns false when there is
     * nothing downloaded to shuffle (caller surfaces the why). */
    suspend fun shuffleLibrary(): Boolean

    /**
     * Insert [track] immediately after the currently-playing track in the queue.
     * Playback continues uninterrupted; the inserted track will play next.
     * Returns false when the track is not playable in the current mode or the
     * player controller is unavailable.
     */
    suspend fun addNext(track: Track): Boolean

    /**
     * Append [track] to the end of the current queue.
     * Playback continues uninterrupted. Returns false when the track is not
     * playable in the current mode or the player controller is unavailable.
     */
    suspend fun addToQueue(track: Track): Boolean

    /**
     * Append [tracks] (in order) to the end of the current queue.
     * Single MediaController.addMediaItems round-trip — preferred
     * over looping the single-track variant for known-size batches
     * like an album's full tracklist or an artist's catalog. Empty
     * list is a no-op. Returns true when at least one track was appended.
     *
     * Playback continues uninterrupted.
     */
    suspend fun addToQueue(tracks: List<Track>): Boolean

    /**
     * Whether the queue [setQueue] started from [source] is no longer the one playing: something else was put on since, or
     * this phone is in someone else's session. For what Stash adds to a queue by itself, once its first songs play (an
     * artist's albums, the next Community posts): ask this before each add, and stop when it's true. In a session an add goes
     * to the room, so songs nobody there picked would land in the host's queue.
     */
    fun queueReplaced(source: com.stash.core.model.PlaybackSource): Boolean = false

    /**
     * Start a radio station seeded from an artist or track. Builds a balanced
     * queue and arms self-extension; replaces any current queue/station.
     * Returns a [com.stash.core.model.RadioStartResult] naming the exact
     * outcome; anything but [com.stash.core.model.RadioStartResult.Started]
     * is a no-op.
     *
     * [keepCurrent] = true (the Now Playing "Start radio from this song" case):
     * the seed IS the currently-playing track, so DON'T restart it — keep the
     * current item playing and splice the discoveries around it.
     */
    suspend fun startRadio(
        seed: com.stash.core.data.radio.RadioSeed,
        keepCurrent: Boolean = false,
    ): com.stash.core.model.RadioStartResult

    /**
     * A radio button: opens the Start a radio sheet on [from] (recommendations v2), where the listener can add more to
     * start from and choose how far the station reaches, and it starts from there. With "Start radio right away" on
     * (Settings > Playback) a song or an artist starts its station at once instead, from the saved engine and reach,
     * and [radioStarting] shows it being built; a playlist still opens the sheet. [keepCurrent]: [from] is the song
     * playing now. Nothing where there is no sheet (hand-built players in tests).
     */
    fun requestRadio(from: com.stash.core.media.radio.RadioPick, keepCurrent: Boolean = false) {}

    /**
     * Opens the Start a radio sheet on [from] whatever "Start radio right away" says: Now Playing's long press on its
     * radio button and its Radio options row, the way back to the sheet's choices when radio buttons skip it.
     */
    fun openRadioSheet(from: com.stash.core.media.radio.RadioPick, keepCurrent: Boolean = false) {}

    /**
     * True while a station a radio button started at once ([requestRadio] with "Start radio right away" on) is being
     * built: the tuning indicators show it, and radio buttons do nothing meanwhile. Always false without that switch.
     */
    val radioStarting: StateFlow<Boolean> get() = NotStartingRadio

    /** Stop the active station (queued tracks remain; no more auto-grow). */
    fun stopRadio()

    /** Tune the phone's player to a live broadcast. A refusal leaves the music queue untouched. */
    suspend fun tuneIn(station: com.stash.core.media.radio.InternetStation): StreamRoutingResult =
        StreamRoutingResult.NotAvailable

    /** The live station, independent of the song title currently sent by the broadcaster. */
    val currentStation: Flow<com.stash.core.media.radio.InternetStation?> get() = kotlinx.coroutines.flow.flowOf(null)

    fun stopBroadcast() {}

    /**
     * True while a live station plays. [addNext] and [addToQueue] then refuse every song and say why themselves
     * ([userMessages]), so a caller adds no "Couldn't add" of its own over it.
     */
    val stationPlays: Boolean get() = false

    /** Live label of the active station's seed (null when no station). */
    val radioSeedLabel: StateFlow<String?>

    /** Toggle shuffle mode on/off. */
    suspend fun toggleShuffle()

    /** Cycle repeat mode: OFF -> ALL -> ONE -> OFF. */
    suspend fun cycleRepeatMode()

    /**
     * Remove the track at [index] from the playback queue.
     * Silently ignored if the index is out of bounds.
     */
    suspend fun removeFromQueue(index: Int)

    /**
     * Put [track] into the queue so it shows at row [index] of the queue the UI displays (the
     * same index space as [removeFromQueue], [moveInQueue] and [skipToQueueIndex]): the queue
     * sheet's Undo after a swipe-remove. Playback continues uninterrupted. [index] is clamped to
     * the queue. Returns false when nothing was inserted (no player, an empty queue, a Listen
     * Together session, which owns the queue).
     *
     * Defaults to false so a stand-in repository needs nothing for a sheet it never shows.
     */
    suspend fun insertInQueue(index: Int, track: Track): Boolean = false

    /**
     * Takes every queue entry whose track id is in [trackIds] out of the live queue (files deleted
     * from All Songs). Playback moves on if the playing one is among them. Default: nothing to do.
     */
    fun evictFromQueue(trackIds: Set<Long>) = Unit

    /**
     * Move the track at position [from] to position [to] within the playback queue.
     * Both indices refer to the current MediaController item list.
     */
    suspend fun moveInQueue(from: Int, to: Int)

    /**
     * Jump playback to the track at [index] in the queue.
     * Starts from the beginning of that track.
     */
    suspend fun skipToQueueIndex(index: Int)

    /**
     * v0.9.27: Streaming-aware single-track playback entry point. Runs
     * the routing decision tree for [track] (downloaded → local file;
     * streamable + streaming-on → resolve + cache + stream; etc.). On
     * [StreamRoutingResult.Item], the controller is asked to play the
     * resolved [MediaItem] immediately, replacing the current queue with
     * a single-item queue. On any refusal variant, the controller is
     * **not** touched and the variant is returned so the caller can
     * render a user-visible reason (snackbar).
     *
     * Distinct from [setQueue] because the latter pre-assumes local-only
     * playback and doesn't run the streaming routing. Once Task 18's row
     * treatment lands the Library tap path will migrate to this method.
     */
    suspend fun playTrack(track: Track): StreamRoutingResult

    /**
     * v0.9.27: Streaming-only playback entry point for the Search tab
     * (Task 20). Search results carry [TrackItem], a lightweight model
     * that doesn't yet have a [Track] / [com.stash.core.data.db.entity.TrackEntity]
     * because the song hasn't been imported into the user's library. The
     * routing layer inline-constructs a transient [com.stash.core.data
     * .db.entity.TrackEntity] and runs the streaming branch directly —
     * never a local-file branch, because by definition a search-result
     * track isn't on disk.
     *
     * Returns the same [StreamRoutingResult] variants as [playTrack] so
     * the Search ViewModel can render the same set of snackbars.
     */
    suspend fun playFromStream(item: TrackItem): StreamRoutingResult

    /**
     * A streaming quality setting just changed while a song plays (Now Playing's
     * Streaming quality sheet, #716). The next song was usually resolved already, when
     * this one started, so it would play at the old quality; this resolves it again
     * under the new setting. The song playing keeps its stream: switching it would
     * mean restarting it.
     */
    suspend fun reresolveNextStream() = Unit

    /**
     * "Find a better match" (Now Playing ⋮): the song playing now plays YouTube video [videoId] instead, in its own
     * slot, going on from where it is ([otherVersionStartMs]: clamped to [versionDurationMs] when that is known). The
     * rest of the queue, the shuffle order and the repeat mode are untouched. For this play only: no library row,
     * download or cached link changes, so the song's own version comes back the next time it is queued. Only the
     * stream changes: the slot keeps the song's own title, artist, album, artwork and video id (the original item's,
     * see [otherVersionPlaying]), so Now Playing, the notification, the lock screen and the widget show the same song.
     *
     * [trackId] is the song the version was picked for: if another song plays by the time the stream is found,
     * nothing changes. Refused ([OtherVersionResult.NotHere]) while the music isn't this phone's own queue: a
     * Listen Together room owns it, a Cast speaker reloads a song only when its id changes (and the swap keeps it),
     * and a linked browser or computer plays its own copy.
     *
     * Defaults to [OtherVersionResult.NotHere] so a stand-in repository needs nothing for a sheet it never shows.
     */
    suspend fun playOtherVersion(videoId: String, trackId: Long, versionDurationMs: Long): OtherVersionResult =
        OtherVersionResult.NotHere

    /**
     * Undo for [playOtherVersion]: the version it replaced goes back, at the position it had reached, if the same
     * slot still plays the swapped-in version. False when nothing was put back.
     */
    suspend fun undoOtherVersion(): Boolean = false

    /**
     * The YouTube video song [trackId] plays, in the slot playing now, when it is a version [playOtherVersion] put
     * there (so [restoreOriginalVersion] can put back what the slot held before); null otherwise. The song's own
     * words, art and video id stay as they were under a picked version, so this is the only place that says which
     * video plays.
     */
    suspend fun otherVersionPlaying(trackId: Long): String? = null

    /**
     * "Back to the original": the slot playing song [trackId] gets back the item it held before the first
     * [playOtherVersion] on it (the Tidal FLAC, say), however many picks and undos came since, going on from where
     * the song is (clamped to the song's own length). False when nothing was put back: the slot doesn't play a
     * picked version, or the music isn't this phone's own queue any more.
     */
    suspend fun restoreOriginalVersion(trackId: Long): Boolean = false
}
