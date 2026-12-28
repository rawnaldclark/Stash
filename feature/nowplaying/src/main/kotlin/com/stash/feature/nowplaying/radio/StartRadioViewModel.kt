package com.stash.feature.nowplaying.radio

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.stash.core.data.db.dao.TrackDao
import com.stash.core.data.mapper.toDomain
import com.stash.core.data.prefs.RadioDepthPreference
import com.stash.core.data.prefs.RadioEnginePreference
import com.stash.core.data.radio.RadioEngineId
import com.stash.core.data.radio.RadioEngines
import com.stash.core.data.radio.RadioSeed
import com.stash.core.data.radio.v2.PlaylistSeeds
import com.stash.core.data.radio.v2.RadioDepth
import com.stash.core.data.recs.ArtistKey
import com.stash.core.data.repository.MusicRepository
import com.stash.core.media.PlayerRepository
import com.stash.core.media.streaming.ConnectivityMonitor
import com.stash.core.media.radio.RadioPick
import com.stash.core.media.radio.RadioSheet
import com.stash.core.media.radio.RadioSheetRequest
import com.stash.core.model.RadioStartResult
import com.stash.data.ytmusic.YTMusicApiClient
import com.stash.feature.nowplaying.R
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.time.LocalDate
import javax.inject.Inject
import kotlin.random.Random

/** One of the station's first songs, as the sheet lists it. */
data class FirstUpSong(val title: String, val artist: String, val artUrl: String?, val near: List<String>, val isNew: Boolean)

/** The "First up" part of the sheet. */
sealed interface RadioPreviewState {
    /** The engine in use can't show a station before it plays (Stash Classic, YouTube Music): the part is hidden. */
    data object Hidden : RadioPreviewState
    data object Loading : RadioPreviewState
    /** Nothing came back; the station may still start (Start tries again, with the fallbacks). */
    data object Unknown : RadioPreviewState
    data class Ready(val leans: List<String>, val songs: List<FirstUpSong>) : RadioPreviewState
}

enum class RadioPickerTab { RECENT, PLAYLISTS, ARTISTS }

/** One engine on the sheet's row, and whether it can serve now (YouTube Music needs a linked account). */
data class RadioEngineChoice(val id: RadioEngineId, val available: Boolean)

/** The picker's online search. */
sealed interface RadioSearchState {
    /** Nothing typed: the library tabs show. */
    data object Idle : RadioSearchState
    data object Searching : RadioSearchState
    /** No internet: searching needs it, the library tabs still work. */
    data object Offline : RadioSearchState
    /** The service didn't answer. */
    data object Failed : RadioSearchState
    data class Results(val songs: List<RadioPick.Song>, val artists: List<RadioPick.Artist>) : RadioSearchState {
        val isEmpty: Boolean get() = songs.isEmpty() && artists.isEmpty()
    }
}

data class StartRadioState(
    val open: Boolean = false,
    /** What the station starts from. The first is what the radio button was tapped on, and it stays. */
    val seeds: List<RadioPick> = emptyList(),
    val adding: Boolean = false,
    val tab: RadioPickerTab = RadioPickerTab.RECENT,
    val recent: List<RadioPick.Song> = emptyList(),
    val playlists: List<RadioPick.Playlist> = emptyList(),
    val artists: List<RadioPick.Artist> = emptyList(),
    val depth: RadioDepth = RadioDepth.DEFAULT,
    /** The engines this build has, and the one chosen (the same saved choice Settings > Playback shows). */
    val engines: List<RadioEngineChoice> = emptyList(),
    val engine: RadioEngineId = RadioEngineId.STASH,
    /** What is typed in the picker's search field. */
    val query: String = "",
    val search: RadioSearchState = RadioSearchState.Idle,
    /** Whether the reach tiles and First up apply: only Stash's own radio has them. */
    val canPreview: Boolean = false,
    val preview: RadioPreviewState = RadioPreviewState.Hidden,
    val starting: Boolean = false,
    val problem: RadioStartResult? = null,
    /** A picked playlist turned out to have no songs. */
    val emptyPlaylist: Boolean = false,
) {
    val full: Boolean get() = seeds.size >= StartRadioViewModel.MAX_SEEDS
}

