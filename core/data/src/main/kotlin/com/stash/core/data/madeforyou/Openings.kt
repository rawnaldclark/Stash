package com.stash.core.data.madeforyou

import com.stash.core.data.db.dao.ListeningSummaryDao
import com.stash.core.data.db.dao.ListeningSummaryDao.Song
import com.stash.core.data.genre.WeightedGenreCodec
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import javax.inject.Inject
import javax.inject.Singleton

/**
 * A way to start a playlist, in the listener's own words. [songs] are what it is about: they go with the request when the
 * listener asks with these words, so "what I play after midnight" is just that and not a guess.
 */
data class Opening(val words: String, val cover: String?, val songs: List<WireSong>)

/** The kinds of openings there are. Stash Bot's page has the words for each, in the listener's language. */
enum class OpeningKind { AfterMidnight, LikedNeverPlayed, Untouched, LikedAndForgotten, LikeOnRepeat }

/** What an opening of [kind] says; [genre] and [since] are for [OpeningKind.Untouched] and empty otherwise. */
fun interface OpeningWords {
    fun of(kind: OpeningKind, genre: String, since: String): String
}

/**
 * Up to three openings for Stash Bot's line, worked out on this phone from what the listener plays, so nobody starts at an empty
 * box. Reading them asks no server anything. As in the summary, songs in the listener's own cloud storage are none of them.
 */
@Singleton
class Openings @Inject constructor(private val dao: ListeningSummaryDao) {

    suspend fun read(now: Long = System.currentTimeMillis(), say: OpeningWords): List<Opening> {
        val used = HashSet<String>()
        val out = ArrayList<Opening>(SHOWN)
        fun offer(kind: OpeningKind, songs: List<Song>, atLeast: Int, genre: String = "", since: String = "") {
            val clean = songs.filter { ListeningSummary.clean(it.title) && ListeningSummary.clean(it.artist) }
            if (out.size >= SHOWN || clean.size < atLeast) return
            // Each its own picture: the first cover the others don't show.
            val covers = clean.mapNotNull { it.artPath?.takeIf(String::isNotBlank) ?: it.artUrl?.takeIf(String::isNotBlank) }
            val cover = covers.firstOrNull(used::add) ?: covers.firstOrNull()
            out += Opening(say.of(kind, genre, since), cover, clean.take(SONGS).map { WireSong(it.title, it.artist, fromLibrary = true, trackId = it.id) })
        }
        offer(OpeningKind.AfterMidnight, dao.songsPlayedInHours(0, 5, now - 180 * DAY, 60), atLeast = 6)
        offer(OpeningKind.LikedNeverPlayed, dao.likedNeverPlayed(300).shuffled(), atLeast = 8)
        quiet(now)?.let { offer(OpeningKind.Untouched, it.songs, atLeast = 4, it.genre, it.since) }
        if (out.size < SHOWN) offer(OpeningKind.LikedAndForgotten, dao.likedNotPlayedSince(now - 90 * DAY, 60), atLeast = 8)
        if (out.size < SHOWN) offer(OpeningKind.LikeOnRepeat, dao.songsByPlays(now - 30 * DAY, 3, 30), atLeast = 5)
        return out
    }

    private class Quiet(val genre: String, val since: String, val songs: List<Song>)

    /** A genre the listener played a lot and nothing of lately, with its songs: "Soul I haven't touched since August". */
    private suspend fun quiet(now: Long): Quiet? {
        val artists = dao.artistsWithLastPlay(2, 500)
        if (artists.isEmpty()) return null
        val byName = artists.associateBy { it.name.lowercase() }

        class Of(var plays: Int = 0, var last: Long = 0, val names: MutableList<String> = mutableListOf())
        val genres = HashMap<String, Of>()
        for (row in dao.genresOf(artists.map { it.name })) {
            val a = byName[row.name.lowercase()] ?: continue
            // What the artist mostly is: a touch of soul doesn't make a pop star soul.
            for (g in WeightedGenreCodec.decode(row.genres).sortedByDescending { it.weight }.take(2)) {
                genres.getOrPut(g.genre.lowercase()) { Of() }.apply { plays += a.n; last = maxOf(last, a.last); names += a.name }
            }
        }
        // Nobody of that genre was played since, so the words are true.
        val (genre, of) = genres.entries.filter { (_, g) -> g.last < now - QUIET && g.plays >= QUIET_PLAYS && g.names.size >= 2 }.maxByOrNull { it.value.plays } ?: return null
        return Quiet(genre.replaceFirstChar(Char::uppercase), since(of.last, now), dao.songsOf(of.names.take(40), 60))
    }

    private fun since(at: Long, now: Long): String {
        val zone = ZoneId.systemDefault()
        val then = Instant.ofEpochMilli(at).atZone(zone)
        val today = Instant.ofEpochMilli(now).atZone(zone)
        // "Since March" is read as this year's March, or last year's when that is still less than a year ago.
        return DateTimeFormatter.ofPattern(if (then.isAfter(today.minusMonths(11))) "MMMM" else "MMMM yyyy", Locale.getDefault()).format(then)
    }

    private companion object {
        const val DAY = 86_400_000L
        const val SHOWN = 3
        const val QUIET = 60 * DAY
        const val QUIET_PLAYS = 12

        /** Songs sent along with an opening (the Worker takes 60). */
        const val SONGS = 50
    }
}
