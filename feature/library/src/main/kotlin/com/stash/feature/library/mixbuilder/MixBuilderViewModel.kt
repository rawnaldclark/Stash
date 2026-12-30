package com.stash.feature.library.mixbuilder

import android.content.Context
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.stash.core.data.db.dao.SongCardRow
import com.stash.core.data.db.dao.StashMixRecipeDao
import com.stash.core.data.db.dao.TrackDao
import com.stash.core.data.db.entity.TrackEntity
import com.stash.core.data.mix.GenreCatalog
import com.stash.core.data.mix.MixGenerator
import com.stash.core.data.mix.MixRecipeForm
import com.stash.core.data.mix.MoodTagMap
import com.stash.core.data.mix.v2.SayIt
import com.stash.core.data.mix.v2.Seed
import com.stash.core.data.recs.SongKey
import com.stash.core.data.prefs.DownloadNetworkPreference
import com.stash.core.data.repository.MusicRepository
import com.stash.core.data.sync.workers.StashDiscoveryWorker
import com.stash.core.data.sync.workers.StashMixRefreshWorker
import com.stash.feature.library.R
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import javax.inject.Inject

/** A genre the library has songs of: its picture tile. [covers] are art paths or URLs of a few of those songs. */
data class GenreTile(val tag: String, val songs: Int, val covers: List<String>)

/** Where the songs offered under "Sounds like these songs" come from. */
enum class SeedTab(@param:androidx.annotation.StringRes val labelRes: Int) {
    MostPlayed(R.string.mix_builder_tab_most_played),
    Recent(R.string.mix_builder_tab_recent),
    Liked(R.string.mix_builder_tab_liked),
}

/** One of the listener's songs offered as a "sounds like" pick. */
data class SeedSong(val artist: String, val title: String, val cover: String?) {
    val seed: Seed get() = Seed(artist, title)

    /** The loose key picking compares ([songKey]): a card is picked when a pick has the same key. */
    val key: String = SongKey.of(artist, title)
}

/** One song for comparing picks: "Song", "SONG" and "Song (Remastered)" by the same artist are one pick. */
private fun Seed.songKey(): String = SongKey.of(artist, title)

/** How two genres are mixed: decided by Stash from how many songs are both. */
enum class FitMode { Plain, Both, Turns }

/** What the library has for the recipe so far: counted on the phone as the recipe changes. */
data class LibraryFit(val count: Int, val covers: List<String>, val mode: FitMode = FitMode.Plain)

/** The four questions, in the order they are asked. */
enum class MixStep(@param:androidx.annotation.StringRes val labelRes: Int) {
    Genre(R.string.mix_builder_step_genre),
    Feel(R.string.mix_builder_step_feel),
    When(R.string.mix_builder_step_when),
    Songs(R.string.mix_builder_step_songs),
}

data class MixBuilderUiState(
    val form: MixRecipeForm = MixRecipeForm(),
    val families: List<GenreCatalog.Family> = GenreCatalog.FAMILIES,
    val moods: List<String> = MoodTagMap.ALL_MOODS,
    val isEditing: Boolean = false,
    /** The "Say it" line as typed. */
    val say: String = "",
    /** Words of [say] that Stash could not place. */
    val unknown: List<String> = emptyList(),
    val tiles: List<GenreTile> = emptyList(),
    /** Null while nothing is picked or the count is not in yet. */
    val fit: LibraryFit? = null,
    /** True when the recipe was made by the first engine (the "Classic" switch is offered). */
    val wasClassic: Boolean = false,
    /** True when the phone has no song Stash can read a genre for (nothing downloaded, or nothing tagged yet). */
    val noLibrary: Boolean = false,
    val seedTab: SeedTab = SeedTab.MostPlayed,
    /** The songs offered on each tab, once read. */
    val seedSongs: Map<SeedTab, List<SeedSong>> = emptyMap(),
    /** Covers of the listener's songs that fit each feel (feel key), once read; a feel without one has no entry. */
    val moodCovers: Map<String, List<String>> = emptyMap(),
    /** Covers of the listener's songs from each decade (its first year), once read. */
    val decadeCovers: Map<Int, List<String>> = emptyMap(),
    /** The question on screen. */
    val step: MixStep = MixStep.Genre,
    /** What is typed in the "Start from songs?" search box; while it has text, results take the tabs' place. */
    val seedQuery: String = "",
    /** The listener's songs that match [seedQuery], once searched; null before the first answer, or with too little typed. */
    val seedResults: List<SeedSong>? = null,
) {
    val canSave: Boolean get() = form.isValid

    /** True when [MixRecipeForm.MAX_SEEDS] songs are picked: one must come out before another goes in. */
    val seedsFull: Boolean get() = form.seeds.size >= MixRecipeForm.MAX_SEEDS

    /** The picks' keys, the same ones picking compares: a card is picked when its [SeedSong.key] is here. */
    val pickedKeys: Set<String> get() = form.seeds.mapTo(HashSet()) { it.songKey() }
}

