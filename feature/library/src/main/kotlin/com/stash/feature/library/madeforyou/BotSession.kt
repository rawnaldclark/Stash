package com.stash.feature.library.madeforyou

import android.content.Context
import android.content.res.Resources
import com.stash.core.data.db.dao.ArtistImageDao
import com.stash.core.data.madeforyou.Allowance
import com.stash.core.data.madeforyou.Answer
import com.stash.core.data.madeforyou.AroundList
import com.stash.core.data.madeforyou.BotNow
import com.stash.core.data.madeforyou.Brief
import com.stash.core.data.madeforyou.ListeningSummary
import com.stash.core.data.madeforyou.Live
import com.stash.core.data.madeforyou.MadeForYou
import com.stash.core.data.madeforyou.MadePlaylistDeletes
import com.stash.core.data.madeforyou.Openings
import com.stash.core.data.madeforyou.Pick
import com.stash.core.data.madeforyou.SavedPick
import com.stash.core.data.madeforyou.SavedPlaylist
import com.stash.core.data.madeforyou.SavedPlaylists
import com.stash.core.data.madeforyou.SwapSongs
import com.stash.core.data.madeforyou.Version
import com.stash.core.data.madeforyou.WireSong
import com.stash.core.data.madeforyou.withSongsOf
import com.stash.core.data.mix.MixRecipeForm
import com.stash.core.data.prefs.StashBotPreference
import com.stash.core.data.recs.ArtistKey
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
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancel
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

/** What the rest of the app hears of a session's work. Only [BotMaking] listens; a session alone (a test's) works without. */
interface BotWatch {
    /** What another session is making right now, or null: one at a time. */
    fun busy(session: BotSession): BotNow?
    fun started(session: BotSession, what: BotNow)
    fun moved(session: BotSession, what: BotNow)

    /** Nothing is being made any more: done, stopped, or refused. */
    fun ended(session: BotSession)

    /** It is whole and saved. */
    fun done(session: BotSession, name: String, songs: Int, change: Boolean, playlistId: Long)
    fun failed(session: BotSession, why: String, playlistId: Long)
}

/**
 * One go at Stash Bot, from the ask to the playlist and its changes. Its page shows it ([state]) and speaks to it; the work runs in
 * its own [scope], so it goes on when the page is left ([BotMaking] keeps it then).
 */
