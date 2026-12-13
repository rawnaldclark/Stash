package com.stash.core.data.radio.v2

import com.stash.core.data.radio.RadioSeed
import com.stash.core.data.recs.SongKey
import com.stash.core.model.Track
import kotlin.random.Random

/**
 * A playlist as the seeds of a station (recommendations v2).
 *
 * A station is told apart by a few dozen songs, not five hundred, so a long playlist is cut to [LIMIT]. Which
 * songs matters: the first 25 of a playlist are whatever was added first. So the cut takes
 *
 * 1. the songs the listener likes or plays most ([FAVOURITES] of them, liked ones first),
 * 2. then the latest additions ([RECENT] of them),
 * 3. then an even spread over what is left, so every part of a long playlist is heard from.
 *
 * Pure: the caller reads the playlist.
 */
object PlaylistSeeds {

    const val LIMIT = 25
    const val FAVOURITES = 10
    const val RECENT = 8

    /** Up to [limit] of [tracks], in the order above; a song listed twice in the playlist counts once. */
    fun pick(tracks: List<Track>, random: Random, limit: Int = LIMIT): List<Track> {
        val songs = tracks.filter { it.title.isNotBlank() && it.artist.isNotBlank() }
            .distinctBy { SongKey.of(it.artist, it.title) }
        if (songs.size <= limit) return songs

        val picked = LinkedHashSet<Track>()
        val favourites = (FAVOURITES * limit / LIMIT).coerceAtLeast(1)
        val recent = (RECENT * limit / LIMIT).coerceAtLeast(1)
        // Liked first, then the most played. A song never played and not liked is not a favourite.
        songs.filter { it.liked || it.playCount > 0 }
            .sortedWith(compareByDescending<Track> { it.liked }.thenByDescending { it.playCount })
            .take(favourites)
            .forEach(picked::add)
        songs.sortedByDescending { it.dateAdded }.filter { it !in picked }.take(recent).forEach(picked::add)
        // The rest in equal steps through the playlist, each from a random place within its step.
        val rest = songs.filter { it !in picked }
        val want = limit - picked.size
        if (want > 0 && rest.isNotEmpty()) {
            val step = rest.size.toDouble() / want
            for (i in 0 until want) {
                val from = (i * step).toInt()
                val until = ((i + 1) * step).toInt().coerceIn(from + 1, rest.size)
                picked += rest[random.nextInt(from, until)]
            }
        }
        return picked.toList()
    }

    /** [tracks] cut by [pick], as the seed of a station named [label] (the playlist's name). */
    fun seed(tracks: List<Track>, label: String, random: Random): RadioSeed.Many? {
        val songs = pick(tracks, random).map { RadioSeed.Song(title = it.title, artist = it.artist, ytVideoId = it.youtubeId) }
        return if (songs.isEmpty()) null else RadioSeed.Many(songs = songs, label = label)
    }

    private val Track.liked: Boolean
        get() = stashLikedAt != null || spotifySavedAt != null || ytMusicSavedAt != null || lastFmLovedAt != null
}