@HiltViewModel
class MixBuilderViewModel @Inject constructor(
    savedStateHandle: SavedStateHandle,
    private val recipeDao: StashMixRecipeDao,
    private val musicRepository: MusicRepository,
    private val downloadNetworkPreference: DownloadNetworkPreference,
    private val mixGenerator: MixGenerator,
    private val trackDao: TrackDao,
    @ApplicationContext private val context: Context,
) : ViewModel() {

    private val recipeId: Long? = savedStateHandle.get<Long>("recipeId")

    private val _uiState = MutableStateFlow(MixBuilderUiState(isEditing = recipeId != null))
    val uiState: StateFlow<MixBuilderUiState> = _uiState.asStateFlow()

    private val _saved = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    val saved = _saved.asSharedFlow()

    /** What the "Say it" line asked for last time it was read, so new words replace the old ones' picks. */
    private var said = SayIt.Read(emptyList(), emptyList())
    private var counting: Job? = null
    private var searching: Job? = null

    init {
        recipeId?.let { loadExisting(it) }
        loadTiles()
        loadEraAndFeelCovers()
        loadSeedSongs(SeedTab.MostPlayed)
    }

    /** Reads the songs a "sounds like" tab offers, the first time the tab is shown. */
    private fun loadSeedSongs(tab: SeedTab) {
        if (tab in _uiState.value.seedSongs) return
        viewModelScope.launch {
            val tracks = runCatching {
                when (tab) {
                    SeedTab.MostPlayed -> trackDao.getMostPlayed(SEED_CHOICES).first()
                    SeedTab.Recent -> trackDao.getRecentlyPlayed(SEED_CHOICES)
                    SeedTab.Liked -> {
                        val ids = trackDao.recentlyLikedIds(SEED_CHOICES)
                        val byId = trackDao.getByIds(ids).associateBy { it.id }
                        ids.mapNotNull { byId[it] }
                    }
                }
            }.getOrNull() ?: return@launch
            val songs = tracks.filter { it.artist.isNotBlank() && it.title.isNotBlank() }
                .map { SeedSong(it.artist, it.title, it.cover()) }
                .distinctBy { SongKey.of(it.artist, it.title) }
            _uiState.value = _uiState.value.copy(seedSongs = _uiState.value.seedSongs + (tab to songs))
        }
    }

    fun setSeedTab(tab: SeedTab) {
        _uiState.value = _uiState.value.copy(seedTab = tab)
        loadSeedSongs(tab)
    }

    /** Adds one of the listener's songs to "sounds like", or takes it out. At most [MixRecipeForm.MAX_SEEDS]. */
    fun toggleSeed(seed: Seed) = update { form ->
        val key = seed.songKey()
        val without = form.seeds.filterNot { it.songKey() == key }
        when {
            without.size < form.seeds.size -> form.copy(seeds = without)
            form.seeds.size >= MixRecipeForm.MAX_SEEDS -> form
            else -> form.copy(seeds = form.seeds + seed)
        }
    }

    /** Takes a pick out (its chip's remove), wherever it was picked from; never adds one. */
    fun removeSeed(seed: Seed) = update { form ->
        val key = seed.songKey()
        form.copy(seeds = form.seeds.filterNot { it.songKey() == key })
    }

    /**
     * The "Start from songs?" search box changed. The text is set before this returns (a text field that waits for
     * a coroutine drops keystrokes). The library is searched [SEARCH_AFTER_MS] after the last change, once
     * [MIN_SEARCH] characters are typed, for at most [SEARCH_RESULTS] songs (the limit is in the query: libraries of
     * tens of thousands of songs exist). The last answer stays on screen until the next one lands.
     */
    fun setSeedQuery(text: String) {
        searching?.cancel()
        val query = text.trim()
        if (query.length < MIN_SEARCH) {
            _uiState.value = _uiState.value.copy(seedQuery = text, seedResults = null)
            return
        }
        _uiState.value = _uiState.value.copy(seedQuery = text)
        searching = viewModelScope.launch {
            delay(SEARCH_AFTER_MS)
            val rows = try {
                musicRepository.searchSongCards(query, SEARCH_RESULTS).first()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                emptyList()
            }
            val songs = rows.map { SeedSong(it.artist, it.title, it.cover()) }.distinctBy { it.key }
            _uiState.value = _uiState.value.copy(seedResults = songs)
        }
    }

    private fun loadExisting(id: Long) {
        viewModelScope.launch {
            recipeDao.getById(id)?.let { r ->
                val form = MixRecipeForm.fromRecipe(r)
                _uiState.value = _uiState.value.copy(form = form, wasClassic = form.classic)
                recount()
            }
        }
    }

    /** The genres on the menu that the library has songs of, most songs first, each with a few covers. */
    private fun loadTiles() {
        viewModelScope.launch {
            val byGenre = runCatching { mixGenerator.libraryGenres(GenreCatalog.allGenres()) }.getOrNull() ?: return@launch
            val tiles = byGenre.entries.sortedByDescending { it.value.size }.take(TILES).map { (tag, songs) ->
                GenreTile(tag, songs.size, songs.mapNotNull { it.cover() }.distinct().take(TILE_COVERS))
            }
            _uiState.value = _uiState.value.copy(tiles = tiles, noLibrary = byGenre.isEmpty())
        }
    }

    /** Pictures for the feel and decade tiles: the covers of the listener's own songs that fit them. */
    private fun loadEraAndFeelCovers() {
        viewModelScope.launch {
            val moods = runCatching { mixGenerator.libraryMoods(MoodTagMap.ALL_MOODS) }.getOrNull()
                ?.mapValues { (_, songs) -> songs.mapNotNull { it.cover() }.distinct().take(COVERS_PER_TILE) }
                ?.filterValues { it.isNotEmpty() }
            val decades = runCatching { mixGenerator.libraryDecades(TilePalette.DECADE_STARTS) }.getOrNull()
                ?.mapValues { (_, songs) -> songs.mapNotNull { it.cover() }.distinct().take(COVERS_PER_TILE) }
                ?.filterValues { it.isNotEmpty() }
            _uiState.value = _uiState.value.copy(
                moodCovers = moods ?: _uiState.value.moodCovers,
                decadeCovers = decades ?: _uiState.value.decadeCovers,
            )
        }
    }

    private fun update(block: (MixRecipeForm) -> MixRecipeForm) {
        _uiState.value = _uiState.value.copy(form = block(_uiState.value.form))
        recount()
    }
    fun setName(name: String) { _uiState.value = _uiState.value.copy(form = _uiState.value.form.copy(name = name)) }
    fun toggleGenre(tag: String) = update { it.copy(genreTags = it.genreTags.toggle(tag).lastTwo()) }
    fun toggleMood(key: String) = update { it.copy(moodKeys = it.moodKeys.toggle(key)) }
    fun setEra(startYear: Int?, endYear: Int?) = update { it.copy(eraStartYear = startYear, eraEndYear = endYear) }
    fun setDiscoveryRatio(value: Float) = update { it.copy(discoveryRatio = value) }

    // -- The questions ------------------------------------------------------
    fun goTo(step: MixStep) { _uiState.value = _uiState.value.copy(step = step) }

    /** Next and Skip both move on: what was not picked stays out of the recipe. */
    fun next() { MixStep.entries.getOrNull(_uiState.value.step.ordinal + 1)?.let(::goTo) }

    /** Back to the previous question; false when already on the first (the screen should then close). */
    fun back(): Boolean {
        val previous = MixStep.entries.getOrNull(_uiState.value.step.ordinal - 1) ?: return false
        goTo(previous)
        return true
    }

    /**
     * A decade was tapped. The first tap picks it; a second decade stretches the years to reach it; a decade at
     * an end of the years comes off; the only decade picked, tapped again, takes the years out.
     */
    fun tapDecade(start: Int) = update { f ->
        val end = start + 9
        val a = f.eraStartYear
        val b = f.eraEndYear ?: a
        if (a == null || b == null) return@update f.copy(eraStartYear = start, eraEndYear = end)
        val whole = a % 10 == 0 && b % 10 == 9
        when {
            whole && a == start && b == end -> f.copy(eraStartYear = null, eraEndYear = null)
            whole && a == start -> f.copy(eraStartYear = start + 10)
            whole && b == end -> f.copy(eraEndYear = start - 1)
            start < a -> f.copy(eraStartYear = start)
            end > b -> f.copy(eraEndYear = end)
            else -> f.copy(eraStartYear = start, eraEndYear = end)
        }
    }
    fun setClassic(classic: Boolean) = update { it.copy(classic = classic) }

    /**
     * The "Say it" line changed: what the old words asked for comes out of the recipe and what the new ones ask
     * goes in. Picks made with the tiles and sliders stay. The state is set before this returns (a text field
     * that waits for a coroutine drops keystrokes).
     */
    fun setSay(text: String) {
        val read = SayIt.read(text)
        val before = said
        said = read
        var form = _uiState.value.form
        for (c in before.chips) {
            form = when (c) {
                is SayIt.Chip.Genre -> form.copy(genreTags = form.genreTags - c.tag)
                is SayIt.Chip.Mood -> form.copy(moodKeys = form.moodKeys - c.key)
                is SayIt.Chip.Years ->
                    if (form.eraStartYear == c.from && form.eraEndYear == c.to) form.copy(eraStartYear = null, eraEndYear = null) else form
                is SayIt.Chip.Artist -> form
            }
        }
        for (c in read.chips) {
            form = when (c) {
                is SayIt.Chip.Genre -> form.copy(genreTags = (form.genreTags + c.tag).lastTwo())
                is SayIt.Chip.Mood -> form.copy(moodKeys = form.moodKeys + c.key)
                is SayIt.Chip.Years -> form.copy(eraStartYear = c.from, eraEndYear = c.to)
                is SayIt.Chip.Artist -> form
            }
        }
        _uiState.value = _uiState.value.copy(say = text, unknown = read.unknown, form = form)
        recount()
    }

    /**
     * Two genres: songs that are both when the library has at least [ENOUGH_BOTH] of them, else the mix takes
     * turns between the two. Returns the songs counted and the way chosen. One genre or none: the plain count.
     */
    private suspend fun fitAndMode(form: MixRecipeForm): Pair<List<TrackEntity>, FitMode>? {
        val base = form.copy(classic = false)
        if (form.genreTags.size != 2) {
            val songs = runCatching { mixGenerator.fitsInLibrary(base.toRecipe(recipeId)) }.getOrNull() ?: return null
            return songs to FitMode.Plain
        }
        val both = runCatching { mixGenerator.fitsInLibrary(base.copy(blend = false).toRecipe(recipeId)) }.getOrNull()
            ?: return null
        if (both.size >= ENOUGH_BOTH) return both to FitMode.Both
        val turns = runCatching { mixGenerator.fitsInLibrary(base.copy(blend = true).toRecipe(recipeId)) }.getOrNull()
            ?: return both to FitMode.Both
        return turns to FitMode.Turns
    }

    /** Counts the library songs the recipe would take, a moment after the last change. */
    private fun recount() {
        counting?.cancel()
        val form = _uiState.value.form
        if (!form.isValid || form.classic) {
            _uiState.value = _uiState.value.copy(fit = null)
            return
        }
        counting = viewModelScope.launch {
            delay(COUNT_AFTER_MS)
            val (songs, mode) = fitAndMode(form) ?: return@launch
            val now = _uiState.value.form
            _uiState.value = _uiState.value.copy(
                // The way two genres are mixed follows the count: nobody is asked.
                form = if (mode != FitMode.Plain && now.genreTags == form.genreTags) now.copy(blend = mode == FitMode.Turns) else now,
                fit = LibraryFit(
                    count = songs.size,
                    covers = songs.mapNotNull { it.cover() }.distinct().take(DOCK_COVERS),
                    mode = mode,
                ),
            )
        }
    }

    fun save() {
        if (!_uiState.value.form.isValid) return
        viewModelScope.launch {
            // Settled here too, so a mix made before the count landed still gets the right way of mixing.
            var form = _uiState.value.form
            if (form.genreTags.size == 2 && !form.classic) {
                fitAndMode(form)?.let { (_, mode) -> form = form.copy(blend = mode == FitMode.Turns) }
            }
            val recipe = form.toRecipe(existingId = recipeId)
            val id = if (recipeId != null) { recipeDao.update(recipe); recipeId } else recipeDao.insert(recipe)
            // Fire-and-forget materialization + discovery. The refresh worker
            // materializes the playlist and FILLS the discovery queue, but it
            // does NOT drain it — so we must also kick StashDiscoveryWorker
            // (exactly what "Refresh this mix" does), otherwise a new mix only
            // populates whenever discovery next happens to run (the daily
            // schedule), which is why it "appeared broken" for minutes.
            // Guarded like StashMixRefreshWorker guards its own ArtBackfill
            // enqueue: a not-yet-initialized WorkManager (unit-test JVM) throws,
            // and that must never sink the save the user already committed.
            runCatching {
                StashMixRefreshWorker.enqueueOneTime(context, id)
                StashDiscoveryWorker.enqueueOneTime(context, downloadNetworkPreference.current())
            }
            _saved.tryEmit(Unit)
        }
    }

    private fun TrackEntity.cover(): String? = albumArtPath?.takeIf { it.isNotBlank() } ?: albumArtUrl?.takeIf { it.isNotBlank() }
    private fun SongCardRow.cover(): String? = albumArtPath?.takeIf { it.isNotBlank() } ?: albumArtUrl?.takeIf { it.isNotBlank() }

    private fun <T> Set<T>.toggle(item: T): Set<T> =
        if (contains(item)) this - item else this + item

    /** A mix is one genre or two: a third pick takes the place of the first. */
    private fun Set<String>.lastTwo(): Set<String> = if (size <= MAX_GENRES) this else toList().takeLast(MAX_GENRES).toSet()

    private companion object {
        const val MAX_GENRES = 2
        const val TILES = 8
        const val TILE_COVERS = 4
        const val DOCK_COVERS = 5
        const val COVERS_PER_TILE = 4
        const val COUNT_AFTER_MS = 250L
        const val SEED_CHOICES = 9

        /** The seed search: wait this long after the last keystroke, need this many characters, show at most this many. */
        const val SEARCH_AFTER_MS = 250L
        const val MIN_SEARCH = 2
        const val SEARCH_RESULTS = 20

        /** Fewest songs that are both genres for "both"; fewer and the mix takes turns. */
        const val ENOUGH_BOTH = 8
    }
}
