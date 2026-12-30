package com.stash.feature.library.madeforyou

import android.content.Context
import android.content.res.Resources
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.stash.core.data.db.dao.ArtistImageDao
import com.stash.core.data.madeforyou.Allowance
import com.stash.core.data.madeforyou.Answer
import com.stash.core.data.madeforyou.AroundList
import com.stash.core.data.madeforyou.Brief
import com.stash.core.data.madeforyou.ListeningSummary
import com.stash.core.data.madeforyou.Live
import com.stash.core.data.madeforyou.MadeForYou
import com.stash.core.data.madeforyou.MadePlaylistDeletes
import com.stash.core.data.madeforyou.Pick
import com.stash.core.data.madeforyou.SavedPick
import com.stash.core.data.madeforyou.SavedPlaylist
import com.stash.core.data.madeforyou.SavedPlaylists
import com.stash.core.data.madeforyou.Version
import com.stash.core.data.madeforyou.WireSong
import com.stash.core.data.madeforyou.withSongsOf
import com.stash.core.data.prefs.StashBotPreference
import com.stash.core.data.repository.MusicRepository
import com.stash.core.data.supporter.ClaimResult
import com.stash.core.data.supporter.OpusPass
import com.stash.core.data.supporter.SupporterRepository
import com.stash.core.media.PlayerRepository
import com.stash.core.media.RadioStarter
import com.stash.core.model.PlaybackSource
import com.stash.core.model.Playlist
import com.stash.core.model.Track
import com.stash.core.model.isCloudSong
import com.stash.feature.library.R
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Which part of the screen is showing. [TurnOn] asks whether Stash Bot may be on, with what it sends. */
enum class Stage { Loading, Offer, TurnOn, Ask, Building, Result }

/** Why supporting is offered: playlists are for supporters only, or the week's free ones are used. */
enum class OfferWhy { Gate, Limit }

/** Whose songs the playlist is made of: the listener's own, both, or only ones new to them. */
enum class Balance(@param:androidx.annotation.StringRes val labelRes: Int, val wire: String) {
    Mine(R.string.madeforyou_balance_mine, "mine"),
    Blend(R.string.madeforyou_balance_blend, "blend"),
    New(R.string.madeforyou_balance_new, "new"),
}

/** Something to build the playlist around: an artist, or one of the listener's playlists ([playlistId] set). */
data class Source(val name: String, val image: String?, val sub: String = "", val playlistId: Long? = null) {
    val key: String get() = (if (playlistId != null) "p:$playlistId" else "a:") + name.lowercase()
}

/** Where the supporter claim is: asking for the email, or for the emailed code. */
/** [direct]: opened from the first screen's Supporter sign-in, so Back returns there in one step. */
data class Claim(val email: String = "", val code: String = "", val sent: Boolean = false, val busy: Boolean = false, val note: String? = null, val direct: Boolean = false)

/**
 * The making screen as it stands: one ordered [feed] of everything that has arrived (the app's own notes, the
 * thinking as headings and paragraphs, each chosen song and the aside it carries). The screen's [Pacer] decides how
 * much of it is shown and when; nothing here waits. [ready]: the answer is whole and saved, and the screen stays
 * until the listener opens the playlist.
 */
