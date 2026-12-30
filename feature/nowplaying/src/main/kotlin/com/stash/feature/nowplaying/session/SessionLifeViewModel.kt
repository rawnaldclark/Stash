package com.stash.feature.nowplaying.session

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.stash.core.media.listen.ListenTogetherController
import com.stash.core.media.listen.ListenTogetherController.Command
import com.stash.core.media.listen.ListenTogetherState
import com.stash.core.media.listen.SessionEvent
import com.stash.core.model.listen.RoomProtocol
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import javax.inject.Inject

/**
 * The room's life (Sessions step 4): the room's feed, built from what happens in the session (arrivals, phrases, the
 * faces people send) and kept only for it; saying a phrase; telling the room about a save; and "Hi all" lit for a
 * newcomer's first seconds.
 */
@HiltViewModel
class SessionLifeViewModel @Inject constructor(
    private val controller: ListenTogetherController,
) : ViewModel() {

    private val _feed = MutableStateFlow(Feed())
    internal val feed: StateFlow<Feed> = _feed.asStateFlow()

    private val _activity = MutableStateFlow(ActivityLog())

    /** Everything the room did this session, newest first ([ActivityLog]): the host's See all. */
    internal val activity: StateFlow<ActivityLog> = _activity.asStateFlow()

    /** Requests already in [activity], so a list that comes again adds nothing. */
    private val requestsSeen = HashSet<String>()

    private val _greet = MutableStateFlow(false)

    /** True for a listener's first [GREET_MS] in a session: "Hi all" is lit among the room's phrases. */
    val greet: StateFlow<Boolean> = _greet.asStateFlow()

    private val _energy = MutableStateFlow(0)

    /**
     * The crowd's energy (UX spec §8): how many reactions and phrases the others sent in the last [ENERGY_MS],
     * counted on this phone. The booth shows it, so the host can feel the room at a glance.
     */
    val energy: StateFlow<Int> = _energy.asStateFlow()

    /** When each counted reaction or phrase arrived, oldest first. */
    private val energyAt = ArrayDeque<Long>()
    private var energyTick: Job? = null

    /** Test seam for the clock. */
    internal var clock: () -> Long = { System.currentTimeMillis() }

    /**
     * New face lines in the feed, at most four a second (the floaters' own limit, [ReactionGate]): a full room sends
     * far more than anyone can read. A face that folds into its sender's line always counts.
     */
    private var faceGate = ReactionGate()

    /** The song (by the room's key) already announced as a favourite, so its line is said once. */
    private var favouriteSaid = -1
    private var lastSongSaid = false

    init {
        // A new session starts with an empty feed, and greets a listener. A private one can change hands: the feed is the
        // room's, so it stays, and nobody is greeted again.
        viewModelScope.launch {
            var hosting = false
            controller.state
                .map { (it as? ListenTogetherState.InRoom)?.also { r -> hosting = r.isHost }?.code }
                .distinctUntilChanged()
                .collectLatest { entered ->
                    _feed.value = Feed()
                    _activity.value = ActivityLog()
                    requestsSeen.clear()
                    faceGate = ReactionGate()
                    energyAt.clear()
                    countEnergy()
                    favouriteSaid = -1
                    lastSongSaid = false
                    _greet.value = entered != null && !hosting
                    if (_greet.value) {
                        delay(GREET_MS)
                        _greet.value = false
                    }
                }
        }
        viewModelScope.launch {
            controller.said.collect { said ->
                val room = session() ?: return@collect
                if (said.from != room.myId) energised()
                if (said.phrase !in RoomProtocol.PHRASES) return@collect // a newer app's: nothing to show
                add(FeedLine.Said(nameOf(room, said.from), said.phrase), said.from)
                note(RoomActivity.Kind.PHRASE, said.from, nameOf(room, said.from), said.phrase)
            }
        }
        viewModelScope.launch {
            controller.reactions.collect { reaction ->
                val room = session() ?: return@collect
                if (reaction.from != room.myId) energised()
                // One this app doesn't know (a newer app's face) shows as nothing, here as over the cover.
                if (faceText(reaction.emoji) == null) return@collect
                val name = nameOf(room, reaction.from)
                note(RoomActivity.Kind.FACE, reaction.from, name, reaction.emoji)
                // Into the feed too, this phone's own included (the room sends it back): "Sam  ʕ•ᴥ•ʔ".
                val line = FeedLine.Reacted(name, reaction.emoji)
                val now = clock()
                if (_feed.value.foldsAt(line, now, reaction.from) >= 0 || faceGate.allow(now)) add(line, reaction.from)
            }
        }
        viewModelScope.launch {
            controller.deckOuts.collect { out ->
                val room = session() ?: return@collect
                if (out.memberId != room.myId) add(FeedLine.OffDecks(nameOf(room, out.memberId)), out.memberId)
            }
        }
        viewModelScope.launch {
            controller.events.collect { event ->
                val room = session() ?: return@collect
                // Friends' comings, goings and songs are the feed of a private session; "tuned in" is a station's word.
                if (room.isPrivate) add(FeedLine.Did(event, mine = event.memberId == room.myId), event.memberId)
                if (event.kind == SessionEvent.Kind.JOINED && event.memberId != room.myId) {
                    // A regular is greeted as one: the room marks them in its members.
                    val regular = room.members.firstOrNull { it.id == event.memberId }?.regular == true
                    if (!room.isPrivate) add(if (regular) FeedLine.Back(event.name) else FeedLine.Joined(event.name), event.memberId)
                    note(RoomActivity.Kind.JOIN, event.memberId, event.name?.takeIf(String::isNotBlank), "")
                }
            }
        }
        viewModelScope.launch {
            controller.state.collect { state ->
                val room = state as? ListenTogetherState.InRoom ?: return@collect
                // Each request once, as it arrives (the host and co-hosts see everyone's; a listener, their own). A private
                // session's are suggestions.
                val asked = if (room.isPrivate) room.suggestions.map { Triple(it.id, it.from, it.track) } else room.requests.map { Triple(it.id, it.from, it.track) }
                for ((id, from, track) in asked) {
                    if (!requestsSeen.add(id)) continue
                    note(RoomActivity.Kind.REQUEST, from, nameOf(room, from), "${track.title} · ${track.artist}")
                }
                // "Last song", once each time the host calls it.
                val last = room.session?.lastSong == true
                if (last && !lastSongSaid) add(FeedLine.LastSong)
                lastSongSaid = last
                val stats = room.songStats ?: return@collect
                val title = room.track?.title ?: return@collect
                if (stats.favourite && stats.trackKey != favouriteSaid) {
                    favouriteSaid = stats.trackKey
                    add(FeedLine.Favourite(title))
                }
            }
        }
    }

    /** One more reaction or phrase from the crowd. */
    private fun energised() {
        energyAt.addLast(clock())
        countEnergy()
    }

    /** Drops what's older than [ENERGY_MS], and comes back when the oldest left is. */
    private fun countEnergy() {
        val now = clock()
        while (energyAt.isNotEmpty() && now - energyAt.first() >= ENERGY_MS) energyAt.removeFirst()
        _energy.value = energyAt.size
        energyTick?.cancel()
        val oldest = energyAt.firstOrNull() ?: return
        energyTick = viewModelScope.launch {
            delay(oldest + ENERGY_MS - now)
            countEnergy()
        }
    }

    private fun session(): ListenTogetherState.InRoom? = controller.state.value as? ListenTogetherState.InRoom

    private fun nameOf(room: ListenTogetherState.InRoom, id: String): String? =
        (room.members.firstOrNull { it.id == id }?.name ?: room.names[id])?.takeIf(String::isNotBlank)

    /** [who]: the member the line is about, for their face beside it. */
    private fun add(line: FeedLine, who: String? = null) = _feed.update { it.add(line, clock(), who) }

    private fun note(kind: RoomActivity.Kind, who: String, name: String?, what: String) =
        _activity.update { it.add(kind, who, name, what, clock()) }

    /** Says a phrase. The first one a newcomer says puts "Hi all"'s light out. */
    fun say(phrase: String) {
        _greet.value = false
        controller.send(Command.Say(phrase))
    }

    /** The heart was just filled for the session's song: the room counts it. */
    fun saved() = controller.send(Command.SavedSong)

    private companion object {
        const val GREET_MS = 10_000L

        /** How far back the crowd's energy counts. */
        const val ENERGY_MS = 60_000L
    }
}
