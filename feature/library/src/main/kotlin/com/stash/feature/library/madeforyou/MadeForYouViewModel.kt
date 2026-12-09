package com.stash.feature.library.madeforyou

import android.content.Context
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
import com.stash.core.data.madeforyou.Pick
import com.stash.core.data.madeforyou.SavedPick
import com.stash.core.data.madeforyou.SavedPlaylist
import com.stash.core.data.madeforyou.SavedPlaylists
import com.stash.core.data.madeforyou.Version
import com.stash.core.data.madeforyou.WireSong
import com.stash.core.data.repository.MusicRepository
import com.stash.core.data.supporter.ClaimResult
import com.stash.core.data.supporter.SupporterRepository
import com.stash.core.media.PlayerRepository
import com.stash.core.model.PlaybackSource
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** Which part of the screen is showing. */
enum class Stage { Loading, Offer, First, Ask, Building, Result }

/** Whose songs the playlist is made of: the listener's own, both, or only ones new to them. */
enum class Balance(val label: String, val wire: String) { Mine("Mine", "mine"), Blend("Blend", "blend"), New("New", "new") }

/** Something to build the playlist around: an artist, or one of the listener's playlists ([playlistId] set). */
data class Source(val name: String, val image: String?, val sub: String = "", val playlistId: Long? = null) {
    val key: String get() = (if (playlistId != null) "p:$playlistId" else "a:") + name.lowercase()
}

/** Where the supporter claim is: asking for the email, or for the emailed code. */
data class Claim(val email: String = "", val code: String = "", val sent: Boolean = false, val busy: Boolean = false, val note: String? = null)

/**
 * The making screen as it stands: what has been thought so far (one thought to a line or a sentence), and the songs
 * chosen so far, in order. Songs arrive faster than they can be looked at, so [shown] of them are on the pile and
 * the rest wait their turn.
 */
