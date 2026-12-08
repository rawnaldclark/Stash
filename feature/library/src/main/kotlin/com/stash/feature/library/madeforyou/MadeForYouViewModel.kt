package com.stash.feature.library.madeforyou

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.stash.core.data.db.dao.ArtistImageDao
import com.stash.core.data.madeforyou.Allowance
import com.stash.core.data.madeforyou.Answer
import com.stash.core.data.madeforyou.Brief
import com.stash.core.data.madeforyou.ListeningSummary
import com.stash.core.data.madeforyou.MadeForYou
import com.stash.core.data.madeforyou.Pick
import com.stash.core.data.madeforyou.Version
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
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** Which part of "Made for you" is on screen. */
enum class Stage { Loading, Offer, First, Ask, Building, Result }

/** A starting point on the ask screen. [words] is what picking it asks for. */
enum class Tile(val title: String, val words: String) {
    Forgotten("Forgotten likes", "songs I loved and forgot about"),
    OnRepeat("On repeat", "more like what I have on repeat"),
    NewNear("New near you", "new songs close to what I play"),
    Skips("Your skips", "nothing like what I skip"),
}

/** An artist on the ask screen: 0 untouched, 1 leaned on, 2 left out. */
data class Face(val name: String, val image: String?, val mode: Int = 0)

/** Where the supporter claim is: asking for the email, or for the emailed code. */
data class Claim(val email: String = "", val code: String = "", val sent: Boolean = false, val busy: Boolean = false, val note: String? = null)

data class MadeForYouUiState(
    val stage: Stage = Stage.Loading,
    val allowance: Allowance? = null,
    val read: ListeningSummary.Read? = null,
    val ask: String = "",
    val tiles: Set<Tile> = emptySet(),
    val faces: List<Face> = emptyList(),
    val versions: List<Version> = emptyList(),
    /** The version shown. */
    val at: Int = 0,
    /** A change is being made to the shown version. */
    val changing: Boolean = false,
    val draft: String = "",
    /** The shown playlist is saved in the library. */
    val kept: Boolean = false,
    /** Lines of the building screen already done. */
    val step: Int = 0,
    val message: String? = null,
    val claim: Claim? = null,
) {
    val version: Version? get() = versions.getOrNull(at)

    /** What the field shows: what was typed, else the picked tiles' words. */
    val asked: String get() = ask.ifBlank { tiles.joinToString(", ") { it.words }.replaceFirstChar { it.uppercase() } }
    val canMake: Boolean get() = read?.thin == false && (asked.isNotBlank() || faces.any { it.mode == 1 })
}

