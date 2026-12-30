package com.stash.feature.library.mixbuilder

import androidx.annotation.StringRes
import com.stash.core.data.mix.GenreCatalog
import com.stash.core.data.mix.MixRecipeForm
import com.stash.core.data.mix.MixSlots
import com.stash.core.data.mix.MoodTagMap
import com.stash.core.data.mix.v2.Seed
import com.stash.core.data.recs.SongKey
import com.stash.feature.library.R

/** A genre the library has songs of: its picture tile. [covers] are art paths or URLs of a few of those songs. */
data class GenreTile(val tag: String, val songs: Int, val covers: List<String>)

/** Where the songs offered under "Sounds like these songs" come from. */
enum class SeedTab(@param:StringRes val labelRes: Int) {
    MostPlayed(R.string.mix_builder_tab_most_played), Recent(R.string.mix_builder_tab_recent), Liked(R.string.mix_builder_tab_liked)
}

/** One of the listener's songs offered as a "sounds like" pick. */
data class SeedSong(val artist: String, val title: String, val cover: String?) {
    val seed: Seed get() = Seed(artist, title)

    /** The loose key picking compares ([songKey]): a card is picked when a pick has the same key. */
    val key: String = SongKey.of(artist, title)
}

/** One song for comparing picks: "Song", "SONG" and "Song (Remastered)" by the same artist are one pick. */
internal fun Seed.songKey(): String = SongKey.of(artist, title)

/** How two genres are mixed: decided by Stash from how many songs are both. */
enum class FitMode { Plain, Both, Turns }

/** What the library has for the recipe so far: counted on the phone as the recipe changes. */
data class LibraryFit(val count: Int, val covers: List<String>, val mode: FitMode = FitMode.Plain)

/** The four questions, in the order they are asked. */
enum class MixStep(@param:StringRes val labelRes: Int) {
    Genre(R.string.mix_builder_step_genre), Feel(R.string.mix_builder_step_feel), When(R.string.mix_builder_step_when), Songs(R.string.mix_builder_step_songs)
}

/** One of the listener's artists, in the list to leave some out of a mix. */
data class LibraryArtist(val name: String, val image: String?)

/** A song of the mix just made. [isNew]: found for it, not one of the listener's. */
data class MadeSong(val id: Long, val title: String, val artist: String, val cover: String?, val isNew: Boolean)

/**
 * The mix just made, while its songs come in: the listener's own at once, the found ones after them, in the order they came.
 * [done]: nothing more is being looked for, so it is as long as it will get today.
 */
data class MadeMix(
    val recipeId: Long,
    val name: String,
    val moods: List<String>,
    val length: Int,
    val playlistId: Long? = null,
    val songs: List<MadeSong> = emptyList(),
    /** Nothing looks for its songs any more. */
    val done: Boolean = false,
    /** Made without a connection: it has the listener's own songs, and Stash looks for the new ones once there is one. */
    val waits: Boolean = false,
    /** What plays now is this mix: what the page's button pauses. */
    val current: Boolean = false,
    val playing: Boolean = false,
    /** The song playing, when it is this mix's. */
    val now: String? = null,
) {
    /**
     * It says what it is, and counts no longer: nothing looks for more, or it is as long as it was asked to be. The search goes on for
     * minutes after that, for the songs of its later days; what it still finds takes places in the mix and makes it no longer.
     */
    val ready: Boolean get() = done || (!waits && songs.size >= length)

    /** Songs there will be, as far as is known. */
    val size: Int get() = if (done) songs.size else maxOf(length, songs.size)
    val fresh: Int get() = songs.count { it.isNew }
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
    /** The question on screen. */
    val step: MixStep = MixStep.Genre,
    /** What is typed in the "Start from songs?" search box; while it has text, results take the tabs' place. */
    val seedQuery: String = "",
    /** The listener's songs that match [seedQuery], once searched; null before the first answer, or with too little typed. */
    val seedResults: List<SeedSong>? = null,
    /** The listener's artists, most songs first, once the list to leave some out of was opened. */
    val artists: List<LibraryArtist> = emptyList(),
    /** The mix just made; its page takes the questions' place. */
    val made: MadeMix? = null,
) {
    val canSave: Boolean get() = form.isValid

    /** True when [MixRecipeForm.MAX_SEEDS] songs are picked: one must come out before another goes in. */
    val seedsFull: Boolean get() = form.seeds.size >= MixRecipeForm.MAX_SEEDS

    /** The picks' keys, the same ones picking compares: a card is picked when its [SeedSong.key] is here. */
    val pickedKeys: Set<String> get() = form.seeds.mapTo(HashSet()) { it.songKey() }

    /**
     * How many of the mix's songs the listener has: the colored grooves of its record. The rest it still has to find.
     */
    val lit: Int
        get() {
            val fits = fit?.count ?: 0
            val own = MixSlots.of(form.toRecipe(null)).library
            return minOf(fits, own)
        }

    /** The covers the record takes its colors from: the picked songs', then what fits; the library's own while nothing is picked. */
    val recordCovers: List<String>
        get() {
            val offered = (seedSongs.values.flatten() + seedResults.orEmpty()).associateBy { it.key }
            val seeds = form.seeds.mapNotNull { offered[it.songKey()]?.cover }
            return (seeds + fit?.covers.orEmpty()).distinct().ifEmpty { tiles.mapNotNull { it.covers.firstOrNull() } }
        }
}