data class Making(
    val thinking: String = "",
    val landed: List<Pick> = emptyList(),
    val shown: Int = 0,
    val refilling: Boolean = false,
    val count: Int = Brief.DEFAULT_COUNT,
) {
    /** The songs on the pile. */
    val pile: List<Pick> get() = landed.take(shown)

    /** The next few to drop, so their covers can be loaded before they do. */
    val next: List<Pick> get() = landed.drop(shown).take(3)

    fun after(event: Live): Making = when (event) {
        is Live.Thought -> copy(thinking = (thinking + event.text).takeLast(MAX_THINKING))
        is Live.Landed -> copy(landed = landed + event.pick, thinking = if (event.aside.isBlank()) thinking else say(event.aside))
        is Live.Looking -> copy(thinking = say(looking(event.artists)))
        Live.Refill -> copy(refilling = true, thinking = say("A few of those didn't hold up. Finding others."))
    }

    private fun looking(artists: List<String>): String {
        val named = artists.take(3).joinToString(", ")
        return if (artists.size > 3) "Looking up songs by $named and ${artists.size - 3} more." else "Looking up songs by $named."
    }

    private fun say(line: String) = (thinking.trimEnd() + "\n" + line.trim() + "\n").takeLast(MAX_THINKING)

    private companion object {
        const val MAX_THINKING = 6_000
    }
}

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
    savedState: SavedStateHandle,
    @ApplicationContext context: Context,
) : ViewModel() {

    private val prefs = context.getSharedPreferences("made_for_you", Context.MODE_PRIVATE)
    private val _state = MutableStateFlow(MadeForYouUiState())
    val state: StateFlow<MadeForYouUiState> = _state.asStateFlow()

    /** A saved playlist to open, from Home. */
    private val opening: Long? = savedState.get<Long>("playlistId")?.takeIf { it > 0 }

    /** Every song taken out by hand since the playlist was made: none of them comes back in a change. */
    private var removed: List<Pick> = emptyList()
    private var work: Job? = null
    private var playlistId: Long? = null

    /** What the shown playlist was made from; a change is asked for against it. */
    private var brief: Brief = Brief("")

    init {
        viewModelScope.launch {
            // Read from this phone only; the offer shows its covers before anyone is a supporter.
            val read = summary.read()
            val images = artistImages.observeAll().first().associate { it.artistName.lowercase() to it.imageUrl }
            val lists = attempt { music.getAllPlaylists().first() }.orEmpty()
                .filter { it.isActive && it.trackCount > 0 && it.sourceId != DOWNLOADS_MIX && !it.sourceId.startsWith(MadeForYou.SOURCE_PREFIX) }
                .map { Source(it.name, it.artUrl, songs(it.trackCount), it.id) }
            _state.update { it.copy(read = read, artists = read.artists.map { name -> Source(name, images[name.lowercase()]) }, playlists = lists) }
            if (supporter.tokenNow() == null) {
                // A playlist already saved still opens for someone whose support is no longer on this phone.
                val saved = opening?.let { savedPlaylists.get(it) ?: fromLibrary(it) }
                if (saved != null) show(saved) else _state.update { it.copy(stage = Stage.Offer) }
            } else enter()
        }
    }

    /** A supporter comes in: the first-time note once, then a saved playlist if one was asked for, else the ask. */
    private suspend fun enter() {
        val seen = prefs.getBoolean(KEY_SEEN, false)
        val saved = opening?.takeIf { seen && _state.value.versions.isEmpty() }?.let { savedPlaylists.get(it) ?: fromLibrary(it) }
        if (saved != null) show(saved)
        else _state.update { it.copy(stage = if (seen) Stage.Ask else Stage.First, claim = null, message = null) }
        when (val a = made.allowance()) {
            is Answer.Ok -> _state.update { it.copy(allowance = a.value) }
            Answer.NotSupporter -> _state.update { it.copy(stage = Stage.Offer) }
            else -> Unit
        }
    }

    /** A saved playlist whose reasons are gone (a restored backup): its songs, as the library has them. */
    private suspend fun fromLibrary(id: Long): SavedPlaylist? {
        val playlist = attempt { music.getPlaylistWithTracks(id) }?.takeIf { it.tracks.isNotEmpty() } ?: return null
        return SavedPlaylist(
            playlistId = id, name = playlist.name,
            picks = playlist.tracks.map { SavedPick(it.title, it.artist, trackId = it.id, art = it.albumArtPath?.takeIf(String::isNotBlank) ?: it.albumArtUrl) },
        )
    }

    private fun show(saved: SavedPlaylist) {
        playlistId = saved.playlistId
        removed = emptyList()
        brief = Brief(saved.ask, lean = saved.lean, count = saved.count, balance = saved.balance)
        val picks = saved.picks.map { Pick(it.title, it.artist, it.why, it.isNew, it.trackId, it.art) }
        _state.update {
            it.copy(
                stage = Stage.Result, claim = null, message = null, versions = listOf(Version(saved.name, "", picks, null, saved.note)), at = 0,
                saved = true, opened = true, count = saved.count, balance = Balance.entries.firstOrNull { b -> b.wire == saved.balance } ?: Balance.Blend,
            )
        }
    }

    fun gotIt() {
        prefs.edit().putBoolean(KEY_SEEN, true).apply()
        _state.update { it.copy(stage = Stage.Ask) }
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
        else if (s.around.size >= MAX_AROUND) s.copy(message = "That's as many as it can build around.")
        else s.copy(around = s.around + source)
    }

    // ── Making and changing ─────────────────────────────────────────────────────────────────────

    /** Makes a playlist from what is on the ask screen. With [surprise], what was typed and picked is left out. */
    fun make(surprise: Boolean = false) {
        val s = _state.value
        val read = s.read ?: return
        if (!s.canMake || work?.isActive == true) return
        removed = emptyList()
        playlistId = null
        // What is read is known before anything is asked, so the screen starts by saying it.
        val reading = "Reading ${"%,d".format(read.liked)} likes and ${"%,d".format(read.plays)} plays.\n"
        _state.update {
            it.copy(
                stage = Stage.Building, making = Making(thinking = reading, count = s.count), versions = emptyList(), at = 0, saved = false, opened = false,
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
            // Songs drop onto the pile one at a time, however fast they arrive; quicker once the answer is whole.
            var whole = false
            val pacer = launch {
                while (true) {
                    val m = _state.value.making
                    if (m.shown < m.landed.size) {
                        _state.update { it.copy(making = it.making.copy(shown = it.making.shown + 1)) }
                        delay(if (whole) DROP_FAST_MS else DROP_MS)
                    } else delay(50)
                }
            }
            val used = savedPlaylists.recentSongs().map { WireSong(it.title, it.artist, fromLibrary = !it.isNew) }
            val answer = made.make(read.text, brief, used, savedPlaylists.recentNotes()) { event -> _state.update { it.copy(making = it.making.after(event)) } }
            whole = true
            if (answer is Answer.Ok) withTimeoutOrNull(DRAIN_MS) { while (_state.value.making.let { it.shown < it.landed.size }) delay(50) }
            pacer.cancel()
            when (answer) {
                is Answer.Ok -> {
                    _state.update { it.copy(stage = Stage.Result, versions = listOf(answer.value), at = 0, allowance = answer.value.allowance ?: it.allowance) }
                    keep()
                }
                else -> refused(answer, back = Stage.Ask)
            }
        }
    }

    /** Some of a playlist's songs, for the request: enough to show what the playlist is. */
    private suspend fun aroundList(name: String, id: Long): AroundList? {
        val tracks = attempt { music.getPlaylistWithTracks(id) }?.tracks.orEmpty()
        val songs = tracks.filter { ListeningSummary.clean(it.title) && ListeningSummary.clean(it.artist) }.shuffled().take(AROUND_SONGS)
            .map { WireSong(it.title, it.artist, fromLibrary = true) }
        return AroundList(name, songs).takeIf { songs.isNotEmpty() }
    }

    /** Asks for [text] to be done to the shown version; later versions are dropped, as with an undo history. */
    fun change(text: String) {
        val s = _state.value
        val read = s.read ?: return
        val current = s.version ?: return
        val ask = text.trim()
        if (ask.isEmpty() || s.changing) return
        _state.update { it.copy(changing = true, draft = "", message = null) }
        work = viewModelScope.launch {
            when (val answer = made.change(read.text, brief, current, ask, removed)) {
                is Answer.Ok -> {
                    // The playlist keeps the name it was given first; a change to its songs is not a new playlist.
                    val v = answer.value.let {
                        it.copy(name = current.name, note = it.note.ifBlank { current.note }, did = "“$ask”: " + it.did.ifBlank { "done" }.replaceFirstChar(Char::lowercase))
                    }
                    _state.update { it.copy(changing = false, versions = it.versions.take(it.at + 1) + v, at = it.at + 1, saved = false, allowance = v.allowance ?: it.allowance) }
                    keep()
                }
                else -> refused(answer, back = Stage.Result)
            }
        }
    }

    private fun refused(answer: Answer<*>, back: Stage) = _state.update {
        val base = it.copy(changing = false, stage = back)
        when (answer) {
            Answer.NotSupporter -> base.copy(stage = Stage.Offer, message = "Stash could not confirm your support on this phone. Enter your Ko-fi email again.")
            is Answer.AllowanceUsed -> base.copy(allowance = answer.allowance ?: it.allowance, message = "You've used this month's playlists. More on ${resetDay(answer.allowance ?: it.allowance)}.")
            Answer.MonthFull -> base.copy(message = "This month's playlists are used up for everyone. They come back on the 1st.")
            Answer.SlowDown -> base.copy(message = "Give it a moment, then try again.")
            Answer.Unreachable -> base.copy(message = "Can't reach Stash right now. Check your connection and try again.")
            else -> base.copy(message = "That didn't work. Try again.")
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
        if (_state.value.version == null) return
        if (keeping?.isActive == true) {
            keepAgain = true
            return
        }
        _state.update { it.copy(saving = true) }
        keeping = viewModelScope.launch {
            do {
                keepAgain = false
                val v = _state.value.version ?: break
                // Leaving the screen must not stop a save half way.
                val id = withContext(NonCancellable) {
                    attempt { made.keep(v.name, v.picks, existing = playlistId) }?.also { id ->
                        playlistId = id
                        savedPlaylists.put(
                            SavedPlaylist(
                                playlistId = id, name = v.name, note = v.note, ask = brief.ask, lean = brief.lean, count = brief.count, balance = brief.balance,
                                picks = v.picks.map { SavedPick(it.title, it.artist, it.why, it.isNew, it.trackId, it.art) },
                            ),
                        )
                    }
                }
                if (id == null) {
                    _state.update { it.copy(saving = false, message = "Couldn't save the playlist.") }
                    return@launch
                }
            } while (keepAgain)
            _state.update { it.copy(saving = false, saved = true) }
        }
    }

    private var keeping: Job? = null
    private var keepAgain = false

    fun backToAsk() {
        work?.cancel()
        _state.update { it.copy(stage = Stage.Ask, changing = false) }
    }

    // ── The supporter claim, for someone who already supports Stash ─────────────────────────────

    fun openClaim() = _state.update { it.copy(claim = Claim(), message = null) }

    fun closeClaim() = _state.update { it.copy(claim = null) }

    fun setEmail(text: String) = _state.update { it.copy(claim = it.claim?.copy(email = text.take(254), note = null)) }

    fun setCode(text: String) = _state.update { it.copy(claim = it.claim?.copy(code = text.filter(Char::isDigit).take(SupporterRepository.CODE_LENGTH), note = null)) }

    fun sendCode() = claimStep { c ->
        when (val r = supporter.claimStart(c.email)) {
            ClaimResult.CodeSent -> c.copy(sent = true, note = "If that email has supported Stash, a code is on its way.")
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
        ClaimResult.BadEmail -> "That doesn't look like an email address."
        ClaimResult.BadCode -> "That code didn't work. Check it, or send a new one."
        is ClaimResult.RateLimited -> "Too many tries. Wait a little and try again."
        ClaimResult.NotConfigured, ClaimResult.Unreachable -> "Can't reach Stash right now. Try again in a moment."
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
        private const val KEY_SEEN = "first_seen"

        /** Between two songs dropping onto the pile; once the answer is whole; and how long the rest may take. */
        private const val DROP_MS = 400L
        private const val DROP_FAST_MS = 130L
        private const val DRAIN_MS = 4_000L
        private const val MAX_ASK = 600
        private const val MAX_CHANGE = 400
        private const val MAX_AROUND = 8

        /** Songs of a playlist sent with a request (the Worker takes 60). */
        private const val AROUND_SONGS = 50
        private const val DOWNLOADS_MIX = "stash_downloads_mix"

        internal fun songs(n: Int): String = if (n == 1) "1 song" else "%,d songs".format(n)

        internal fun resetDay(a: Allowance?): String =
            a?.resetsAt?.takeIf { it > 0 }?.let { DateTimeFormatter.ofPattern("MMMM d", Locale.getDefault()).format(Instant.ofEpochSecond(it).atZone(ZoneId.systemDefault())) }
                ?: "the 1st"
    }
}