data class Making(
    /** What is finished, in order. */
    val done: List<Feed> = emptyList(),
    /** The source of the thought still arriving (everything since the last finished block). */
    val raw: String = "",
    /** The ask, as the header says it. */
    val title: String = "",
    val refilling: Boolean = false,
    val looking: Boolean = false,
    val ready: Boolean = false,
    val count: Int = Brief.DEFAULT_COUNT,
    /** A change to a playlist already made, not a first playlist: stopping it goes back to that playlist. */
    val change: Boolean = false,
    /** Characters of text in [done], kept to a large safety bound. */
    private val chars: Int = done.sumOf { it.units },
) {
    /** Everything that has arrived, including the paragraph being written (its finished sentences). */
    val feed: List<Feed> = FeedBuilder.openEntry(raw)?.let { done + it } ?: done

    /** The songs chosen so far, in order. */
    val landed: List<Pick> = done.mapNotNull { (it as? Feed.Song)?.pick }

    fun after(event: Live, resources: Resources): Making = when (event) {
        is Live.Thought -> thought(event.text)
        is Live.Landed -> closed().let { m ->
            val aside = event.aside.trim()
            val song = Feed.Song(event.pick)
            m.add(if (aside.isEmpty() || Thinking.isMeta(aside)) listOf(song) else listOf(song, Feed.Para(aside, ref = "${event.pick.title} \u00B7 ${event.pick.artist}")))
        }
        is Live.Looking -> closed().add(listOf(Feed.Note(looking(event.artists, resources)))).copy(looking = true)
        Live.Refill -> closed().add(listOf(Feed.Note(resources.getString(R.string.madeforyou_refill_note)))).copy(refilling = true)
    }

    /** The answer is whole: the paragraph still arriving is finished, and [count] is what it came to. */
    fun finished(count: Int): Making = closed().copy(ready = true, count = count)

    /**
     * How far the list is with [got] songs on it: "7 of 25". What a change comes to is not known before it is whole ("Longer"),
     * so until then it says only what is there.
     */
    fun tally(got: Int, resources: Resources): String = when {
        !change || ready -> resources.getString(R.string.madeforyou_tally_of, got, count.coerceAtLeast(got))
        got == 0 -> ""
        else -> MadeForYouViewModel.songs(got, resources)
    }

    private fun add(entries: List<Feed>) = copy(done = done + entries, chars = chars + entries.sumOf { it.units })

    /** The thought still arriving, finished. */
    private fun closed(): Making = if (raw.isBlank()) copy(raw = "") else thought("\n\n")

    private fun thought(piece: String): Making {
        if (chars >= MAX_CHARS) return this
        val blocks = FeedBuilder.blocks(raw + piece)
        val tail = blocks.lastOrNull()?.takeIf { !it.closed }
        val entries = blocks.filter { it.closed }.mapNotNull(FeedBuilder::entry)
        val next = when {
            tail == null -> ""
            tail.heading -> "**" + tail.raw
            else -> tail.raw
        }
        return copy(raw = next).add(entries)
    }

    private fun looking(artists: List<String>, resources: Resources): String {
        val named = artists.take(3).joinToString(", ")
        return if (artists.size > 3) {
            resources.getString(R.string.madeforyou_looking_artists_more, named, artists.size - 3)
        } else {
            resources.getString(R.string.madeforyou_looking_artists, named)
        }
    }

    private companion object {
        /** A safety bound, far past any real answer. */
        const val MAX_CHARS = 200_000
    }
}

/** The song a press and hold opened the menu for: as the playlist has it, and as the library does. */
data class SongMenu(val pick: Pick, val track: Track)

/** The question before the shown playlist is deleted. [everywhere]: it goes from all the listener's devices. */
data class DeleteAsked(val name: String, val everywhere: Boolean)

data class MadeForYouUiState(
    val stage: Stage = Stage.Loading,
    val allowance: Allowance? = null,
    val read: ListeningSummary.Read? = null,
    val ask: String = "",
    /** What was picked to build around. */
    val around: List<Source> = emptyList(),
    val artists: List<Source> = emptyList(),
    val playlists: List<Source> = emptyList(),
    /** The picker is open. */
    val picking: Boolean = false,
    /** The picker's tab: 0 artists, 1 the listener's playlists. */
    val tab: Int = 0,
    val query: String = "",
    val count: Int = Brief.DEFAULT_COUNT,
    val balance: Balance = Balance.Blend,
    val versions: List<Version> = emptyList(),
    /** The version shown. */
    val at: Int = 0,
    /** A change is being made to the shown version. */
    val changing: Boolean = false,
    val draft: String = "",
    /** The shown playlist, as it is on screen, is saved in the library. */
    val saved: Boolean = false,
    /** The playlist was opened from Home, already saved: back leaves the screen instead of going to the ask. */
    val opened: Boolean = false,
    /** The saving is under way. */
    val saving: Boolean = false,
    /** The making screen, while a playlist is being made. */
    val making: Making = Making(),
    val message: String? = null,
    val claim: Claim? = null,
    /** Not a supporter: a few playlists a week, from the smaller model. */
    val free: Boolean = false,
    /** Stash Bot is off: a saved playlist opens and plays, and nothing is asked of a server. */
    val off: Boolean = false,
    /** It was just turned on, and what the listener has is being read. */
    val turningOn: Boolean = false,
    val offer: OfferWhy = OfferWhy.Gate,
    /** Where the offer, or the question whether to turn Stash Bot on, was opened from, and back returns to; null when there is nowhere to return to. */
    val offerFrom: Stage? = null,
    val menu: SongMenu? = null,
    val deleteAsked: DeleteAsked? = null,
    /** The playlist this page was opened for is deleted: the page closes. */
    val gone: Boolean = false,
) {
    val version: Version? get() = versions.getOrNull(at)

    /** The picker's rows for its tab and what is typed. */
    val rows: List<Source>
        get() = (if (tab == 0) artists else playlists).let { all ->
            val q = query.trim()
            if (q.isEmpty()) all.take(60) else all.filter { it.name.contains(q, ignoreCase = true) }.take(60)
        }

    /** An artist typed that the library does not have: offered as it was typed. */
    val typed: Source?
        get() = query.trim().takeIf { tab == 0 && it.length >= 2 && artists.none { a -> a.name.equals(it, ignoreCase = true) } }?.let { Source(it, null, "Not in your Stash yet") }

    val canMake: Boolean get() = read?.thin == false
}