class BotSession(
    /** The app: only its words are read from it. */
    private val context: Context,
    private val made: MadeForYou,
    private val summary: ListeningSummary,
    private val supporter: SupporterRepository,
    private val artistImages: ArtistImageDao,
    private val music: MusicRepository,
    private val savedPlaylists: SavedPlaylists,
    private val player: PlayerRepository,
    private val bot: StashBotPreference,
    private val scope: CoroutineScope,
    /** A saved playlist to open, from Home. */
    private val opening: Long? = null,
    /** What is on the line already, from New mix. */
    ask: String = "",
    private val deletes: MadePlaylistDeletes? = null,
    private val radioStarter: RadioStarter? = null,
    private val openings: Openings? = null,
    private val swaps: SwapSongs? = null,
    private val watch: BotWatch? = null,
) : BotActions {
    private val _state = MutableStateFlow(MadeForYouUiState(ask = ask.take(MAX_ASK)))
    val state: StateFlow<MadeForYouUiState> = _state.asStateFlow()

    /** Every song taken out by hand since the playlist was made: none of them comes back in a change. */
    private var removed: List<Pick> = emptyList()

    /** Songs ready to be swapped in, looked up when the playlist was made. */
    private var spares: List<Pick> = emptyList()
    private var work: Job? = null

    /** The story on the making screen, kept here so that coming back to it doesn't tell it from the start. */
    internal var pacer: Pacer? = null

    // ── Left alone, and come back to ────────────────────────────────────────────────────────────

    /** The page is in front of the listener. */
    var visible: Boolean = false

    /** When it finished or failed with nobody looking; null when there is nothing they haven't seen. */
    internal var unseenSince: Long? = null

    /** Why it failed with nobody looking: said again when they come back, since a message on the page goes by itself. */
    internal var unseenWhy: String? = null

    /** The answer is in and being saved; until that is told, the session is still at work. */
    private var finishing = false

    /** A playlist is being made or changed right now. */
    val working: Boolean get() = finishing || (_state.value.stage == Stage.Building && !_state.value.making.ready)

    /** The library's playlist that is shown, once there is one. */
    internal val playlist: Long? get() = playlistId

    /** Its page is opened again: a playlist finished meanwhile is shown as itself, and [ask] waits on the line. */
    fun returned(ask: String) {
        openPlaylist()
        unseenWhy?.let { why -> _state.update { it.copy(message = why) } }
        unseenWhy = null
        if (ask.isNotBlank() && working) {
            _state.update { it.copy(ask = ask.take(MAX_ASK), message = context.getString(R.string.madeforyou_still_on_this)) }
        }
    }

    /** Nobody comes back to it: it ends once a save under way is done. */
    fun close() {
        scope.launch {
            keeping?.join()
            scope.cancel()
        }
    }

    /** Whether something may start now; says why not. */
    private fun free(): Boolean {
        val other = watch?.busy(this) ?: return true
        _state.update { it.copy(message = context.getString(if (other.change) R.string.madeforyou_still_changing else R.string.madeforyou_still_making, other.title)) }
        return false
    }

    /** What is being made, for the places outside this page. */
    private fun now(): BotNow = _state.value.let { s ->
        val m = s.making
        BotNow(
            title = if (m.change) s.version?.name ?: m.title else m.title, change = m.change, got = m.landed.size, of = m.count.coerceAtLeast(m.landed.size),
            covers = m.landed.mapNotNull { it.art },
        )
    }

    private fun heard(event: Live) {
        _state.update { it.copy(making = it.making.after(event, context.resources)) }
        if (event is Live.Landed) watch?.moved(this, now())
    }

    /** The answer is on the page and being saved: says so to someone who left, and gets songs ready to swap in. */
    private fun finish(change: Boolean) = scope.launch {
        keeping?.join()
        finishing = false
        watch?.ended(this@BotSession)
        val v = _state.value.version ?: return@launch
        watch?.done(this@BotSession, v.name, v.picks.size, change, playlistId ?: 0)
        if (v.picks.any { it.isNew } && spares.size < FEW_SPARES) {
            findSpares(v)
            saveExtras()
        }
    }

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
        scope.launch {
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
        scope.launch { attempt { openings?.read { kind, genre, since -> openingWords(kind, genre, since, context.resources) } }?.let { all -> _state.update { it.copy(openings = all) } } }
        scope.launch { followPlaylist() }
        scope.launch { followName() }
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

    /** The shown playlist goes by the library's name for it: renamed there, or on another device, it is that on an open page at once. */
    @OptIn(ExperimentalCoroutinesApi::class)
    private suspend fun followName() = shown
        .flatMapLatest { id -> if (id == null) emptyFlow() else music.getAllPlaylists().map { all -> all.firstOrNull { it.id == id }?.name.orEmpty() }.distinctUntilChanged() }
        .catch { /* The library can't be followed: the name is right the next time the page opens. */ }
        .collect { name -> if (name.isNotBlank()) _state.update { s -> if (s.versions.all { it.name == name }) s else s.copy(versions = s.versions.map { it.copy(name = name) }) } }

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
    override fun askToTurnOn() = _state.update { it.copy(stage = Stage.TurnOn, offerFrom = Stage.Result, message = null) }

    /** The yes to it: from here on Stash Bot may ask its server. */
    override fun turnOn() {
        if (_state.value.turningOn) return
        _state.update { it.copy(turningOn = true) }
        scope.launch {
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
    override fun leaveOffer() = _state.update { it.copy(stage = it.offerFrom ?: it.stage, claim = null) }

    private fun show(saved: SavedPlaylist) {
        playlistId = saved.playlistId
        removed = emptyList()
        spares = saved.spares.map { Pick(it.title, it.artist, it.why, it.isNew, it.trackId, it.art) }
        brief = Brief(saved.ask, lean = saved.lean, avoid = saved.avoid, count = saved.count, balance = saved.balance)
        withoutCloud = saved.withoutCloud
        val picks = saved.picks.map { Pick(it.title, it.artist, it.why, it.isNew, it.trackId, it.art) }
        _state.update {
            it.copy(
                stage = Stage.Result, claim = null, message = null, versions = listOf(Version(saved.name, "", picks, null, saved.note, saved.free)), at = 0,
                saved = true, opened = true, count = saved.count, balance = Balance.entries.firstOrNull { b -> b.wire == saved.balance } ?: Balance.Blend,
            )
        }
    }

    override fun setAsk(text: String) = _state.update { it.copy(ask = text.take(MAX_ASK)) }

    override fun setDraft(text: String) = _state.update { it.copy(draft = text.take(MAX_CHANGE)) }

    override fun dismissMessage() = _state.update { it.copy(message = null) }

    override fun fewer() = _state.update { it.copy(count = ((it.count - 1) / STEP * STEP).coerceAtLeast(Brief.MIN_COUNT)) }

    override fun more() = _state.update { it.copy(count = (it.count / STEP * STEP + STEP).coerceAtMost(Brief.MAX_COUNT)) }

    override fun setBalance(balance: Balance) = _state.update { it.copy(balance = balance) }

    /** Leaves [artist] out of the playlist, or lets them back in. */
    override fun toggleLeaveOut(artist: String) = _state.update { s ->
        val key = ArtistKey.of(artist)
        val without = s.leaveOut.filterNot { ArtistKey.of(it) == key }
        when {
            without.size < s.leaveOut.size -> s.copy(leaveOut = without)
            s.leaveOut.size >= MixRecipeForm.MAX_LEAVE_OUT -> s
            else -> s.copy(leaveOut = s.leaveOut + artist.trim())
        }
    }

    // ── What to build it around ─────────────────────────────────────────────────────────────────

    override fun openPicker() = _state.update { it.copy(picking = true, query = "") }

    override fun closePicker() = _state.update { it.copy(picking = false, query = "") }

    override fun setTab(tab: Int) = _state.update { it.copy(tab = tab, query = "") }

    override fun setQuery(text: String) = _state.update { it.copy(query = text.take(80)) }

    /** Adds [source], or takes it out when it is already in. */
    override fun toggle(source: Source) = _state.update { s ->
        if (s.around.any { it.key == source.key }) s.copy(around = s.around.filter { it.key != source.key })
        else if (s.around.size >= MAX_AROUND) s.copy(message = context.getString(R.string.madeforyou_max_around))
        else s.copy(around = s.around + source)
    }

    // ── Making and changing ─────────────────────────────────────────────────────────────────────

    /** Makes a playlist from what is on the ask screen. With [surprise], what was typed and picked is left out. */
    override fun make(surprise: Boolean) {
        val s = _state.value
        val read = s.read ?: return
        if (!s.canMake || work?.isActive == true) return
        if (s.free && s.allowance?.let { it.left <= 0 } == true) {
            _state.update { it.copy(stage = Stage.Offer, offer = OfferWhy.Limit, offerFrom = Stage.Ask, picking = false, message = null) }
            return
        }
        if (!free()) return
        removed = emptyList()
        spares = emptyList()
        pacer = null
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
        watch?.started(this, now())
        work = scope.launch {
            val around = if (surprise) emptyList() else s.around
            // One of the openings, asked for in its own words: the songs it is about go along.
            val opened = s.openings.firstOrNull { !surprise && it.words == s.ask.trim() }?.let { AroundList(it.words, it.songs) }
            brief = Brief(
                ask = if (surprise) "" else s.ask.trim(),
                lean = around.filter { it.playlistId == null }.map { it.name },
                avoid = s.leaveOut,
                count = s.count, balance = s.balance.wire,
                around = listOfNotNull(opened) + around.mapNotNull { src -> src.playlistId?.let { id -> aroundList(src.name, id) } },
            )
            withoutCloud = true
            val used = savedPlaylists.recentSongs(withoutCloud = read.hasCloudSongs).map { WireSong(it.title, it.artist, fromLibrary = !it.isNew, trackId = it.trackId) }
            val answer = made.make(read.text, brief, used, savedPlaylists.recentNotes(withoutCloud = read.hasCloudSongs), ::heard)
            when (answer) {
                is Answer.Ok -> {
                    finishing = true
                    // The screen stays: its own pacing decides what is shown, and the playlist opens when the listener
                    // does (or by itself once everything is read). The playlist is saved from here on.
                    _state.update {
                        it.copy(versions = listOf(answer.value.copy(free = s.free)), at = 0, allowance = answer.value.allowance ?: it.allowance, making = it.making.finished(answer.value.picks.size))
                    }
                    keep()
                    finish(change = false)
                }
                else -> refused(answer, back = Stage.Ask)
            }
        }
    }

    /** From the making screen, once the playlist is whole: its page. */
    override fun openPlaylist() = _state.update { if (it.stage == Stage.Building && it.making.ready && it.version != null) it.copy(stage = Stage.Result) else it }

    /** Some of a playlist's songs, for the request: enough to show what the playlist is. Cloud songs are not sent. */
    private suspend fun aroundList(name: String, id: Long): AroundList? {
        val tracks = attempt { music.getPlaylistWithTracks(id) }?.tracks.orEmpty()
        val songs = tracks.filter { !it.isCloudSong && ListeningSummary.clean(it.title) && ListeningSummary.clean(it.artist) }.shuffled().take(AROUND_SONGS)
            .map { WireSong(it.title, it.artist, fromLibrary = true, trackId = it.id) }
        return AroundList(name, songs).takeIf { songs.isNotEmpty() }
    }

    /** The change being made, in the words typed for it; empty when it is one of the chips. */
    private var typedAsk = ""

    /** The state with those words back on the line, unless something else was typed there since. */
    private fun MadeForYouUiState.wordsBack() = if (draft.isBlank() && typedAsk.isNotEmpty()) copy(draft = typedAsk) else this

    /**
     * Asks for [text] to be done to the shown version; later versions are dropped, as with an undo history. It is
     * made on the making screen, as a first playlist is: the thinking, and the playlist filling again.
     */
    override fun change(text: String) {
        val s = _state.value
        val read = s.read ?: return
        val ask = text.trim()
        if (s.version == null || ask.isEmpty() || s.changing || work?.isActive == true || !free()) return
        pacer = null
        // One typed on the line leaves it, and is back there if it can't be made; one of the four chips leaves the line as it is.
        typedAsk = ask.takeIf { s.draft.trim() == ask }.orEmpty()
        _state.update { it.copy(changing = true, draft = if (typedAsk.isEmpty()) it.draft else "", message = null) }
        work = scope.launch {
            keeping?.join()
            library.withLock { takeIn() }
            val current = _state.value.version ?: return@launch _state.update { it.copy(changing = false) }
            val from = Feed.Note(context.getString(R.string.madeforyou_starting_from, songs(current.picks.size, context.resources), current.name))
            _state.update { it.copy(stage = Stage.Building, making = Making(done = listOf(from), title = ask, count = current.picks.size, change = true)) }
            watch?.started(this@BotSession, now())
            when (val answer = made.change(read.text, brief, current, ask, removed, ::heard)) {
                is Answer.Ok -> {
                    finishing = true
                    val before = current.picks.mapTo(HashSet()) { it.key }
                    // The playlist keeps the name it was given first; a change to its songs is not a new playlist.
                    val v = answer.value.let {
                        it.copy(marks = it.picks.map { p -> p.key }.filterTo(HashSet()) { k -> k !in before }, name = _state.value.version?.name ?: current.name, note = it.note.ifBlank { current.note }, free = s.free, did = context.getString(R.string.madeforyou_did_format, ask, it.did.ifBlank { context.getString(R.string.madeforyou_did_done) }.replaceFirstChar(Char::lowercase)))
                    }
                    // As with a first playlist the screen stays, and the playlist opens when the listener does.
                    _state.update {
                        it.copy(
                            changing = false, versions = it.versions.take(it.at + 1) + v, at = it.at + 1, saved = false, allowance = v.allowance ?: it.allowance,
                            making = it.making.finished(v.picks.size),
                        )
                    }
                    keep()
                    finish(change = true)
                }
                else -> refused(answer, back = Stage.Result)
            }
        }
    }

    private fun refused(answer: Answer<*>, back: Stage) {
        explain(answer, back)
        watch?.ended(this)
        watch?.failed(this, _state.value.message ?: context.getString(R.string.madeforyou_failed_open), if (back == Stage.Result) playlistId ?: 0 else 0)
    }

    private fun explain(answer: Answer<*>, back: Stage) = _state.update {
        val base = it.copy(changing = false, stage = back).let { s -> if (back == Stage.Result) s.wordsBack() else s }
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
    override fun undo() {
        val s = _state.value
        if (s.at <= 0 || s.changing) return
        _state.update { it.copy(at = it.at - 1, saved = false) }
        // What that version has is wanted again: a song swapped out since may come back in a change.
        val back = _state.value.version?.picks.orEmpty().mapTo(HashSet()) { it.key }
        removed = removed.filter { it.key !in back }
        keep()
    }

    /** Takes [pick] out of the shown version. No request is made; the next change is told it is gone. */
    override fun drop(pick: Pick, stay: Boolean) {
        removed = removed + pick
        _state.update { s ->
            val v = s.version ?: return@update s
            // Without its row TalkBack has nowhere to stand and starts again at the top. The last song leaves it to the one before.
            val at = v.picks.indexOfFirst { it.key == pick.key }
            val heir = if (stay && at >= 0) v.picks.getOrNull(at + 1) ?: v.picks.getOrNull(at - 1) else null
            s.copy(
                versions = s.versions.toMutableList().also { it[s.at] = v.copy(picks = v.picks.filter { p -> p.key != pick.key }) }, saved = false,
                rows = if (heir == null) s.rows else s.rows + (heir.key to (s.rows[pick.key] ?: pick.key)), movedUp = heir?.key,
            )
        }
        keep()
    }

    /**
     * Another song in the place of [pick]: for a new one, one of the songs looked up when the playlist was made; for one of the
     * listener's own, another of theirs. Stash Bot isn't asked, so it costs nothing. The swap can be undone as a change can.
     */
    override fun swap(pick: Pick) {
        val s = _state.value
        if (s.version == null || s.swapping != null || s.changing) return
        _state.update { it.copy(swapping = pick.key) }
        scope.launch {
            val v = _state.value.version ?: return@launch _state.update { it.copy(swapping = null) }
            val next = if (pick.isNew) spare(v) ?: findSpares(v).let { spare(v) } ?: ownFor(pick, v) else ownFor(pick, v) ?: spare(v)
            val at = _state.value.version?.picks?.indexOfFirst { it.key == pick.key } ?: -1
            if (next == null || at < 0 || _state.value.version !== v) {
                _state.update { it.copy(swapping = null, message = if (next == null) context.getString(R.string.madeforyou_swap_none) else it.message) }
                return@launch
            }
            spares = spares.filter { it.key != next.key }
            removed = removed + pick
            _state.update { st ->
                val swapped = v.copy(picks = v.picks.toMutableList().also { it[at] = next }, did = context.getString(R.string.madeforyou_swapped, next.title, pick.title), marks = setOf(next.key))
                st.copy(swapping = null, versions = st.versions.take(st.at + 1) + swapped, at = st.at + 1, saved = false, rows = st.rows + (next.key to (st.rows[pick.key] ?: pick.key)))
            }
            keep()
        }
    }

    /** The next looked-up song that may still go into [v]. */
    private fun spare(v: Version): Pick? {
        val not = (v.picks + removed).mapTo(HashSet()) { it.key }
        return spares.firstOrNull { it.key !in not }
    }

    private suspend fun ownFor(pick: Pick, v: Version): Pick? = attempt { swaps?.own(pick, v.picks, removed, brief.avoid) }

    private suspend fun findSpares(v: Version) {
        spares = spares + attempt { made.spares(v, removed + spares, brief.avoid) }.orEmpty()
    }

    override fun play(from: Pick?, shuffled: Boolean) {
        val v = _state.value.version ?: return
        scope.launch {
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
    override fun keep() {
        if (_state.value.version == null || deleting) return
        if (keeping?.isActive == true) {
            keepAgain = true
            return
        }
        _state.update { it.copy(saving = true) }
        keeping = scope.launch {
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
            savedPlaylists.put(extras(id, v).withSongsOf(tracks.orEmpty()))
            true
        }
    }

    /** What is kept of the playlist beside the library's own rows. */
    private fun extras(id: Long, v: Version) = SavedPlaylist(
        playlistId = id, name = v.name, note = v.note, free = v.free, withoutCloud = withoutCloud, ask = brief.ask, lean = brief.lean, avoid = brief.avoid, count = brief.count,
        balance = brief.balance, picks = v.picks.map(::kept), spares = spares.map(::kept),
    )

    private fun kept(p: Pick) = SavedPick(p.title, p.artist, p.why, p.isNew, p.trackId, p.art)

    /** Saves [extras] alone, when only they changed. A save that is waiting writes them anyway. */
    private suspend fun saveExtras() = library.withLock {
        val id = playlistId ?: return@withLock
        val v = _state.value.version ?: return@withLock
        if (_state.value.saved && !deleting) savedPlaylists.put(extras(id, v).withSongsOf(attempt { music.getPlaylistWithTracks(id) }?.tracks.orEmpty()))
    }

    private var keeping: Job? = null
    private var keepAgain = false

    // ── Deleting it ─────────────────────────────────────────────────────────────────────────────

    /** The shown playlist is being deleted, or is gone: nothing saves it again. */
    private var deleting = false

    /** Asks before the shown playlist is deleted, once it is known what the delete reaches. */
    override fun askDelete() {
        val name = _state.value.version?.name ?: return
        scope.launch {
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
        scope.launch {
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

    override fun openMenu(pick: Pick) {
        scope.launch {
            val track = attempt { made.tracks(listOf(pick)) }?.firstOrNull() ?: return@launch
            _state.update { it.copy(menu = SongMenu(pick, track)) }
        }
    }

    fun closeMenu() = _state.update { it.copy(menu = null) }

    fun playNext(track: Track) {
        scope.launch { player.addNext(track) }
    }

    fun addToQueue(track: Track) {
        scope.launch { player.addToQueue(track) }
    }

    fun startRadio(track: Track) {
        scope.launch { radioStarter?.fromSong(track)?.let { m -> _state.update { it.copy(message = m) } } }
    }

    fun saveTo(track: Track, playlistId: Long) {
        scope.launch { music.addTrackToPlaylist(track.id, playlistId) }
    }

    fun saveToNew(track: Track, name: String) {
        scope.launch { music.addTrackToPlaylist(track.id, music.createPlaylist(name)) }
    }

    /** Back from the playlist, or Stop on the making screen. A change that is stopped, or left once made, goes back to its playlist. */
    override fun backToAsk() {
        if (work?.isActive == true) {
            work?.cancel()
            watch?.ended(this)
        }
        _state.update {
            if (it.stage == Stage.Building && it.making.change && it.version != null) it.copy(stage = Stage.Result, changing = false).wordsBack()
            else it.copy(stage = Stage.Ask, changing = false)
        }
    }

    // ── The supporter claim, for someone who already supports Stash ─────────────────────────────

    override fun openClaim() = _state.update { it.copy(claim = Claim(), message = null) }

    /** From the first screen: a supporter whose phone doesn't know it yet goes straight to the email box, and Back returns here. */
    override fun signInAsSupporter() = _state.update {
        it.copy(stage = Stage.Offer, offer = OfferWhy.Gate, offerFrom = Stage.Ask, claim = Claim(direct = true), picking = false, message = null)
    }

    override fun closeClaim() = _state.update { it.copy(claim = null) }

    override fun setEmail(text: String) = _state.update { it.copy(claim = it.claim?.copy(email = text.take(254), note = null)) }

    override fun setCode(text: String) = _state.update { it.copy(claim = it.claim?.copy(code = text.filter(Char::isDigit).take(SupporterRepository.CODE_LENGTH), note = null)) }

    override fun sendCode() = claimStep { c ->
        when (val r = supporter.claimStart(c.email)) {
            ClaimResult.CodeSent -> c.copy(sent = true, note = context.getString(R.string.madeforyou_claim_code_sent))
            else -> c.copy(note = words(r))
        }
    }

    override fun verifyCode() = claimStep { c ->
        when (val r = supporter.claimVerify(c.email, c.code)) {
            ClaimResult.Unlocked -> { enter(); null }
            else -> c.copy(note = words(r))
        }
    }

    private fun claimStep(step: suspend (Claim) -> Claim?) {
        val c = _state.value.claim ?: return
        if (c.busy) return
        _state.update { it.copy(claim = c.copy(busy = true, note = null)) }
        scope.launch {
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

        /** The playlist's length goes by fives, as New mix's does. */
        private const val STEP = 5

        /** With fewer songs than this to swap in, more are looked up. */
        private const val FEW_SPARES = 4

        /** Songs of a playlist sent with a request (the Worker takes 60). */
        private const val AROUND_SONGS = 50
        private const val DOWNLOADS_MIX = "stash_downloads_mix"

        internal fun songs(n: Int, resources: Resources): String = resources.getQuantityString(R.plurals.madeforyou_songs_count, n, n)

        internal fun day(epochSec: Long): String =
            DateTimeFormatter.ofPattern("MMMM d", Locale.getDefault()).format(Instant.ofEpochSecond(epochSec).atZone(ZoneId.systemDefault()))

        internal fun resetDay(a: Allowance?, resources: Resources): String =
            a?.resetsAt?.takeIf { it > 0 }?.let { DateTimeFormatter.ofPattern("MMMM d", Locale.getDefault()).format(Instant.ofEpochSecond(it).atZone(ZoneOffset.UTC)) }
                ?: resources.getString(R.string.madeforyou_reset_first)
    }
}