/**
 * The Start a radio sheet (recommendations v2, mockup B). Opened through [RadioSheet] by every radio button; what
 * was tapped is the first seed, more can be added, and the reach (Close / Mixed / Far out) is chosen and remembered.
 * "First up" is the station itself, built ahead: Start plays the one that was shown.
 */
@HiltViewModel
class StartRadioViewModel @Inject constructor(
    private val sheet: RadioSheet,
    private val player: PlayerRepository,
    private val engines: RadioEngines,
    private val enginePreference: RadioEnginePreference,
    private val api: YTMusicApiClient,
    private val connectivity: ConnectivityMonitor,
    private val depthPreference: RadioDepthPreference,
    private val music: MusicRepository,
    private val trackDao: TrackDao,
    @ApplicationContext private val context: Context,
) : ViewModel() {

    private val _state = MutableStateFlow(StartRadioState())
    val state: StateFlow<StartRadioState> = _state.asStateFlow()

    private var keepCurrent = false
    private var previewJob: Job? = null
    private var searchJob: Job? = null
    /** The seed the preview was asked for; Start plays this same one so the engine can hand over the station. */
    private var builtFor: List<String> = emptyList()
    private var builtSeed: RadioSeed? = null
    private var libraryArtists: Set<String>? = null

    init {
        viewModelScope.launch {
            sheet.request.collect { request -> if (request == null) reset() else begin(request) }
        }
    }

    private fun reset() {
        previewJob?.cancel()
        searchJob?.cancel()
        builtSeed = null
        builtFor = emptyList()
        _state.value = StartRadioState()
    }

    private suspend fun begin(request: RadioSheetRequest) {
        previewJob?.cancel()
        searchJob?.cancel()
        keepCurrent = request.keepCurrent
        builtSeed = null
        builtFor = emptyList()
        val canPreview = quietly { engines.canPreview() } ?: false
        val chosen = quietly { enginePreference.current() } ?: RadioEngineId.STASH
        _state.value = StartRadioState(
            open = true,
            seeds = listOf(request.from),
            depth = depthPreference.depth(),
            engine = chosen,
            engines = engineChoices(chosen),
            canPreview = canPreview,
            preview = if (canPreview) RadioPreviewState.Loading else RadioPreviewState.Hidden,
        )
        refreshPreview(wait = false)
        viewModelScope.launch { loadPicker() }
    }

    /** What Settings > Playback lists: this build's engines, the chosen one always pickable, the rest when they can serve. */
    private suspend fun engineChoices(chosen: RadioEngineId): List<RadioEngineChoice> =
        engines.all().map { e -> RadioEngineChoice(e.id, available = e.id == chosen || quietly { e.available() } == true) }

    /**
     * Picks the engine the station comes from: the SAME saved choice Settings > Playback writes, so the two always
     * agree and the next sheet opens on it. Only Stash's own engine shows a station before it plays: on any other the
     * reach tiles and First up go away, and come back (with a fresh preview) when Stash is picked again.
     */
    fun setEngine(id: RadioEngineId) {
        val now = _state.value
        if (id == now.engine || now.engines.none { it.id == id && it.available }) return
        _state.update { it.copy(engine = id, problem = null) }
        viewModelScope.launch {
            enginePreference.setEngine(id)
            val canPreview = quietly { engines.canPreview() } ?: false
            if (_state.value.engine != id) return@launch // picked again meanwhile
            previewJob?.cancel()
            builtSeed = null
            builtFor = emptyList()
            _state.update {
                it.copy(canPreview = canPreview, preview = if (canPreview) RadioPreviewState.Loading else RadioPreviewState.Hidden)
            }
            if (canPreview) refreshPreview(wait = false)
        }
    }

    /** Types into the picker's search; a pause of [SEARCH_WAIT_MS] searches online (Search tab's client). Blank goes back to the tabs. */
    fun setQuery(query: String) {
        _state.update { it.copy(query = query) }
        searchJob?.cancel()
        val text = query.trim()
        if (text.isEmpty()) {
            _state.update { it.copy(search = RadioSearchState.Idle) }
            return
        }
        searchJob = viewModelScope.launch {
            delay(SEARCH_WAIT_MS)
            if (!connectivity.isConnected()) {
                _state.update { it.copy(search = RadioSearchState.Offline) }
                return@launch
            }
            _state.update { it.copy(search = RadioSearchState.Searching) }
            val result = coroutineScope {
                val songs = async { quietly { api.searchSongs(text) } }
                val all = async { quietly { api.searchAll(text) } }
                songs.await() to all.await()
            }
            val (songs, all) = result
            _state.update {
                it.copy(
                    search = if (songs == null && all == null) {
                        if (connectivity.isConnected()) RadioSearchState.Failed else RadioSearchState.Offline
                    } else {
                        RadioSearchState.Results(songs.orEmpty().toSongPicks(), all?.toArtistPicks().orEmpty())
                    },
                )
            }
        }
    }

    private suspend fun loadPicker() {
        val recent = quietly { trackDao.getRecentlyPlayed(RECENT_SONGS).map { it.toDomain() } }.orEmpty()
            .filter { it.title.isNotBlank() && it.artist.isNotBlank() }
            .map { RadioPick.Song(it.title, it.artist, it.youtubeId, it.albumArtPath ?: it.albumArtUrl) }
            .distinctBy { it.key }
        val playlists = quietly { music.getAllPlaylists().first() }.orEmpty()
            .filter { it.isActive && it.trackCount > 0 }
            .map { RadioPick.Playlist(it.id, it.name, it.artUrl) }
        val artists = quietly { music.getAllArtists().first() }.orEmpty()
        libraryArtists = artists.map { ArtistKey.of(it.artist) }.toSet()
        _state.update {
            it.copy(
                recent = recent,
                playlists = playlists,
                artists = artists.sortedByDescending { a -> a.trackCount }.take(ARTISTS)
                    .map { a -> RadioPick.Artist(a.artist, artUrl = a.artUrl) },
            )
        }
    }

    fun setAdding(adding: Boolean) = _state.update { it.copy(adding = adding) }

    fun setTab(tab: RadioPickerTab) = _state.update { it.copy(tab = tab) }

    /** Adds [pick], or takes it out when it is already in. The first seed stays: it is what the sheet was opened on. */
    fun toggle(pick: RadioPick) {
        val now = _state.value
        val at = now.seeds.indexOfFirst { it.key == pick.key }
        val seeds = when {
            at == 0 -> return
            at > 0 -> now.seeds - now.seeds[at]
            now.full -> return
            else -> now.seeds + pick
        }
        _state.update { it.copy(seeds = seeds, problem = null, emptyPlaylist = false) }
        refreshPreview(wait = true)
    }

    fun setDepth(depth: RadioDepth) {
        if (depth == _state.value.depth) return
        _state.update { it.copy(depth = depth, problem = null) }
        viewModelScope.launch {
            depthPreference.setDepth(depth)
            refreshPreview(wait = true)
        }
    }

    /**
     * Builds the station for what is picked now. [wait] holds off a moment first, so three quick taps build one
     * station and not three.
     */
    private fun refreshPreview(wait: Boolean) {
        previewJob?.cancel()
        val now = _state.value
        if (!now.canPreview) return
        _state.update { it.copy(preview = RadioPreviewState.Loading) }
        previewJob = viewModelScope.launch {
            if (wait) delay(PREVIEW_WAIT_MS)
            val seed = seedFor(_state.value.seeds) ?: run {
                _state.update { it.copy(preview = RadioPreviewState.Unknown) }
                return@launch
            }
            if (_state.value.starting) return@launch // Start is already building this station.
            val preview = quietly { engines.preview(seed) }
            val known = libraryArtists
            _state.update {
                it.copy(
                    preview = if (preview == null || preview.firstUp.isEmpty()) RadioPreviewState.Unknown
                    else RadioPreviewState.Ready(
                        leans = preview.leans,
                        songs = preview.firstUp.map { s ->
                            FirstUpSong(
                                title = s.track.title,
                                artist = s.track.artist,
                                artUrl = s.track.albumArtUrl,
                                near = s.near,
                                isNew = known != null && ArtistKey.of(s.track.artist) !in known,
                            )
                        },
                    ),
                )
            }
        }
    }

    /**
     * What is picked, as one seed. Made once for a selection and kept: the preview and the start must ask the
     * engine for the same seed, or the station that was shown is not the one that plays.
     */
    private suspend fun seedFor(picks: List<RadioPick>): RadioSeed? {
        val keys = picks.map { it.key }
        builtSeed?.takeIf { builtFor == keys }?.let { return it }
        val songs = ArrayList<RadioSeed.Song>()
        val artists = ArrayList<RadioSeed.Artist>()
        for (pick in picks) when (pick) {
            is RadioPick.Song -> songs += RadioSeed.Song(pick.title, pick.artist, pick.ytVideoId)
            is RadioPick.Artist -> artists += RadioSeed.Artist(pick.name, pick.ytBrowseId)
            is RadioPick.Playlist -> {
                val tracks = quietly { music.getSongsByPlaylist(pick.id).first() }.orEmpty()
                // The same cut all day, so the station (seeded from the cut) opens the same way all day.
                val cut = PlaylistSeeds.pick(tracks, Random(LocalDate.now().toEpochDay() xor pick.id))
                if (cut.isEmpty()) _state.update { it.copy(emptyPlaylist = true) }
                songs += cut.map { RadioSeed.Song(it.title, it.artist, it.youtubeId) }
            }
        }
        val first = picks.firstOrNull() ?: return null
        val seed: RadioSeed? = when {
            songs.isEmpty() && artists.isEmpty() -> null
            picks.size == 1 && first is RadioPick.Song -> songs.first()
            picks.size == 1 && first is RadioPick.Artist -> artists.first()
            else -> RadioSeed.Many(
                songs = songs.distinctBy { it.artist.lowercase() to it.title.lowercase() },
                artists = artists,
                label = if (picks.size == 1) first.label
                else context.resources.getQuantityString(R.plurals.radio_station_and_more, picks.size - 1, first.label, picks.size - 1),
            )
        }
        builtFor = keys
        builtSeed = seed
        return seed
    }

    fun start() {
        if (_state.value.starting) return
        _state.update { it.copy(starting = true, problem = null) }
        viewModelScope.launch {
            val seed = seedFor(_state.value.seeds)
            // A preview still waiting to begin would build the station a second time; one already building is
            // waited for by the engine and handed over.
            val result = if (seed == null) RadioStartResult.NoStation
            else quietly { player.startRadio(seed, keepCurrent = keepCurrent) } ?: RadioStartResult.NoStation
            if (result is RadioStartResult.Started) sheet.close()
            else _state.update { it.copy(starting = false, problem = result) }
        }
    }

    fun dismiss() = sheet.close()

    private suspend inline fun <T> quietly(block: () -> T): T? = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        null
    }

    companion object {
        /** The most things a station starts from: the engine weighs up to 8 seed artists, and chips past two rows crowd the sheet. */
        const val MAX_SEEDS = 8
        const val RECENT_SONGS = 30
        const val ARTISTS = 60
        const val PREVIEW_WAIT_MS = 400L
        const val SEARCH_WAIT_MS = 300L
    }
}