@HiltViewModel
class MadeForYouViewModel @Inject constructor(
    private val made: MadeForYou,
    private val summary: ListeningSummary,
    private val supporter: SupporterRepository,
    private val artistImages: ArtistImageDao,
    private val player: PlayerRepository,
    @ApplicationContext context: Context,
) : ViewModel() {

    private val prefs = context.getSharedPreferences("made_for_you", Context.MODE_PRIVATE)
    private val _state = MutableStateFlow(MadeForYouUiState())
    val state: StateFlow<MadeForYouUiState> = _state.asStateFlow()

    /** Every song taken out by hand since the playlist was made: none of them comes back in a change. */
    private var removed: List<Pick> = emptyList()
    private var work: Job? = null
    private var playlistId: Long? = null

    init {
        viewModelScope.launch {
            // Read from this phone only; the offer shows its covers before anyone is a supporter.
            val read = summary.read()
            val images = artistImages.observeAll().first().associate { it.artistName.lowercase() to it.imageUrl }
            _state.update { s -> s.copy(read = read, faces = read.artistsLately.map { Face(it, images[it.lowercase()]) }) }
            if (supporter.tokenNow() == null) _state.update { it.copy(stage = Stage.Offer) } else enter()
        }
    }

    /** A supporter comes in: the first-time note once, then the ask screen. */
    private suspend fun enter() {
        _state.update { it.copy(stage = if (prefs.getBoolean(KEY_SEEN, false)) Stage.Ask else Stage.First, claim = null, message = null) }
        when (val a = made.allowance()) {
            is Answer.Ok -> _state.update { it.copy(allowance = a.value) }
            Answer.NotSupporter -> _state.update { it.copy(stage = Stage.Offer) }
            else -> Unit
        }
    }

    fun gotIt() {
        prefs.edit().putBoolean(KEY_SEEN, true).apply()
        _state.update { it.copy(stage = Stage.Ask) }
    }

    fun setAsk(text: String) = _state.update { it.copy(ask = text.take(MAX_ASK), tiles = if (text.isBlank()) it.tiles else emptySet()) }

    /** A tile writes its words into an empty field; typing takes the field back ([setAsk]). */
    fun flip(tile: Tile) = _state.update { it.copy(ask = "", tiles = if (tile in it.tiles) it.tiles - tile else it.tiles + tile) }

    fun cycle(name: String) = _state.update { s -> s.copy(faces = s.faces.map { if (it.name == name) it.copy(mode = (it.mode + 1) % 3) else it }) }

    fun setDraft(text: String) = _state.update { it.copy(draft = text.take(MAX_CHANGE)) }

    fun dismissMessage() = _state.update { it.copy(message = null) }

    private fun brief(s: MadeForYouUiState) =
        Brief(ask = s.asked, lean = s.faces.filter { it.mode == 1 }.map { it.name }, avoid = s.faces.filter { it.mode == 2 }.map { it.name })

    fun make() {
        val s = _state.value
        val read = s.read ?: return
        if (!s.canMake || work?.isActive == true) return
        removed = emptyList()
        playlistId = null
        _state.update { it.copy(stage = Stage.Building, step = 0, versions = emptyList(), at = 0, kept = false, message = null) }
        work = viewModelScope.launch {
            // The lines tick over while the answer is on its way; the last one waits for it.
            val ticker = launch { repeat(BUILD_LINES - 1) { delay(STEP_MS); _state.update { it.copy(step = it.step + 1) } } }
            val answer = made.make(read.text, brief(s))
            ticker.cancel()
            when (answer) {
                is Answer.Ok -> _state.update { it.copy(stage = Stage.Result, versions = listOf(answer.value), at = 0, allowance = answer.value.allowance ?: it.allowance) }
                else -> refused(answer, back = Stage.Ask)
            }
        }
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
            when (val answer = made.change(read.text, brief(s), current, ask, removed)) {
                is Answer.Ok -> {
                    // The playlist keeps the name it was given first; a change to its songs is not a new playlist.
                    val v = answer.value.let { it.copy(name = current.name, did = "“$ask”: " + it.did.ifBlank { "done" }.replaceFirstChar(Char::lowercase)) }
                    playlistId = null
                    _state.update { it.copy(changing = false, versions = it.versions.take(it.at + 1) + v, at = it.at + 1, kept = false, allowance = v.allowance ?: it.allowance) }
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

    fun show(version: Int) = _state.update { if (version in it.versions.indices && !it.changing) it.copy(at = version, kept = false) else it }

    /** Takes [pick] out of the shown version. No request is made; the next change is told it is gone. */
    fun drop(pick: Pick) {
        removed = removed + pick
        playlistId = null
        _state.update { s ->
            val v = s.version ?: return@update s
            s.copy(versions = s.versions.toMutableList().also { it[s.at] = v.copy(picks = v.picks.filter { p -> p.key != pick.key }) }, kept = false)
        }
    }

    fun play(from: Pick? = null) {
        val v = _state.value.version ?: return
        viewModelScope.launch {
            val tracks = attempt { made.tracks(v.picks) } ?: return@launch
            if (tracks.isEmpty()) return@launch
            val start = from?.let { f -> tracks.indexOfFirst { it.title == f.title && it.artist == f.artist } }?.coerceAtLeast(0) ?: 0
            player.setQueue(tracks, start, playlistId?.let { PlaybackSource.Playlist(it, v.name) } ?: PlaybackSource.Unknown)
        }
    }

    fun keep() {
        val s = _state.value
        val v = s.version ?: return
        if (s.kept) return
        _state.update { it.copy(kept = true) }
        viewModelScope.launch {
            val id = attempt { made.keep(v.name, v.picks) }
            if (id == null) _state.update { it.copy(kept = false, message = "Couldn't save the playlist.") } else playlistId = id
        }
    }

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
        /** Lines on the building screen. */
        const val BUILD_LINES = 5
        private const val STEP_MS = 3_500L
        private const val KEY_SEEN = "first_seen"
        private const val MAX_ASK = 600
        private const val MAX_CHANGE = 400

        internal fun resetDay(a: Allowance?): String =
            a?.resetsAt?.takeIf { it > 0 }?.let { DateTimeFormatter.ofPattern("MMMM d", Locale.getDefault()).format(Instant.ofEpochSecond(it).atZone(ZoneId.systemDefault())) }
                ?: "the 1st"
    }
}
