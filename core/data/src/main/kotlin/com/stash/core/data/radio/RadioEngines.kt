package com.stash.core.data.radio

import android.util.Log
import com.stash.core.data.library.RenamedSongs
import com.stash.core.data.prefs.RadioEnginePreference
import com.stash.core.model.Track
import kotlinx.coroutines.CancellationException
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Picks the engine a station comes from, and is the only place that decides.
 *
 * Two rules keep a second engine from ever being worse than none. A chosen engine that
 * isn't bound (a build without the extension) is simply absent, so the Stash engine takes
 * over. And a chosen engine that is bound but can't serve — no linked account, a cookie
 * that has since died, a response YouTube changed shape under us — falls back the same
 * way, because the alternative is the listener seeing "couldn't find similar songs" for a
 * station the app can still build perfectly well on its own.
 *
 * A song the listener renamed (Edit details) starts the station it always did: the engines are asked by the names it came with
 * ([RenamedSongs]), and by the listener's only when those lead nowhere. Whoever starts a station never sees that: the seed's
 * own place in it is the library's row, under the listener's names.
 */
@Singleton
class RadioEngines @Inject constructor(
    engines: Set<@JvmSuppressWildcards RadioEngine>,
    private val preference: RadioEnginePreference,
    private val renamedSongs: RenamedSongs? = null,
) {

    private val byId: Map<RadioEngineId, RadioEngine> = engines.associateBy { it.id }

    fun of(id: RadioEngineId): RadioEngine? = byId[id]

    /** Every engine this build has, in a stable order for a settings list. */
    fun all(): List<RadioEngine> = RadioEngineId.entries.mapNotNull(byId::get)

    /** The engine a station will be built with right now: the chosen one when it can serve, else Stash's. */
    suspend fun active(): RadioEngine = engineToServe() ?: error(NO_ENGINE)

    /**
     * A station's first batch, with the fallback applied to the *attempt* rather than to the
     * choice: the chosen engine is tried, and the Stash engine builds the station only if
     * that came back empty or threw.
     *
     * This is the difference that matters in the field. `available()` can only answer what is
     * knowable before the call — an account is linked — and a linked account whose cookie has
     * since expired, or a `/next` answer that no longer parses, is only discovered by asking.
     * Without this, both of those read to the listener as "this song has nothing similar",
     * which is a lie the app has no way to walk back.
     */
    suspend fun start(seed: RadioSeed): Pair<RadioStation, List<Track>> {
        val renamed = renamedIn(seed)
        if (renamed.isEmpty()) return build(seed)
        renamed.forEach { Log.d(TAG, "'${it.row.title}' starts a station as '${it.cameAs.title}' by ${it.cameAs.artist}") }
        val (station, first) = build(seed.asItCame(renamed))
        if (first.isEmpty()) return build(seed)
        val named = object : RadioStation {
            override suspend fun nextBatch(): List<Track> = station.nextBatch().map { it.asNamed(renamed) }
        }
        return named to first.map { it.asNamed(renamed) }
    }

    private suspend fun build(seed: RadioSeed): Pair<RadioStation, List<Track>> {
        val primary = engineToServe()
        if (primary == null) {
            // Nothing bound at all: the Stash engine is meant to always be there, so say so.
            error(NO_ENGINE)
        }
        val attempted = attempt { primary.start(seed) }
        if (attempted != null && attempted.second.isNotEmpty()) return attempted

        // Stash's own engines next, the current one first: a miss in v2 (a seed it can't place) is worth
        // asking Classic about before telling the listener there is nothing similar.
        for (id in BUILT_IN) {
            if (id == primary.id) continue
            val fallback = of(id) ?: continue
            val found = attempt { fallback.start(seed) }
            if (found != null && found.second.isNotEmpty()) return found
        }
        return attempted ?: (emptyStation() to emptyList())
    }

    /**
     * The station [seed] would start, for the Start a radio sheet; null when the engine in use can't show one
     * (Stash Classic, YouTube Music) or the lookup failed. [start] with the same seed then plays that station.
     */
    suspend fun preview(seed: RadioSeed): RadioPreview? =
        (engineToServe() as? RadioPreviewer)?.let { engine -> attempt { engine.preview(seed.asItCame(renamedIn(seed))) } }

    /** Whether the engine in use can preview a station and reach near or far (the sheet's tiles and First up). */
    suspend fun canPreview(): Boolean = engineToServe() is RadioPreviewer

    /** The engine that should build a station now, or null when nothing is bound. */
    private suspend fun engineToServe(): RadioEngine? {
        val chosen = of(preference.current())
        if (chosen != null && attempt { chosen.available() } == true) return chosen
        return BUILT_IN.firstNotNullOfOrNull(::of) ?: chosen
    }

    /** The songs of [seed] that the listener renamed. */
    private suspend fun renamedIn(seed: RadioSeed): List<RenamedSongs.Renamed> {
        val songs = when (seed) {
            is RadioSeed.Artist -> return emptyList()
            is RadioSeed.Song -> listOf(seed)
            is RadioSeed.Many -> seed.songs
        }
        return attempt { renamedSongs?.all() }.orEmpty().filter { r -> songs.any { r.isCalled(it.title, it.artist, it.ytVideoId) } }
    }

    private fun RadioSeed.asItCame(renamed: List<RenamedSongs.Renamed>): RadioSeed = when (this) {
        is RadioSeed.Artist -> this
        is RadioSeed.Song -> songAsItCame(this, renamed)
        is RadioSeed.Many -> copy(songs = songs.map { songAsItCame(it, renamed) })
    }

    private fun songAsItCame(song: RadioSeed.Song, renamed: List<RenamedSongs.Renamed>): RadioSeed.Song =
        renamed.firstOrNull { it.isCalled(song.title, song.artist, song.ytVideoId) }
            ?.let { song.copy(title = it.cameAs.title, artist = it.cameAs.artist) } ?: song

    /** A station's song that is one of its seeds, as the library has it: found again by its row, and called what the listener calls it. */
    private fun Track.asNamed(renamed: List<RenamedSongs.Renamed>): Track {
        val row = renamed.firstOrNull { it.wasCalled(title, artist, youtubeId) }?.row ?: return this
        return copy(id = row.id, title = row.title, artist = row.artist, albumArtUrl = row.albumArtUrl ?: albumArtUrl, albumArtPath = row.albumArtPath)
    }

    /**
     * [block], with a failure read as "no answer" — except cancellation, which must never be
     * swallowed: a station being abandoned (the listener started something else) is not a
     * reason to build one anyway.
     */
    private suspend inline fun <T> attempt(block: () -> T): T? = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        null
    }

    private fun emptyStation(): RadioStation = object : RadioStation {
        override suspend fun nextBatch(): List<Track> = emptyList()
    }

    companion object {
        /**
         * One engine, no store. Hand-built players and test fixtures use this so a
         * station test keeps driving `RadioStationGenerator` exactly as before.
         */
        fun single(engine: RadioEngine): RadioEngines =
            RadioEngines(setOf(engine), RadioEnginePreference.Stash)

        private const val TAG = "RadioEngines"

        private const val NO_ENGINE = "No radio engine is bound: the Stash engine must always be in the graph"

        /** Stash's own engines, the current one first: the fallback when the chosen one can't serve. */
        private val BUILT_IN = listOf(RadioEngineId.STASH, RadioEngineId.CLASSIC)
    }
}
