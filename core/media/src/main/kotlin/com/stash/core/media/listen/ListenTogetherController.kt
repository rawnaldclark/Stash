package com.stash.core.media.listen

import android.content.Context
import android.content.Intent
import androidx.annotation.PluralsRes
import androidx.annotation.StringRes
import com.stash.core.media.service.StashPlaybackService
import com.stash.core.model.listen.RoomMember
import com.stash.core.model.listen.RoomRequest
import com.stash.core.model.listen.RoomSuggestion
import com.stash.core.model.listen.DecksInfo
import com.stash.core.model.listen.ServerMessage
import com.stash.core.model.listen.SongStats
import com.stash.core.model.listen.SessionInfo
import com.stash.core.model.share.SharedTrack
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow

sealed interface ListenTogetherState {
    data object Idle : ListenTogetherState

    /** [station]: the station whose session this is (Sessions), also while moving to its newer session; null for a private room. */
    data class Connecting(val hosting: Boolean, val station: String? = null) : ListenTogetherState
    data class InRoom(
        val code: String,
        /** The invite link, `https://…/l/{code}`; a session's is its station's, `https://…/s/{id}`. */
        val url: String,
        val myId: String,
        val isHost: Boolean,
        val hostId: String?,
        val members: List<RoomMember>,
        val suggestions: List<RoomSuggestion>,
        /** "Reconnecting…": playback carries on from the last timeline meanwhile (spec §6). */
        val reconnecting: Boolean = false,
        /** "This song isn't available to you". */
        val unavailable: Boolean = false,
        /** "Waiting for Rawn…": this guest has the song, and the room is holding it until the host's phone has it too. */
        val waitingForHost: Boolean = false,
        /** "Your version may be a few seconds off": duration differs from the host's by over 2 s (spec §4). */
        val versionMismatch: Boolean = false,
        /** Paused on this phone by an unplug or a call while the room plays on: "Paused — tap to rejoin". */
        val pausedLocally: Boolean = false,
        /** The room's current song; [SharedTrack.addedBy] says whose pick it is. */
        val track: SharedTrack? = null,
        /** What plays next in the room, each song with who added it. */
        val queue: List<SharedTrack> = emptyList(),
        /** The room's queue version [queue] is at: an Up next edit built from this [queue] sends it back. */
        val qv: Int? = null,
        /** Everyone seen this session, id → name, kept after they leave so "Maya's pick" still says Maya. */
        val names: Map<String, String?> = emptyMap(),
        /** The room knows guest adds (an older Worker only knows suggestions): the host's switch can be shown. */
        val roomKnowsAdds: Boolean = false,
        /** A guest's Play next and Add to queue go straight into the queue now; otherwise a guest suggests. */
        val guestsAdd: Boolean = false,
        /**
         * The room takes the text faces and the quick phrases: every public session, and a private one unless its Worker is
         * from before it had them. Without it, only the six emoji.
         */
        val livelyRoom: Boolean = false,
        /** This phone's own "Let guests add songs" (the host's switch shows it; it rules whenever this phone hosts). */
        val myGuestsAdd: Boolean = true,
        /** The host's app is older than guest adds: "Rawn's Stash needs an update to let you add songs." */
        val hostAppOutdated: Boolean = false,
        /** A session's state (its station, listeners, co-hosts, Auto-accept, presence); null in a private room. */
        val session: SessionInfo? = null,
        /** This phone's part in the session; null in a private room. */
        val role: SessionRole? = null,
        /** The waiting requests this phone may see: all of them for the host and co-hosts, a listener's own. */
        val requests: List<RoomRequest> = emptyList(),
        /** In a session, the room's song is playing on this phone now: what a listener's time toward a station's vote counts. */
        val onAir: Boolean = false,
        /** In a session, the playing song's crowd counts: people who reacted and saved, and whether it's a crowd favourite. */
        val songStats: SongStats? = null,
        /** In a session, the open decks (who's on, whose turn is next, the line); null while they're closed. */
        val decks: DecksInfo? = null,
        /**
         * For the host of a session: how many of this station's sessions each listener stayed for before this one, by
         * member id. Empty for everyone else, and for listeners on their first visits.
         */
        val visits: Map<String, Int> = emptyMap(),
    ) : ListenTogetherState
}

/** A phone's part in a session: who plays the music, who helps (adds straight in, takes songs out), who listens. */
enum class SessionRole { HOST, COHOST, LISTENER }

/**
 * Something a person did in the room, for a short named notice: "Maya joined", "Rawn skipped", "Sam added Xtal".
 * [song] and [count]: ADDED's first song and how many; SKIPPED_UNAVAILABLE's song ([memberId] is the host who can't
 * play it).
 */