@HiltViewModel
class MadeForYouViewModel @Inject constructor(
    private val made: MadeForYou,
    private val summary: ListeningSummary,
    private val supporter: SupporterRepository,
    private val artistImages: ArtistImageDao,
    private val music: MusicRepository,
    private val savedPlaylists: SavedPlaylists,
    private val player: PlayerRepository,
    private val bot: StashBotPreference,
    savedState: SavedStateHandle,
    @param:ApplicationContext private val context: Context,
    private val deletes: MadePlaylistDeletes? = null,
    private val radioStarter: RadioStarter? = null,
) : ViewModel() {

    private val _state = MutableStateFlow(MadeForYouUiState())
    val state: StateFlow<MadeForYouUiState> = _state.asStateFlow()

    /** A saved playlist to open, from Home. */
    private val opening: Long? = savedState.get<Long>("playlistId")?.takeIf { it > 0 }

    /** Every song taken out by hand since the playlist was made: none of them comes back in a change. */
    private var removed: List<Pick> = emptyList()
    private var work: Job? = null

    /** The library's playlist that is shown, once there is one. */
    private val shown = MutableStateFlow<Long?>(null)
    private var playlistId: Long?
        get() = shown.value
        set(value) { shown.value = value }

    /** What the shown playlist was made from; a change is asked for against it. */
    private var brief: Brief = Brief("")

    /** The shown playlist is [SavedPlaylist.withoutCloud]. */
    private var withoutCloud = false

    /**
     * The rows the library had in the shown playlist when this page last read or saved it, or null when that is not
     * known. One that is there now and not in here was put in from elsewhere since ([takeIn]).
     */
    private var inLibrary: Set<Long>? = null

    /** Held while a save writes the playlist anew, so [takeIn] never takes what the save itself put there for a song from elsewhere. */
    private val library = Mutex()

    init {
        viewModelScope.launch {
            // Read from this phone only; the offer shows its covers before anyone is a supporter.
            val read = summary.read()
            val images = artistImages.observeAll().first().associate { it.artistName.lowercase() to it.imageUrl }
            val lists = attempt { music.getAllPlaylists().first() }.orEmpty()
                .filter { it.isActive && it.trackCount > 0 && it.sourceId != DOWNLOADS_MIX && !it.sourceId.startsWith(MadeForYou.SOURCE_PREFIX) && it.id !in read.cloudOnlyPlaylists }
                .map { Source(it.name, it.artUrl, songs(it.trackCount, context.resources), it.id) }
            _state.update { it.copy(read = read, artists = read.artists.map { name -> Source(name, images[name.lowercase()]) }, playlists = lists) }
            enter()
            followSwitch()
        }
        viewModelScope.launch { followPlaylist() }
    }

    /**
     * Someone comes in: a saved playlist if one was asked for, else the ask. A listener who is not a supporter gets
     * the ask too when the Worker gives free playlists, else the offer. While Stash Bot is off, the question whether
     * to turn it on takes the ask's place, and no server is called: not for what is left, nor for a supporter's pass.
     */
    private suspend fun enter() {
        if (!bot.current()) {
            val saved = toOpen()
            if (saved != null) show(saved)
            _state.update { it.copy(off = true, stage = if (saved != null) Stage.Result else Stage.TurnOn) }
            return
        }
        _state.update { it.copy(off = false) }
        val pass = supporter.opusPass()
        if (pass !is OpusPass.Ok) {
            // A playlist already saved opens whatever the Worker says.
            val saved = toOpen()
            if (saved != null) show(saved)
            val a = made.allowance()
            _state.update {
                // A supporter who is not covered right now is told why they have the free ones.
                val why = when (pass) {
                    is OpusPass.Lapsed -> context.getString(R.string.madeforyou_opus_lapsed, day(pass.untilSec))
                    OpusPass.Reclaim -> context.getString(R.string.madeforyou_opus_reclaim)
                    OpusPass.Unknown -> context.getString(R.string.madeforyou_opus_unknown)
                    else -> null
                }
                val known = it.copy(free = true, allowance = (a as? Answer.Ok)?.value ?: it.allowance, message = why ?: it.message, claim = null)
                when {
                    saved != null -> known
                    // Stash Bot was turned on from a playlist: back to it.
                    it.offerFrom == Stage.Result && it.version != null -> known.copy(stage = Stage.Result, offerFrom = null)
                    a == Answer.NotSupporter -> known.copy(stage = Stage.Offer, offer = OfferWhy.Gate, offerFrom = null)
                    else -> known.copy(stage = Stage.Ask)
                }
            }
            return
        }
        val saved = toOpen()
        if (saved != null) show(saved)
        else _state.update {
            // Someone who turned Stash Bot on, or became a supporter, to change a playlist goes back to it.
            val stage = if (it.offerFrom == Stage.Result && it.version != null) Stage.Result else Stage.Ask
            it.copy(stage = stage, claim = null, message = null)
        }
        _state.update { it.copy(free = false, offer = OfferWhy.Gate, offerFrom = null) }
        when (val a = made.allowance()) {
            is Answer.Ok -> _state.update { it.copy(allowance = a.value) }
            Answer.NotSupporter -> _state.update { it.copy(stage = Stage.Offer) }
            else -> Unit
        }
    }

    /** The saved playlist this page was opened for, until it is shown. */
    private suspend fun toOpen(): SavedPlaylist? {
        val id = opening?.takeIf { _state.value.versions.isEmpty() } ?: return null
        // The library says which songs are in it, and what was kept of it says why. A restored backup has only the songs.
        val playlist = attempt { music.getPlaylistWithTracks(id) }
        val tracks = playlist?.tracks.orEmpty()
        val saved = savedPlaylists.get(id) ?: SavedPlaylist(playlistId = id, name = playlist?.name.orEmpty()).takeIf { tracks.isNotEmpty() } ?: return null
        inLibrary = playlist?.let { tracks.mapTo(HashSet()) { it.id } }
        // Its name is the library's too: renamed there, or on another device, it is that here.
        return saved.copy(name = playlist?.name?.takeIf { it.isNotBlank() } ?: saved.name).withSongsOf(tracks)
    }

    /** A song put into the shown playlist from elsewhere shows on this page at once; during a change, when that is done. */
    @OptIn(ExperimentalCoroutinesApi::class)
    private suspend fun followPlaylist() = shown
        .flatMapLatest { id ->
            if (id == null) emptyFlow()
            else combine(music.getTracksByPlaylist(id).map { all -> all.map { it.id } }.distinctUntilChanged(), _state.map { it.changing }.distinctUntilChanged()) { ids, _ -> ids }
        }
        .catch { /* The library can't be followed: such a song comes in with the next change or save, as it did. */ }
        .collect { ids -> if (inLibrary?.containsAll(ids) == false) library.withLock { if (!_state.value.changing) takeIn() } }

    /**
     * Songs put into the shown playlist from elsewhere (Save to Playlist, another device) since this page last read or
     * saved it come into every version of it, at the end: a change starts with them, and neither a save, which writes the
     * playlist anew, nor an undo loses them. Called with [library] held.
     */
    private suspend fun takeIn() {
        val before = inLibrary ?: return
        val put = playlistId?.let { id -> attempt { music.getPlaylistWithTracks(id) } }?.tracks.orEmpty().filter { it.id !in before }
        if (put.isEmpty()) return
        inLibrary = before + put.map { it.id }
        // Put back by hand, a song taken out here may be in it again.
        removed = removed.filter { r -> put.none { MadeForYou.isSame(r, it) } }
        val picks = put.map { MadeForYou.byHand(it) }.distinctBy { it.key }
        _state.update { s ->
            s.copy(versions = s.versions.map { v -> v.copy(picks = v.picks + picks.filter { p -> v.picks.none { it.trackId == p.trackId || it.key == p.key } }) })
        }
    }

    // ── Whether Stash Bot is on ─────────────────────────────────────────────────────────────────

    /** From a playlist, by someone who has Stash Bot off and wants a change. */
    fun askToTurnOn() = _state.update { it.copy(stage = Stage.TurnOn, offerFrom = Stage.Result, message = null) }

    /** The yes to it: from here on Stash Bot may ask its server. */
    fun turnOn() {
        if (_state.value.turningOn) return
        _state.update { it.copy(turningOn = true) }
        viewModelScope.launch {
            bot.setEnabled(true)
            enter()
            _state.update { it.copy(turningOn = false) }
        }
    }

    /** Stash Bot turned off, or on again, elsewhere (Settings) while this page is open: the page goes along. */
    private suspend fun followSwitch() = bot.enabled.collect { on ->
        val s = _state.value
        if (!on && !s.off) {
            _state.update {
                // With no playlist yet the question takes the ask's place. A playlist, or one being made, stays.
                val asking = it.stage == Stage.Ask || (it.stage == Stage.Offer && it.offerFrom != Stage.Result)
                if (asking) it.copy(off = true, stage = Stage.TurnOn, offerFrom = null, claim = null, picking = false) else it.copy(off = true)
            }
        } else if (on && s.off && !s.turningOn && (s.stage == Stage.Result || s.stage == Stage.TurnOn)) {
            _state.update { it.copy(offerFrom = if (it.version != null) Stage.Result else null) }
            enter()
        }
    }

    /** Back from an offer, or from the question whether to turn Stash Bot on, that was opened from somewhere. */
    fun leaveOffer() = _state.update { it.copy(stage = it.offerFrom ?: it.stage, claim = null) }

    private fun show(saved: SavedPlaylist) {
        playlistId = saved.playlistId
        removed = emptyList()
        brief = Brief(saved.ask, lean = saved.lean, count = saved.count, balance = saved.balance)
        withoutCloud = saved.withoutCloud
        val picks = saved.picks.map { Pick(it.title, it.artist, it.why, it.isNew, it.trackId, it.art) }
        _state.update {
            it.copy(
                stage = Stage.Result, claim = null, message = null, versions = listOf(Version(saved.name, "", picks, null, saved.note, saved.free)), at = 0,
                saved = true, opened = true, count = saved.count, balance = Balance.entries.firstOrNull { b -> b.wire == saved.balance } ?: Balance.Blend,
            )
        }
    }

    fun setAsk(text: String) = _state.update { it.copy(ask = text.take(MAX_ASK)) }

    fun setDraft(text: String) = _state.update { it.copy(draft = text.take(MAX_CHANGE)) }

    fun dismissMessage() = _state.update { it.copy(message = null) }

    fun fewer() = _state.update { it.copy(count = (it.count - 1).coerceAtLeast(Brief.MIN_COUNT)) }

    fun more() = _state.update { it.copy(count = (it.count + 1).coerceAtMost(Brief.MAX_COUNT)) }

    fun setBalance(balance: Balance) = _state.update { it.copy(balance = balance) }

    // ── What to build it around ─────────────────────────────────────────────────────────────────

    fun openPicker() = _state.update { it.copy(picking = true, query = "") }

    fun closePicker() = _state.update { it.copy(picking = false, query = "") }

    fun setTab(tab: Int) = _state.update { it.copy(tab = tab, query = "") }

    fun setQuery(text: String) = _state.update { it.copy(query = text.take(80)) }

    /** Adds [source], or takes it out when it is already in. */
    fun toggle(source: Source) = _state.update { s ->
        if (s.around.any { it.key == source.key }) s.copy(around = s.around.filter { it.key != source.key })
        else if (s.around.size >= MAX_AROUND) s.copy(message = context.getString(R.string.madeforyou_max_around))
        else s.copy(around = s.around + source)
    }

    // ── Making and changing ─────────────────────────────────────────────────────────────────────

    /** Makes a playlist from what is on the ask screen. With [surprise], what was typed and picked is left out. */
    fun make(surprise: Boolean = false) {
        val s = _state.value
        val read = s.read ?: return
        if (!s.canMake || work?.isActive == true) return
        if (s.free && s.allowance?.let { it.left <= 0 } == true) {
            _state.update { it.copy(stage = Stage.Offer, offer = OfferWhy.Limit, offerFrom = Stage.Ask, picking = false, message = null) }
            return
        }
        removed = emptyList()
        playlistId = null
        inLibrary = null
        // What is read is known before anything is asked, so the screen starts by saying it.
        val reading = Feed.Note(context.getString(R.string.madeforyou_reading_stats, "%,d".format(read.liked), "%,d".format(read.plays)))
        val title = if (surprise || s.ask.isBlank()) context.getString(R.string.madeforyou_title) else s.ask.trim()
        _state.update {
            it.copy(
                stage = Stage.Building, making = Making(done = listOf(reading), title = title, count = s.count), versions = emptyList(), at = 0, saved = false, opened = false,
                picking = false, message = null,
            )
        }
        work = viewModelScope.launch {
            val around = if (surprise) emptyList() else s.around
            brief = Brief(
                ask = if (surprise) "" else s.ask.trim(),
                lean = around.filter { it.playlistId == null }.map { it.name },
                count = s.count, balance = s.balance.wire,
                around = around.mapNotNull { src -> src.playlistId?.let { id -> aroundList(src.name, id) } },
            )
            withoutCloud = true
            val used = savedPlaylists.recentSongs(withoutCloud = read.hasCloudSongs).map { WireSong(it.title, it.artist, fromLibrary = !it.isNew, trackId = it.trackId) }
            val answer = made.make(read.text, brief, used, savedPlaylists.recentNotes(withoutCloud = read.hasCloudSongs)) { event ->
                _state.update { it.copy(making = it.making.after(event, context.resources)) }
            }
            when (answer) {
                is Answer.Ok -> {
                    // The screen stays: its own pacing decides what is shown, and the playlist opens when the listener
                    // does (or by itself once everything is read). The playlist is saved from here on.
                    _state.update {
                        it.copy(versions = listOf(answer.value.copy(free = s.free)), at = 0, allowance = answer.value.allowance ?: it.allowance, making = it.making.finished(answer.value.picks.size))
                    }
                    keep()
                }
                else -> refused(answer, back = Stage.Ask)
            }
        }
    }

    /** From the making screen, once the playlist is whole: its page. */
    fun openPlaylist() = _state.update { if (it.stage == Stage.Building && it.making.ready && it.version != null) it.copy(stage = Stage.Result) else it }

    /** Some of a playlist's songs, for the request: enough to show what the playlist is. Cloud songs are not sent. */
    private suspend fun aroundList(name: String, id: Long): AroundList? {
        val tracks = attempt { music.getPlaylistWithTracks(id) }?.tracks.orEmpty()
        val songs = tracks.filter { !it.isCloudSong && ListeningSummary.clean(it.title) && ListeningSummary.clean(it.artist) }.shuffled().take(AROUND_SONGS)
            .map { WireSong(it.title, it.artist, fromLibrary = true, trackId = it.id) }
        return AroundList(name, songs).takeIf { songs.isNotEmpty() }
    }

    /**
     * Asks for [text] to be done to the shown version; later versions are dropped, as with an undo history. It is
     * made on the making screen, as a first playlist is: the thinking, and the playlist filling again.
     */
    fun change(text: String) {
        val s = _state.value
        val read = s.read ?: return
        val ask = text.trim()
        if (s.version == null || ask.isEmpty() || s.changing || work?.isActive == true) return
        _state.update { it.copy(changing = true, draft = "", message = null) }
        work = viewModelScope.launch {
            keeping?.join()
            library.withLock { takeIn() }
            val current = _state.value.version ?: return@launch _state.update { it.copy(changing = false) }
            val from = Feed.Note(context.getString(R.string.madeforyou_starting_from, songs(current.picks.size, context.resources), current.name))
            _state.update { it.copy(stage = Stage.Building, making = Making(done = listOf(from), title = ask, count = current.picks.size, change = true)) }
            when (val answer = made.change(read.text, brief, current, ask, removed) { event -> _state.update { it.copy(making = it.making.after(event, context.resources)) } }) {
                is Answer.Ok -> {
                    // The playlist keeps the name it was given first; a change to its songs is not a new playlist.
                    val v = answer.value.let {
                        val did = it.did.ifBlank { context.getString(R.string.madeforyou_did_done) }.replaceFirstChar(Char::lowercase)
                        it.copy(name = current.name, note = it.note.ifBlank { current.note }, free = s.free, did = context.getString(R.string.madeforyou_did_format, ask, did))
                    }
                    // As with a first playlist the screen stays, and the playlist opens when the listener does.
                    _state.update {
                        it.copy(
                            changing = false, versions = it.versions.take(it.at + 1) + v, at = it.at + 1, saved = false, allowance = v.allowance ?: it.allowance,
                            making = it.making.finished(v.picks.size),
                        )
                    }
                    keep()
                }
                else -> refused(answer, back = Stage.Result)
            }
        }
    }

    private fun refused(answer: Answer<*>, back: Stage) = _state.update {
        val base = it.copy(changing = false, stage = back)
        // What was asked for a playlist is offered or explained in front of that playlist, and back returns to it.
        val from = back.takeIf { b -> b == Stage.Result }
        when (answer) {
            // Turned off in Settings while this page was open.
            Answer.Off -> base.copy(off = true, stage = Stage.TurnOn, offerFrom = from)
            Answer.NotSupporter -> if (it.free) base.copy(stage = Stage.Offer, offer = OfferWhy.Gate, offerFrom = from)
            else base.copy(stage = Stage.Offer, message = context.getString(R.string.madeforyou_err_supporter_unconfirmed))
            is Answer.AllowanceUsed -> if (it.free && from != null) base.copy(allowance = answer.allowance ?: it.allowance, message = context.getString(R.string.madeforyou_err_weekly_changes_used, resetDay(answer.allowance ?: it.allowance, context.resources)))
            else if (it.free) base.copy(allowance = answer.allowance ?: it.allowance, stage = Stage.Offer, offer = OfferWhy.Limit, offerFrom = Stage.Ask)
            else base.copy(allowance = answer.allowance ?: it.allowance, message = context.getString(R.string.madeforyou_err_monthly_used, resetDay(answer.allowance ?: it.allowance, context.resources)))
            Answer.MonthFull -> base.copy(message = context.getString(R.string.madeforyou_err_month_full))
            Answer.SlowDown -> base.copy(message = context.getString(R.string.madeforyou_err_slow_down))
            Answer.Unreachable -> base.copy(message = context.getString(R.string.madeforyou_err_unreachable))
            else -> base.copy(message = context.getString(R.string.madeforyou_err_generic))
        }
    }

    /** Goes back one version (an undo of the last change). */
    fun undo() {
        val s = _state.value
        if (s.at <= 0 || s.changing) return
        _state.update { it.copy(at = it.at - 1, saved = false) }
        keep()
    }

    /** Takes [pick] out of the shown version. No request is made; the next change is told it is gone. */
    fun drop(pick: Pick) {
        removed = removed + pick
        _state.update { s ->
            val v = s.version ?: return@update s
            s.copy(versions = s.versions.toMutableList().also { it[s.at] = v.copy(picks = v.picks.filter { p -> p.key != pick.key }) }, saved = false)
        }
        keep()
    }

    fun play(from: Pick? = null, shuffled: Boolean = false) {
        val v = _state.value.version ?: return
        viewModelScope.launch {
            val tracks = attempt { made.tracks(v.picks) }?.let { if (shuffled) it.shuffled() else it } ?: return@launch
            if (tracks.isEmpty()) return@launch
            val start = from?.let { f -> tracks.indexOfFirst { it.title == f.title && it.artist == f.artist } }?.coerceAtLeast(0) ?: 0
            player.setQueue(tracks, start, playlistId?.takeIf { _state.value.saved }?.let { PlaybackSource.Playlist(it, v.name) } ?: PlaybackSource.Unknown)
        }
    }

    /**
     * Keeps the shown playlist in the library: a new playlist the first time, the same one after that. It is called
     * as soon as a playlist is made and after everything that changes it, so nothing made is lost by leaving the
     * screen; a save asked for while one is running is done right after it, with the playlist as it then is.
     */
    fun keep() {
        if (_state.value.version == null || deleting) return
        if (keeping?.isActive == true) {
            keepAgain = true
            return
        }
        _state.update { it.copy(saving = true) }
        keeping = viewModelScope.launch {
            do {
                keepAgain = false
                if (!save()) {
                    _state.update { it.copy(saving = false, message = context.getString(R.string.madeforyou_err_save)) }
                    return@launch
                }
            } while (keepAgain)
            _state.update { it.copy(saving = false, saved = true) }
        }
    }

    /** One save of the shown playlist, with what was put into it from elsewhere. False when it couldn't be saved. */
    private suspend fun save(): Boolean = library.withLock {
        takeIn()
        val v = _state.value.version ?: return@withLock true
        // Leaving the screen must not stop a save half way.
        withContext(NonCancellable) {
            val id = attempt { made.keep(v.name, v.picks, existing = playlistId) } ?: return@withContext false
            val tracks = attempt { music.getPlaylistWithTracks(id) }?.tracks
            inLibrary = tracks?.mapTo(HashSet()) { it.id }
            playlistId = id
            savedPlaylists.put(
                SavedPlaylist(
                    playlistId = id, name = v.name, note = v.note, free = v.free, withoutCloud = withoutCloud, ask = brief.ask, lean = brief.lean, count = brief.count, balance = brief.balance,
                    picks = v.picks.map { SavedPick(it.title, it.artist, it.why, it.isNew, it.trackId, it.art) },
                ).withSongsOf(tracks.orEmpty()),
            )
            true
        }
    }

    private var keeping: Job? = null
    private var keepAgain = false

    // ── Deleting it ─────────────────────────────────────────────────────────────────────────────

    /** The shown playlist is being deleted, or is gone: nothing saves it again. */
    private var deleting = false

    /** Asks before the shown playlist is deleted, once it is known what the delete reaches. */
    fun askDelete() {
        val name = _state.value.version?.name ?: return
        viewModelScope.launch {
            attempt { deletes?.prepare() }
            val everywhere = playlistId?.let { deletes?.goesEverywhere(it) } ?: false
            _state.update { it.copy(deleteAsked = DeleteAsked(name, everywhere)) }
        }
    }

    fun closeDelete() = _state.update { it.copy(deleteAsked = null) }

    /** Deletes the shown playlist (its songs stay): a page opened for it closes, and one that made it goes back to the ask. */
    fun delete() {
        val name = _state.value.version?.name ?: return
        _state.update { it.copy(deleteAsked = null) }
        if (deleting) return
        deleting = true
        viewModelScope.launch {
            // A save under way would put it back.
            keeping?.join()
            if (playlistId?.let { id -> attempt { deletes?.delete(id) } } != true) {
                deleting = false
                _state.update { it.copy(message = context.getString(R.string.madeforyou_err_delete)) }
                return@launch
            }
            playlistId = null
            inLibrary = null
            removed = emptyList()
            _state.update {
                if (it.opened) it.copy(gone = true)
                else it.copy(stage = Stage.Ask, versions = emptyList(), at = 0, saved = false, message = context.getString(R.string.madeforyou_deleted, name))
            }
            deleting = _state.value.gone
        }
    }

    // ── A song's menu ───────────────────────────────────────────────────────────────────────────

    /** The listener's playlists, for Save to Playlist. */
    val pickable: Flow<List<Playlist>> by lazy { music.getPickablePlaylists() }

    fun openMenu(pick: Pick) {
        viewModelScope.launch {
            val track = attempt { made.tracks(listOf(pick)) }?.firstOrNull() ?: return@launch
            _state.update { it.copy(menu = SongMenu(pick, track)) }
        }
    }

    fun closeMenu() = _state.update { it.copy(menu = null) }

    fun playNext(track: Track) {
        viewModelScope.launch { player.addNext(track) }
    }

    fun addToQueue(track: Track) {
        viewModelScope.launch { player.addToQueue(track) }
    }

    fun startRadio(track: Track) {
        viewModelScope.launch { radioStarter?.fromSong(track)?.let { m -> _state.update { it.copy(message = m) } } }
    }

    fun saveTo(track: Track, playlistId: Long) {
        viewModelScope.launch { music.addTrackToPlaylist(track.id, playlistId) }
    }

    fun saveToNew(track: Track, name: String) {
        viewModelScope.launch { music.addTrackToPlaylist(track.id, music.createPlaylist(name)) }
    }

    /** Back from the playlist or the making screen. A change that is stopped, or left once made, goes back to its playlist. */
    fun backToAsk() {
        work?.cancel()
        _state.update {
            if (it.stage == Stage.Building && it.making.change && it.version != null) it.copy(stage = Stage.Result, changing = false)
            else it.copy(stage = Stage.Ask, changing = false)
        }
    }

    // ── The supporter claim, for someone who already supports Stash ─────────────────────────────

    fun openClaim() = _state.update { it.copy(claim = Claim(), message = null) }

    /** From the first screen: a supporter whose phone doesn't know it yet goes straight to the email box, and Back returns here. */
    fun signInAsSupporter() = _state.update {
        it.copy(stage = Stage.Offer, offer = OfferWhy.Gate, offerFrom = Stage.Ask, claim = Claim(direct = true), picking = false, message = null)
    }

    fun closeClaim() = _state.update { it.copy(claim = null) }

    fun setEmail(text: String) = _state.update { it.copy(claim = it.claim?.copy(email = text.take(254), note = null)) }

    fun setCode(text: String) = _state.update { it.copy(claim = it.claim?.copy(code = text.filter(Char::isDigit).take(SupporterRepository.CODE_LENGTH), note = null)) }

    fun sendCode() = claimStep { c ->
        when (val r = supporter.claimStart(c.email)) {
            ClaimResult.CodeSent -> c.copy(sent = true, note = context.getString(R.string.madeforyou_claim_code_sent))
            else -> c.copy(note = words(r))
        }
    }

    fun verifyCode() = claimStep { c ->
        when (val r = supporter.claimVerify(c.email, c.code)) {
            ClaimResult.Unlocked -> { enter(); null }
            else -> c.copy(note = words(r))
        }
    }

    private fun claimStep(step: suspend (Claim) -> Claim?) {
        val c = _state.value.claim ?: return
        if (c.busy) return
        _state.update { it.copy(claim = c.copy(busy = true, note = null)) }
        viewModelScope.launch {
            val next = step(c)
            _state.update { if (next == null) it else it.copy(claim = next.copy(busy = false)) }
        }
    }

    private fun words(r: ClaimResult): String = when (r) {
        ClaimResult.BadEmail -> context.getString(R.string.madeforyou_claim_bad_email)
        ClaimResult.BadCode -> context.getString(R.string.madeforyou_claim_bad_code)
        is ClaimResult.RateLimited -> context.getString(R.string.madeforyou_claim_rate_limited)
        ClaimResult.NotConfigured, ClaimResult.Unreachable -> context.getString(R.string.madeforyou_claim_unreachable)
        ClaimResult.CodeSent, ClaimResult.Unlocked -> ""
    }

    private suspend fun <T> attempt(block: suspend () -> T): T? = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        null
    }

    companion object {
        private const val MAX_ASK = 600
        private const val MAX_CHANGE = 400
        private const val MAX_AROUND = 8

        /** Songs of a playlist sent with a request (the Worker takes 60). */
        private const val AROUND_SONGS = 50
        private const val DOWNLOADS_MIX = "stash_downloads_mix"

        internal fun songs(n: Int, resources: Resources): String =
            resources.getQuantityString(R.plurals.library_songs_count, n, n)

        internal fun day(epochSec: Long): String =
            DateTimeFormatter.ofPattern("MMMM d", Locale.getDefault()).format(Instant.ofEpochSecond(epochSec).atZone(ZoneId.systemDefault()))

        internal fun resetDay(a: Allowance?, resources: Resources): String =
            a?.resetsAt?.takeIf { it > 0 }?.let { DateTimeFormatter.ofPattern("MMMM d", Locale.getDefault()).format(Instant.ofEpochSecond(it).atZone(ZoneOffset.UTC)) }
                ?: resources.getString(R.string.madeforyou_reset_first)
    }
}
