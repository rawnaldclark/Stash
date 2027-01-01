package com.stash.core.data.mix

import com.stash.core.data.db.entity.StashMixRecipeEntity
import com.stash.core.data.mix.v2.MixPicks
import com.stash.core.data.recs.ArtistKey

/**
 * The artists a listener wants left out of a mix or a playlist. A credit is out when any name in it is ("Drake & Future" is out
 * with Future), in any spelling ([ArtistKey]). Unlike [ArtistKey.creditKeys] a plain "&" splits a credit too: here half a name too
 * many leaves out one song, and one too few plays someone the listener said no to.
 */
class LeftOut(artists: Collection<String>) {
    private val keys: Set<String> = artists.mapNotNullTo(HashSet()) { ArtistKey.of(it).ifEmpty { null } }

    val isEmpty: Boolean get() = keys.isEmpty()

    operator fun contains(credit: String): Boolean = keys.isNotEmpty() &&
        (ArtistKey.creditKeys(credit).any { it in keys } || credit.split(AND).any { ArtistKey.of(it) in keys })

    /** [songs] without theirs. Hands the same list back when nobody is left out. */
    fun <T> keep(songs: List<T>, artist: (T) -> String): List<T> = if (keys.isEmpty()) songs else songs.filter { artist(it) !in this }

    companion object {
        private val AND = Regex("""\s+(?:&|and|\+)\s+""", RegexOption.IGNORE_CASE)

        fun of(recipe: StashMixRecipeEntity) = LeftOut(MixPicks.leaveOutOf(recipe.leaveOutJson))
    }
}