data class SessionEvent(val kind: Kind, val memberId: String, val name: String?, val song: String? = null, val count: Int = 1) {
    /** HOSTING: [memberId] is the new host (maybe this phone: "You're hosting now"). */
    enum class Kind { JOINED, LEFT, SKIPPED, WENT_BACK, PAUSED, RESUMED, HOSTING, ADDED, SKIPPED_UNAVAILABLE }
}

/**
 * The one door between the UI and the Listen Together engine (spec §5). A singleton, so the UI,
 * PlayerRepositoryImpl and StashPlaybackService share it. The session inside the service reads
 * [commands] and publishes [state]. [active] gates everything else that reacts to the player.
 */
@Singleton
class ListenTogetherController @Inject constructor(@ApplicationContext private val context: Context) {
    sealed interface Command {
        data object Host : Command
        data class Join(val code: String) : Command

        /** Tune in to station [stationId]'s session, room [code] (Sessions). Leaves any room first, as [Join] does. */
        data class TuneIn(val code: String, val stationId: String) : Command

        /**
         * Go live: open a session for this phone's station [stationId], hosted as [name] (the station's DJ name, or
         * null for the display name). The user's queue becomes the session's, as with [Host]. Only from outside a room.
         */
        data class GoLive(val stationId: String, val name: String? = null) : Command

        /** A listener leaves; a host hands the room to the longest-joined listener, then leaves. A session's host ends it. */
        data object Leave : Command
        /** Host only: ends the room for everyone. */
        data object End : Command
        data class React(val emoji: String) : Command
        data class Suggestion(val id: String, val add: Boolean) : Command
        data class MakeHost(val memberId: String) : Command
        /** Host only: Up next after the host removed or moved songs. Replaces the room's queue. */
        /** [qv]: the room version the screen's queue was at when the host edited it ([ListenTogetherState.InRoom.qv]). */
        data class SetQueue(val queue: List<SharedTrack>, val qv: Int? = null) : Command
        /** A guest takes their own song out of Up next; it was at [at]. */
        data class Unqueue(val track: SharedTrack, val at: Int) : Command
        /** "Let guests add songs": remembered by the caller, sent to the room while this phone hosts. */
        data class SetGuestsAdd(val on: Boolean) : Command
        /** Catch up with the room after a local pause (see [ListenTogetherState.InRoom.pausedLocally]). */
        data object Rejoin : Command

        // ── A session's host and co-hosts (Sessions step 3) ──

        /** The host or a co-host answers waiting request [id]: Play next, Add to queue, or pass. */
        data class AnswerRequest(val id: String, val answer: RequestAnswer) : Command

        /** A listener takes back their own request [id] while it still waits for an answer. */
        data class CancelRequest(val id: String) : Command

        /** Host only: while on, requests go straight into the queue. */
        data class SetAutoAccept(val on: Boolean) : Command

        /** Host only: [memberId] becomes a co-host, or stops being one. */
        data class SetCohost(val memberId: String, val on: Boolean) : Command

        /** Host only: [memberId] leaves the session and can't come back. A co-host stops being one first. */
        data class Boot(val memberId: String) : Command

        /**
         * A co-host's Skip: the room passes it to the host's phone, which moves on. Its own command because a
         * listener's player takes no "next" (a co-host is a listener to the player), so a transport Skip never arrives.
         */
        data object Skip : Command

        /** Host only, "End after this song": the session ends when the playing song does. [on] false takes it back. */
        data class LastSong(val on: Boolean) : Command

        // ── Open decks (Sessions step 7) ──

        /** Host only: opens or closes the decks. */
        data class OpenDecks(val open: Boolean) : Command

        /** A listener sits down with [track] ready (or joins the line); already on the decks, it replaces their ready song. */
        data class DeckPick(val track: SharedTrack) : Command

        /** Steps down from the decks, or leaves the line. */
        data object LeaveDecks : Command

        /** Host only: takes [memberId] off the decks. */
        data class RemoveFromDecks(val memberId: String) : Command

        /** A quick phrase, by its id ([com.stash.core.model.listen.RoomProtocol.PHRASES]), where the room takes them. */
        data class Say(val phrase: String) : Command

        /** This phone saved the session's playing song to Liked Songs: the room counts it, once a person. */
        data object SavedSong : Command

        /** [inBooth] changed: a session's host tells the room. Sent by [setInBooth], never by a screen. */
        data object PresenceChanged : Command
    }

    /** What a host or co-host does with a request. */
    enum class RequestAnswer(val action: String) { NEXT("next"), QUEUE("queue"), PASS("pass") }

    private val _active = MutableStateFlow(false)
    /** True from the moment a session starts until it ends (spec §4 "One session-active flag"). */
    val active: StateFlow<Boolean> = _active.asStateFlow()

