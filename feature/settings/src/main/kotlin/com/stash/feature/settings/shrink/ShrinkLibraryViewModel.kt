package com.stash.feature.settings.shrink

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.stash.core.data.db.dao.TrackDao
import com.stash.core.media.output.HiResOutputController
import com.stash.core.model.DownloadMode
import com.stash.data.download.files.LibrarySizeHolder
import com.stash.data.download.lossless.LosslessQualityTier
import com.stash.data.download.lossless.LosslessSourcePreferences
import com.stash.data.download.shrink.LibraryShrinker
import com.stash.data.download.shrink.ShrinkLevel
import com.stash.data.download.shrink.ShrinkPlan
import com.stash.data.download.shrink.ShrinkPlans
import com.stash.data.download.shrink.ShrinkRun
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import javax.inject.Inject

/** What is on screen: the levels to pick from, or the run. */
data class ShrinkUiState(
    /** Null until the library has been read. */
    val plans: ShrinkPlans? = null,
    val level: ShrinkLevel = ShrinkLevel.KHZ_48,
    /** The level the plugged-in USB DAC asks for; null without one, or when it plays everything. */
    val dacLevel: ShrinkLevel? = null,
    val run: ShrinkRun? = null,
    /** The song being worked on. */
    val now: String? = null,
    /** Whether new downloads can be told to come in at [level] too: they are FLAC, and don't already. */
    val offersNewDownloads: Boolean = false,
) {
    val plan: ShrinkPlan? get() = plans?.get(level)
}

/** The places of a run of [songs] songs that are on its wall of covers: all of them, or every so many-th of a big run. */
internal fun wallOf(songs: Int): List<Int> {
    val tiles = songs.coerceAtMost(MOST_TILES)
    return List(tiles) { (it.toLong() * songs / tiles).toInt() }
}

private const val MOST_TILES = 204

@HiltViewModel
class ShrinkLibraryViewModel @Inject constructor(
    private val shrinker: LibraryShrinker,
    private val trackDao: TrackDao,
    private val prefs: LosslessSourcePreferences,
    private val sizes: LibrarySizeHolder,
    private val saved: SavedStateHandle,
    output: HiResOutputController,
) : ViewModel() {

    private val plans = MutableStateFlow<ShrinkPlans?>(null)
    private val picked: StateFlow<String?> = saved.getStateFlow(PICKED, null)

    private val _runCovers = MutableStateFlow<Map<Long, String?>>(emptyMap())

    /** The covers on the run's wall, by song. */
    val runCovers: StateFlow<Map<Long, String?>> = _runCovers

    /** What new downloads come in as now: a level, or null when it is none of them (or they aren't FLAC). */
    private data class NewDownloads(val flac: Boolean, val level: ShrinkLevel?)

    private val newDownloads = combine(prefs.downloadMode, prefs.rateCeiling, prefs.smallerDownloads) { mode, tier, smaller ->
        NewDownloads(
            flac = mode == DownloadMode.LOSSLESS,
            level = ShrinkLevel.of(smaller?.level) ?: ShrinkLevel.entries.firstOrNull { it.tier == tier && tier != LosslessQualityTier.MAX },
        )
    }

    val state: StateFlow<ShrinkUiState> = combine(
        // What is on the disk, as "Storage used" says it; the rows alone know less of an old library.
        combine(plans, sizes.size) { plans, size -> plans?.run { copy(libraryBytes = maxOf(libraryBytes, size.totalBytes)) } }
            .let { combine(it, picked, output.dacRates, ::Triple) },
        shrinker.run,
        shrinker.now.map { id -> id?.let { trackDao.getById(it)?.title } },
        newDownloads,
    ) { (plans, picked, dac), run, now, new ->
        val dacLevel = dac?.let { ShrinkLevel.forDac(it.maxRateHz) }
        val level = ShrinkLevel.of(picked) ?: firstLevel(plans, dacLevel)
        ShrinkUiState(plans, level, dacLevel, run, now, offersNewDownloads = new.flac && new.level != level)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), ShrinkUiState())

    init {
        viewModelScope.launch { shrinker.load() }
        viewModelScope.launch {
            // Read again whenever a run is over or put away: the songs are other sizes then.
            shrinker.run.map { it?.phase }.distinctUntilChanged().collect { phase ->
                if (phase != null && phase != ShrinkRun.Phase.DONE) return@collect
                val read = shrinker.plans()
                // So that the total doesn't change under the listener's eyes a moment after the page opened.
                withTimeoutOrNull(WALK_MS) { sizes.size.first { it.totalBytes > 0 } }
                plans.value = read
            }
        }
        viewModelScope.launch {
            shrinker.run.map { it?.songs }.distinctUntilChanged().collect { ids ->
                _runCovers.value = if (ids == null) emptyMap() else {
                    trackDao.getByIds(wallOf(ids.size).map { ids[it] }).associate { it.id to (it.albumArtPath ?: it.albumArtUrl) }
                }
            }
        }
    }

    fun pick(level: ShrinkLevel) {
        saved[PICKED] = level.name
    }

    fun shrink(newDownloadsToo: Boolean) {
        val now = state.value
        val plan = now.plan ?: return
        viewModelScope.launch {
            if (newDownloadsToo) shrinker.useForNewDownloads(plan.level)
            shrinker.start(plan, now.plans?.libraryBytes ?: 0)
        }
    }

    fun pause() { viewModelScope.launch { shrinker.pause() } }
    fun carryOn() { viewModelScope.launch { shrinker.carryOn() } }
    fun stop() { viewModelScope.launch { shrinker.stop() } }
    fun putAway() { viewModelScope.launch { shrinker.putAway() } }

    companion object {
        private const val PICKED = "level"
        private const val WALK_MS = 1_500L

        /** What is picked before the listener does: what their DAC asks for, else 48 kHz, where that gives something back. */
        internal fun firstLevel(plans: ShrinkPlans?, dac: ShrinkLevel?): ShrinkLevel {
            val first = listOfNotNull(dac, ShrinkLevel.KHZ_48) + ShrinkLevel.entries
            return first.firstOrNull { plans == null || plans[it].songs.isNotEmpty() } ?: first.first()
        }
    }
}

/** The row in Library & Storage: how far a run is, when there is one. */
@HiltViewModel
class ShrinkRowViewModel @Inject constructor(shrinker: LibraryShrinker) : ViewModel() {
    val run: StateFlow<ShrinkRun?> = shrinker.run

    init {
        viewModelScope.launch { shrinker.load() }
    }
}
