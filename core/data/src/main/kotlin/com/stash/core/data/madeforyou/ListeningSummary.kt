package com.stash.core.data.madeforyou

import com.stash.core.data.db.dao.ListeningSummaryDao
import com.stash.core.data.db.dao.ListeningSummaryDao.Named
import com.stash.core.data.db.dao.ListeningSummaryDao.Song
import com.stash.core.data.genre.WeightedGenreCodec
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import javax.inject.Inject
import javax.inject.Singleton

/**
 * The summary of one listener's listening that "Made for you" sends with a request: counts and short lists of
 * artists and songs, read from this phone's own tables. It holds no name, account, file path or place, only music, and
 * nothing of the songs in the listener's own cloud storage ([ListeningSummaryDao.SENT]).
 *
 * [Read] also carries what the ask screen shows from the same reads (the tiles' counts and covers, the artists
 * lately), so the screen and the summary never disagree.
 */
@Singleton
class ListeningSummary @Inject constructor(private val dao: ListeningSummaryDao) {

    /** One starting point on the ask screen: how many songs are behind it, and covers to show. */
    data class Tile(val count: Int, val covers: List<String>)

    data class Read(
        /** What is sent. */
        val text: String,
        val songs: Int,
        val liked: Int,
        val plays: Int,
        /** The month of the first play ("June"), or null with no plays. */
        val since: String?,
        val forgotten: Tile,
        val onRepeat: Tile,
        val skipped: Tile,
        /** Artists played most in the last 90 days, most played first. */
        val artistsLately: List<String>,
        /** Every artist the summary knows of, most played first: what the artist search looks through. */
        val artists: List<String> = emptyList(),
        /** A few covers of what is played most lately, for the screen's backdrop. */
        val covers: List<String> = emptyList(),
        /** The library has songs from the listener's cloud storage, which nothing here counts. */
        val hasCloudSongs: Boolean = false,
        /** Playlists of cloud songs alone: none of it can be sent, so they are not offered to build around. */
        val cloudOnlyPlaylists: Set<Long> = emptySet(),
    ) {
        /** Too little listening to make anything from (a new install). */
        val thin: Boolean get() = plays < MIN_PLAYS && liked < MIN_LIKED
    }

    suspend fun read(now: Long = System.currentTimeMillis()): Read {
        val totals = dao.totals()
        val allTime = dao.artistsByPlays(0, 60).filter { clean(it.name) }.take(40)
        val lately = dao.artistsByPlays(now - 90 * DAY, 45).filter { clean(it.name) }.take(30)
        val likedBy = dao.artistsByLikes(400).filter { clean(it.name) }
        val likes = likedBy.associate { it.name.lowercase() to it.n }
        val repeat = dao.songsByPlays(now - 30 * DAY, 2, 40).filter(::clean).take(25)
        val recent = dao.lastPlays(45).filter(::clean).take(30)
        // The most played of them, and a different handful of the rest each time, so two playlists are not made
        // from the same eighty songs.
        val forgotten = dao.likedNotPlayedSince(now - 60 * DAY, 400).filter(::clean).let { all -> all.take(30) + all.drop(30).shuffled().take(50) }
        val forgottenCount = dao.countLikedNotPlayedSince(now - 60 * DAY)
        val never = dao.likedNeverPlayed(900).filter(::clean).shuffled().take(120)
        val neverCount = dao.countLikedNeverPlayed()
        val skippedArtists = dao.artistsBySkips(now - 90 * DAY, EARLY_SKIP_MS, 20).filter { clean(it.name) }.take(15)
        val skippedSongs = dao.songsBySkips(now - 90 * DAY, EARLY_SKIP_MS, 40).filter(::clean).take(25)
        val genres = genreLine(allTime.take(30))
        val likedLately = dao.likedSince(now - 45 * DAY, 40).filter(::clean).take(25)
        val quiet = dao.artistsGoneQuiet(now - 90 * DAY, 8, 30).filter { clean(it.name) }.take(20)
        val hours = hoursLines(dao.playsByHour(now - 60 * DAY).filter { clean(it.name) })
        val cloud = dao.hasCloudSongs()
        val since = totals.firstPlay?.let { Instant.ofEpochMilli(it).atZone(ZoneId.systemDefault()) }

        val lines = buildList {
            add(
                "Library: ${totals.songs} songs, ${totals.liked} liked, ${totals.plays} plays" +
                    (since?.let { " since ${MONTH_YEAR.format(it)}" } ?: "") + ". Early skips recorded: ${totals.skips}.",
            )
            if (genres.isNotEmpty()) add("Genres of the artists played most: $genres")
            section("Top artists, all time (plays; liked songs):", allTime.joinToString("; ") { "${it.name} (${it.n}; ${likes[it.name.lowercase()] ?: 0})" })
            section("Top artists, last 90 days (plays):", lately.joinToString("; ") { "${it.name} (${it.n})" })
            val shown = allTime.mapTo(HashSet()) { it.name.lowercase() }
            section("Most liked artists (liked songs), beyond the ones above:", likedBy.filter { it.name.lowercase() !in shown }.take(40).joinToString("; ") { "${it.name} (${it.n})" })
            list("On repeat, last 30 days (plays):", repeat) { "${it.title} — ${it.artist} (${it.n})" }
            list("Last plays, newest first:", recent) { "${it.title} — ${it.artist}" }
            if (hours.isNotEmpty()) { add(""); add("When they listen, last 60 days (plays; the artists played most then):"); addAll(hours) }
            list("Liked in Stash lately, newest first (days ago; plays since):", likedLately) { "${it.title} — ${it.artist} (${daysAgo(it.last, now)}; ${it.n})" }
            section("Artists they played and have left alone for 3+ months (plays before):", quiet.joinToString("; ") { "${it.name} (${it.n})" })
            list("Liked but not played in 2+ months (plays before):", forgotten) { "${it.title} — ${it.artist} (${it.n}, last ${daysAgo(it.last, now)} days ago)" }
            list("Liked, never played in Stash (a sample of $neverCount):", never) { "${it.title} — ${it.artist}" }
            section("Artists skipped early most, last 90 days (skips in the first 30 seconds):", skippedArtists.joinToString("; ") { "${it.name} (${it.n})" })
            list("Songs skipped early more than once, last 90 days:", skippedSongs) { "${it.title} — ${it.artist} (${it.n})" }
        }
        return Read(
            text = lines.joinToString("\n").take(MAX_CHARS),
            songs = totals.songs, liked = totals.liked, plays = totals.plays,
            since = since?.let { MONTH.format(it) },
            forgotten = Tile(forgottenCount, covers(forgotten)),
            onRepeat = Tile(repeat.size, covers(repeat)),
            skipped = Tile(skippedSongs.size, covers(skippedSongs)),
            artistsLately = lately.take(FACES).map { it.name },
            artists = (lately + allTime + likedBy).map { it.name }.distinctBy { it.lowercase() },
            covers = (covers(repeat) + covers(recent) + covers(forgotten)).distinct().take(6),
            hasCloudSongs = cloud,
            cloudOnlyPlaylists = if (cloud) dao.cloudOnlyPlaylists().toSet() else emptySet(),
        )
    }