    private val _sessionEnds = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    /** Fires once each time a session ends; PlayerRepositoryImpl puts the user's queue back on it. */
    val sessionEnds: SharedFlow<Unit> = _sessionEnds.asSharedFlow()

    private val _state = MutableStateFlow<ListenTogetherState>(ListenTogetherState.Idle)
    val state: StateFlow<ListenTogetherState> = _state.asStateFlow()

    private val _reactions = MutableSharedFlow<ServerMessage.Reaction>(extraBufferCapacity = 16)
    val reactions: SharedFlow<ServerMessage.Reaction> = _reactions.asSharedFlow()

    private val _events = MutableSharedFlow<SessionEvent>(extraBufferCapacity = 8)
    /** Named room events for the Now Playing notice; never replayed. */
    val events: SharedFlow<SessionEvent> = _events.asSharedFlow()

    private val _messages = MutableSharedFlow<String>(extraBufferCapacity = 4)
    /** One-line notices for a toast: "Session ended", "This session is full", … */
    val messages: SharedFlow<String> = _messages.asSharedFlow()

    /** Read by the session in the playback service; commands queue up until it is running. */
    internal val commands = Channel<Command>(Channel.UNLIMITED)

    @Volatile internal var serviceAttached = false

    /**
     * Whether Stash is on this phone's screen, from the app's own lifecycle. A session's host says it to the room
     * ("Maya is in the booth" / "Maya is away"), when it changes and after every reconnect.
     */
    @Volatile var inBooth: Boolean = true
        private set

    /** The app came to the screen ([on]) or left it. Outside a room this only remembers: it never starts the service. */
    fun setInBooth(on: Boolean) {
        if (inBooth == on) return
        inBooth = on
        if (_active.value) commands.trySend(Command.PresenceChanged)
    }

    /**
     * The person chose to leave the room they're in (rather than it ending around them): what the recap recorder
     * reads to tell the two apart. Set by [send], cleared by the recorder.
     */
    @Volatile var userLeft: Boolean = false

    fun send(command: Command) {
        if (command == Command.Leave) userLeft = true
        commands.trySend(command)
        // The session lives in the playback service, which stops itself after 5 idle minutes.
        // The user is looking at the app when they tap Start or Join, so a plain start is allowed.
        if (!serviceAttached) runCatching { context.startService(Intent(context, StashPlaybackService::class.java)) }
    }

    fun rejoin() = send(Command.Rejoin)

    /**
     * True from a session's end until PlayerRepositoryImpl has put the user's queue back ([sessionEnds]).
     * Until then the player may still hold the session's song, so the repository saves nothing.
     * ponytail: relies on PlayerRepositoryImpl (a singleton the UI creates before any session can start)
     * already collecting [sessionEnds]; an emit with no collector would leave this set until the process dies.
     */
    @Volatile internal var restorePending = false

    /**
     * [restore] = false is the service shutting down: end quietly, with no [sessionEnds]. A restore then
     * would drive the dying service's player; the next launch's cold-start restore brings the queue back.
     */
    internal fun setActive(on: Boolean, restore: Boolean = true) {
        val was = _active.value
        val ending = was && !on && restore
        if (ending) restorePending = true // before `active` drops, so the save gate never opens in between
        _active.value = on
        if (ending) _sessionEnds.tryEmit(Unit)
    }

    internal fun publish(state: ListenTogetherState) { _state.value = state }
    internal fun reaction(reaction: ServerMessage.Reaction) { _reactions.tryEmit(reaction) }

    private val _deckOuts = MutableSharedFlow<ServerMessage.DeckOut>(extraBufferCapacity = 8)

    /** DJs the room took off the decks (skipped twice), for the feed. */
    val deckOuts: SharedFlow<ServerMessage.DeckOut> = _deckOuts.asSharedFlow()
    internal fun deckOut(out: ServerMessage.DeckOut) { _deckOuts.tryEmit(out) }

    private val _said = MutableSharedFlow<ServerMessage.Said>(extraBufferCapacity = 16)

    /** Quick phrases as they're said in the session, for its feed. */
    val said: SharedFlow<ServerMessage.Said> = _said.asSharedFlow()
    internal fun said(said: ServerMessage.Said) { _said.tryEmit(said) }
    internal fun message(text: String) { _messages.tryEmit(text) }
    internal fun message(@StringRes id: Int, vararg args: Any) = message(text(id, *args))
    internal fun text(@StringRes id: Int, vararg args: Any): String = context.getString(id, *args)
    internal fun quantityMessage(@PluralsRes id: Int, count: Int, vararg args: Any) =
        message(context.resources.getQuantityString(id, count, *args))
    internal fun event(event: SessionEvent) { _events.tryEmit(event) }
}
