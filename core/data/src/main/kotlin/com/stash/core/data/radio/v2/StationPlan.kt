package com.stash.core.data.radio.v2

import com.stash.core.data.recs.ArtistKey
import kotlin.math.sqrt
import kotlin.random.Random

/**
 * How far a station reaches from what it started from: the "How far from it" choice on the Start a radio sheet.
 *
 * [ranks] are places in Last.fm's similar-artist list once the seeds' families are taken out. Measured on 12-04:
 * v1 took ranks 1-6 for its first 30 songs and never passed 20, and the songs the owner liked best (positions
 * 30-80) came from ranks 7-19. [songs] is how deep into each artist's top songs a pick may go.
 */
enum class RadioDepth(val key: String, val ranks: IntRange, val songs: Int) {
    CLOSE("close", 1..12, 10),
    MIXED("mixed", 4..40, 25),
    FAR("far", 15..100, 50);

    /** How much a neighbour at [rank] counts: Mixed leans on its middle, the others count their band evenly. */
    fun bandWeight(rank: Int, widenedBy: Int): Double {
        if (rank < ranks.first || rank > ranks.last + widenedBy) return 0.0
        if (rank > ranks.last) return 0.5 // reached only once the station has widened
        return if (this == MIXED && (rank < 6 || rank > 25)) 0.6 else 1.0
    }

    /** The chance weight of an artist's song at [index] (0 = its best known) among its first [songs]. */
    fun songWeight(index: Int): Double = when (this) {
        CLOSE -> 1.0 / (1 + index / 4.0)
        MIXED -> 1.0 / (1 + index / 10.0)
        FAR -> (index + 5) / 50.0 // the lesser known, the likelier
    }

    companion object {
        val DEFAULT = MIXED
        fun fromKey(key: String?): RadioDepth = entries.firstOrNull { it.key == key } ?: DEFAULT
    }
}

/** A neighbour of one seed, in Last.fm's order. */
data class Neighbour(val name: String, val match: Float)

/** One seed artist's neighbours, and how much the seed counts (a seed with several songs in a playlist counts more). */
data class SeedNeighbours(val seed: String, val weight: Double, val neighbours: List<Neighbour>)

/** A candidate artist for a station, with the seeds it sits near. */
data class StationArtist(val name: String, val key: String, val score: Double, val near: Set<String>)

/**
 * Ranks the artists a station draws on. Pure: the network is the engine's business.
 *
 * - **Families out first:** a neighbour in any seed's family is the seed under another name (MF DOOM's top 4
 *   are his own aliases), so it is removed before ranks are counted, and the band starts after it.
 * - **Near several seeds leads:** a seed's contribution is weight × √match × the band's weight, summed over the
 *   seeds, then × (1 + 0.5 per extra seed it is near). So a station from five songs sounds like the five together,
 *   not like five stations taking turns.
 * - **A new order each day:** each score is jittered ±30% by [shuffleSeed] (the station and the date), so the same
 *   station opens differently tomorrow but the same all day.
 */
object StationPlan {

    fun rank(
        seeds: List<SeedNeighbours>,
        isFamily: (String) -> Boolean,
        depth: RadioDepth,
        shuffleSeed: Long,
        widenedBy: Int = 0,
        penalty: (String) -> Double = { 1.0 },
    ): List<StationArtist> {
        val sum = HashMap<String, Double>()
        val near = HashMap<String, MutableSet<String>>()
        val names = HashMap<String, String>()
        for (s in seeds) {
            // A short list (a lesser-known artist, or one filled from YouTube or tags) has no famous end to reach past:
            // all of it counts, whatever the depth, or Far out would leave it almost nothing.
            val short = s.neighbours.size < SHORT_LIST
            var rank = 0
            for (n in s.neighbours) {
                if (isFamily(n.name)) continue
                rank++
                val band = if (short) 1.0 else depth.bandWeight(rank, widenedBy)
                if (band == 0.0) continue
                val key = ArtistKey.of(n.name)
                if (key.isEmpty()) continue
                sum[key] = (sum[key] ?: 0.0) + s.weight * sqrt(n.match.coerceAtLeast(0.01f).toDouble()) * band
                near.getOrPut(key) { linkedSetOf() } += s.seed
                names.putIfAbsent(key, n.name)
            }
        }
        return sum.map { (key, base) ->
            val nearSeeds = near.getValue(key)
            val jitter = 0.7 + 0.6 * Random(shuffleSeed xor key.hashCode().toLong()).nextDouble()
            StationArtist(names.getValue(key), key, base * (1 + 0.5 * (nearSeeds.size - 1)) * jitter * penalty(key), nearSeeds)
        }.filter { it.score > 0.0 }.sortedByDescending { it.score }
    }

    /**
     * Whether place [position] (0-based) in a station is the seeds' turn. The first song is the seed's own; then the
     * seeds get 1 place in 6 in the first 12 and 1 in 10 after. v1 gave them every other place.
     */
    fun isSeedSlot(position: Int): Boolean = when {
        position == 0 -> true
        position < OPENING -> position % 6 == 0
        else -> (position - OPENING) % 10 == 4
    }

    /** Below this many neighbours a seed's list is used whole (see [rank]). */
    const val SHORT_LIST = 40

    /** The opening: the first songs, where variety is judged. */
    const val OPENING = 12

    /** One artist can't come back within this many songs. */
    const val ARTIST_GAP = 8

    /** One family (Madvillain after Viktor Vaughn) can't come back within this many songs. */
    const val FAMILY_GAP = 4

    /** Picks one of [weights]' indexes by weight with [random]; -1 when all are zero. */
    fun pick(weights: List<Double>, random: Random): Int {
        val total = weights.sum()
        if (total <= 0.0) return -1
        var r = random.nextDouble() * total
        for ((i, w) in weights.withIndex()) {
            r -= w
            if (r < 0) return i
        }
        return weights.indexOfLast { it > 0.0 }
    }
}