    private suspend fun genreLine(artists: List<Named>): String {
        if (artists.isEmpty()) return ""
        val plays = artists.associate { it.name.lowercase() to it.n }
        val weight = HashMap<String, Float>()
        for (row in dao.genresOf(artists.map { it.name })) {
            val n = plays[row.name.lowercase()] ?: continue
            for (g in WeightedGenreCodec.decode(row.genres)) weight.merge(g.genre, g.weight * n, Float::plus)
        }
        return weight.entries.sortedByDescending { it.value }.take(12).joinToString(", ") { it.key }
    }

    /** One line a part of the day that has plays: how many, and whose. */
    private fun hoursLines(rows: List<ListeningSummaryDao.HourPlays>): List<String> = PARTS.mapNotNull { (name, from, until) ->
        val mine = rows.filter { it.hour in from until until }
        val plays = mine.sumOf { it.n }
        if (plays < 5) return@mapNotNull null
        val artists = mine.groupBy { it.name.lowercase() }.map { (_, of) -> of.first().name to of.sumOf { it.n } }.sortedByDescending { it.second }.take(6)
        "- $name: $plays; " + artists.joinToString(", ") { "${it.first} (${it.second})" }
    }

    private fun MutableList<String>.section(title: String, body: String) {
        if (body.isNotEmpty()) { add(""); add(title); add(body) }
    }

    private fun <T> MutableList<String>.list(title: String, rows: List<T>, line: (T) -> String) {
        if (rows.isNotEmpty()) { add(""); add(title); rows.forEach { add("- " + line(it)) } }
    }

    companion object {
        private const val DAY = 86_400_000L
        private const val EARLY_SKIP_MS = 30_000L
        private const val FACES = 12
        private val PARTS = listOf(
            Triple("Morning (5am to noon)", 5, 12), Triple("Afternoon (noon to 6pm)", 12, 18),
            Triple("Evening (6pm to midnight)", 18, 24), Triple("Late night (midnight to 5am)", 0, 5),
        )
        internal const val MIN_PLAYS = 30
        internal const val MIN_LIKED = 20

        /** Under the Worker's 40,000-character cap. */
        internal const val MAX_CHARS = 38_000
        private val MONTH_YEAR = DateTimeFormatter.ofPattern("MMM yyyy", Locale.US)
        private val MONTH = DateTimeFormatter.ofPattern("MMMM", Locale.getDefault())

        private fun daysAgo(at: Long?, now: Long): Long = ((now - (at ?: now)) / DAY).coerceAtLeast(0)

        private fun covers(songs: List<Song>): List<String> =
            songs.mapNotNull { it.artPath?.takeIf(String::isNotBlank) ?: it.artUrl?.takeIf(String::isNotBlank) }.distinct().take(4)

        private fun clean(song: Song): Boolean = clean(song.title) && clean(song.artist)

        /**
         * A title or artist worth sending: short, and mostly plain letters. It leaves out the upload-style names a
         * library collects ("Artist - Song [Official Video] HD"), which say little about taste and cost tokens.
         */
        fun clean(s: String): Boolean {
            if (s.isBlank() || s.length > 70) return false
            val ok = s.count { (it.code < 128 && (it.isLetterOrDigit() || it in " '&,.-()!?/")) || it.isLetter() }
            return ok >= s.length * 0.85
        }
    }
}
