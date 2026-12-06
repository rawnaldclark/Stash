package com.stash.core.data.radio.v2

import com.stash.core.model.Track
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class PlaylistSeedsTest {

    private fun song(n: Int, liked: Boolean = false, plays: Int = 0, added: Long = n.toLong()) = Track(
        id = n.toLong(), title = "Song $n", artist = "Band $n", youtubeId = "v$n",
        stashLikedAt = if (liked) 1L else null, playCount = plays, dateAdded = added,
    )

    @Test fun `a short playlist is taken whole, in its order`() {
        val playlist = (1..12).map { song(it) }
        assertEquals(playlist, PlaylistSeeds.pick(playlist, Random(1)))
    }

    @Test fun `a song listed twice counts once`() {
        val playlist = listOf(song(1), song(2), song(1).copy(id = 99))
        assertEquals(listOf("Song 1", "Song 2"), PlaylistSeeds.pick(playlist, Random(1)).map { it.title })
    }

    @Test fun `a long playlist gives 25, liked and most played first, then the newest`() {
        // 500 songs: 3 liked, 20 played, added in order (the highest number is the newest).
        val playlist = (1..500).map { n ->
            song(n, liked = n in setOf(40, 41, 42), plays = if (n in 100..119) n else 0)
        }
        val picked = PlaylistSeeds.pick(playlist, Random(7))
        assertEquals(PlaylistSeeds.LIMIT, picked.size)
        assertEquals(picked.size, picked.toSet().size)
        // The 3 liked lead, then the 7 most played.
        assertEquals(setOf("Song 40", "Song 41", "Song 42"), picked.take(3).map { it.title }.toSet())
        assertEquals((113..119).map { "Song $it" }.toSet(), picked.subList(3, 10).map { it.title }.toSet())
        // Then the 8 latest additions.
        assertEquals((493..500).map { "Song $it" }.toSet(), picked.subList(10, 18).map { it.title }.toSet())
    }

    @Test fun `the rest is spread over the whole playlist, not its start`() {
        val playlist = (1..500).map { song(it) }
        val spread = PlaylistSeeds.pick(playlist, Random(3)).drop(PlaylistSeeds.RECENT).map { it.id }
        assertEquals(PlaylistSeeds.LIMIT - PlaylistSeeds.RECENT, spread.size)
        // 17 picks over 492 songs: one from each stretch of about 29, so every fifth of the playlist is heard from.
        for (fifth in 0 until 5) assertTrue(spread.any { it in (fifth * 100 + 1)..(fifth * 100 + 100) })
        assertEquals(spread.sorted(), spread)
    }

    @Test fun `the pick is the same for the same day's seed`() {
        val playlist = (1..300).map { song(it) }
        assertEquals(PlaylistSeeds.pick(playlist, Random(11)), PlaylistSeeds.pick(playlist, Random(11)))
    }

    @Test fun `a playlist becomes a station named after it`() {
        val seed = PlaylistSeeds.seed((1..40).map { song(it) }, "Road trip", Random(1))!!
        assertEquals("Road trip", seed.label)
        assertEquals(PlaylistSeeds.LIMIT, seed.songs.size)
        assertTrue(seed.songs.all { it.ytVideoId != null })
        assertNull(PlaylistSeeds.seed(emptyList(), "Empty", Random(1)))
    }
}
