package com.stash.core.data.mix.v2

import com.stash.core.common.TrackCanonical
import com.stash.core.data.lastfm.LastFmApiClient
import com.stash.core.data.lastfm.LastFmTag
import com.stash.core.data.lastfm.isLastFmRateLimited
import com.stash.core.data.lastfm.isTransientLastFmFailure
import com.stash.core.data.musicbrainz.MusicBrainzClient
import com.stash.core.data.musicbrainz.escapeLucene
import com.stash.core.data.recs.ArtistKey
import com.stash.core.data.recs.DailyShuffle
import com.stash.core.data.recs.SongKey
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.time.LocalDate
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.log10
import kotlin.math.pow
import kotlin.random.Random

/**
 * The songs a v2 mix may play that the listener doesn't have: found on Last.fm, kept only when the song's own tags
 * carry every pick ([MixFit]), and, for a mix with years, only when MusicBrainz says it first came out in them.
 *
 * Where the songs are looked for is generous; what is kept is strict:
 * - each pick's top songs and top artists;
 * - the top songs of the artists who are every genre at once, the ones leaning to the mood first;
 * - for years, those artists' songs MusicBrainz dates inside them.
 * Looking stops once enough songs fit, or after [TRACKS] songs were read, so a mix few songs fit comes back short
 * and says so ([Built.fitting]) instead of being filled with songs that don't fit.
 */
@Singleton
class MixPool @Inject constructor(
    private val lastFm: LastFmApiClient,
    private val mb: MusicBrainzClient,
) {
    /** [own]: read by the song's own tags. A song nobody tagged is read by its artist's, and ranks after those. */
    data class Song(val artist: String, val title: String, val fit: Float, val year: Int? = null, val own: Boolean = true, val plays: Int = 0)

    /** [songs] best first, every one fitting; [looked] is how many songs were read to find them. */
    data class Built(val songs: List<Song>, val looked: Int) {
        val fitting: Int get() = songs.size

        /** A mix of [length] from the pool: at most 2 songs an artist, an artist never within 5. */
        fun mix(length: Int): List<Song> = MixFit.spread(songs, { ArtistKey.of(it.artist) }, length)
    }

    internal var today: () -> LocalDate = { LocalDate.now() }
    internal var trace: (String) -> Unit = {}

    private val years = ConcurrentHashMap<String, Int>() // song key to first release year; -1 = MusicBrainz has none
    private val gate = Semaphore(PARALLEL)
    private val pace = Mutex()
    @Volatile private var lastRead = 0L

    suspend fun build(picks: MixPicks, want: Int = WANT): Built {
        if (picks.blend && picks.genres.size > 1) {
            val parts = picks.genres.map { one(picks.copy(genres = listOf(it), blend = false), want / picks.genres.size + 1) }
            val seen = HashSet<String>()
            val turns = (0 until (parts.maxOfOrNull { it.songs.size } ?: 0))
                .flatMap { i -> parts.mapNotNull { it.songs.getOrNull(i) } }
                .filter { seen.add(SongKey.of(it.artist, it.title)) }
            return Built(turns, parts.sumOf { it.looked })
        }
        return one(picks, want)
    }

    /** [plays]: Last.fm's play count, known only for a song found on its artist's own list; 0 = not known. */
    private class Cand(val artist: String, val title: String, val plays: Int)

    private suspend fun one(picks: MixPicks, want: Int): Built {
        val words = picks.words
        if (words.isEmpty()) return Built(emptyList(), 0)
        val genres = words.filter { !it.isMood }
        val moods = words.filter { it.isMood }

        // Every tag that says a pick: its top songs; and for the genres, their top artists.
        val topSongs = words.flatMap { it.says }.distinct().each { ask { lastFm.getTagTopTracks(it, LIST) }.orEmpty() }
        // The artists most tagged with the mood: the few of them who are also the genres are where its songs are.
        val moodArtists = moods.flatMap { it.says }.distinct().each { ask { lastFm.getTagTopArtists(it, LIST) }.orEmpty() }
        val topArtists = genres.flatMap { it.says }.distinct().each { ask { lastFm.getTagTopArtists(it, LIST) }.orEmpty() }

        val names = LinkedHashMap<String, String>()
        turns(topArtists.map { l -> l.map { it.name } }).forEach { names.putIfAbsent(ArtistKey.of(it), it) }
        turns(moodArtists.map { l -> l.map { it.name } }).forEach { names.putIfAbsent(ArtistKey.of(it), it) }
        turns(topSongs.map { l -> l.map { it.artist } }).forEach { names.putIfAbsent(ArtistKey.of(it), it) }
        val asked = names.values.take(ARTISTS)
        val artistTags = HashMap<String, List<LastFmTag>>()
        asked.each { ask { lastFm.getArtistTopTags(it) }.orEmpty() }.forEachIndexed { i, t -> artistTags[ArtistKey.of(asked[i])] = t }

        // How much an artist is every genre at once (any of its tags counts here; the song is judged strictly later),
        // leaning to the artists whose own tags also say the mood.
        fun lean(artist: String): Float {
            val tags = artistTags[ArtistKey.of(artist)] ?: return 0f
            var product = 1.0
            for (g in genres) {
                val c = MixFit.carry(tags, g, minWeight = 0f)
                if (c <= 0f) return 0f
                product *= c
            }
            val genre = if (genres.isEmpty()) 1.0 else product.pow(1.0 / genres.size)
            val mood = moods.sumOf { MixFit.carry(tags, it, minWeight = 0f).toDouble() }
            return (genre * (if (moods.isEmpty()) 1.0 else MOOD_FLOOR + mood)).toFloat()
        }
        val prime = asked.filter { lean(it) > 0f }.sortedByDescending { lean(it) }
        trace("${picks.key}: asked ${asked.size} artists, ${prime.size} are every genre: " + prime.take(15).joinToString { "$it ${lean(it)}" })

        val cands = LinkedHashMap<String, Cand>()
        fun add(artist: String, title: String, plays: Int = 0) { cands.putIfAbsent(SongKey.of(artist, title), Cand(artist, title, plays)) }

        val span = picks.years
        if (span == null) {
            val listed = turns(topSongs.map { l -> l.map { it.artist to it.title } })
            listed.filter { lean(it.first) > 0f }.forEach { add(it.first, it.second) }
            val deep = prime.take(EXPAND).each { a -> ask { lastFm.getArtistTopTracks(a, DEEP) }.orEmpty().take(PER_ARTIST) }
            turns(deep).forEach { add(it.artist, it.title, it.playcount) }
            listed.forEach { add(it.first, it.second) }
        } else {
            // Years: only songs MusicBrainz dates inside them, of the artists who are the genre.
            for (artist in prime.take(ERA_ARTISTS)) {
                val inSpan = titlesIn(artist, span)
                trace("  $artist: ${inSpan.size} titles in the years")
                if (inSpan.isEmpty()) continue
                ask { lastFm.getArtistTopTracks(artist, LIST) }.orEmpty()
                    .filter { TrackCanonical.title(it.title) in inSpan }.take(PER_ARTIST)
                    .forEach { add(artist, it.title, it.playcount) }
                if (cands.size >= want * 3) break
            }
        }

        // Read each song's own tags, a few at a time, until enough fit.
        val fits = ArrayList<Song>()
        var looked = 0
        trace("  ${cands.size} songs to read")
        for (chunk in cands.values.take(if (moods.isEmpty()) TRACKS else MOOD_TRACKS).chunked(CHUNK)) {
            if (fits.count { it.own } >= want) break
            looked += chunk.size
            chunk.each { c ->
                // No answer is not "no tags": a song Last.fm didn't answer for is not judged this time.
                val own = ask { lastFm.getTrackTopTags(c.artist, c.title) } ?: return@each null
                val artist = if (own.size >= MixFit.OWN_TAGS) emptyList() else artistTags[ArtistKey.of(c.artist)]
                    ?: ask { lastFm.getArtistTopTags(c.artist) }.orEmpty()
                if (looked <= TRACED) trace("  ${c.artist} - ${c.title}: " + own.take(8).joinToString("|") { "${it.name}=${it.weight}" })
                Song(c.artist, c.title, MixFit.fit(MixFit.tagsOf(own, artist), words), own = own.size >= MixFit.OWN_TAGS, plays = c.plays)
            }.filterNotNull().filterTo(fits) { it.fit > 0f }
        }

        // Best first; the day decides between songs that fit about as well, so tomorrow's mix opens differently.
        val seed = DailyShuffle.seed(picks.key, today())
        val ranked = fits.sortedWith(
            compareByDescending<Song> { it.own }.thenByDescending {
                // A song people play ranks a little ahead of one nobody does, among songs that fit about as well.
                it.fit + KNOWN * (log10(it.plays + 1.0) / 6.0).coerceAtMost(1.0).toFloat() +
                    JITTER * Random(seed xor SongKey.of(it.artist, it.title).hashCode().toLong()).nextFloat()
            },
        )
        if (span == null) return Built(ranked, looked)

        // Each song's own first release has the last word on its year (an artist's later recording of an older song
        // is dated by the older one).
        val dated = ArrayList<Song>()
        val perArtist = HashMap<String, Int>()
        var checks = 0
        for (s in ranked) {
            if (dated.size >= want || checks >= VERIFY) break
            val a = ArtistKey.of(s.artist)
            if ((perArtist[a] ?: 0) >= ERA_PER_ARTIST) continue
            checks++
            val y = firstYear(s.artist, s.title) ?: continue
            if (y in span) {
                dated += s.copy(year = y)
                perArtist.merge(a, 1, Int::plus)
            }
        }
        return Built(dated, looked)
    }

    /** The titles (as keys) of [artist]'s recordings that MusicBrainz says first came out in [span]. */
    private suspend fun titlesIn(artist: String, span: IntRange): Set<String> {
        val q = "artist:\"${escapeLucene(artist)}\" AND firstreleasedate:[${span.first} TO ${span.last}-12-31]"
        val key = ArtistKey.of(artist)
        return recordings(mb.searchRecordings(q, 100))
            .filter { r -> credits(r).any { ArtistKey.of(it) == key } }
            .mapNotNull { it["title"]?.jsonPrimitive?.content }
            .mapTo(HashSet()) { TrackCanonical.title(it) }
    }

    /** The year a song first came out, by MusicBrainz: the earliest among the recordings it is sure are this song. */
    internal suspend fun firstYear(artist: String, title: String): Int? {
        val key = SongKey.of(artist, title)
        years[key]?.let { return it.takeIf { y -> y > 0 } }
        val q = "recording:\"${escapeLucene(title)}\" AND artist:\"${escapeLucene(artist)}\""
        val answer = mb.searchRecordings(q, 10) ?: return null // not an answer: ask again next time
        val year = recordings(answer)
            .filter { (runCatching { it["score"]?.jsonPrimitive?.int }.getOrNull() ?: 0) >= SURE }
            .mapNotNull { it["first-release-date"]?.jsonPrimitive?.content?.take(4)?.toIntOrNull() }
            .minOrNull()
        years[key] = year ?: -1
        return year
    }

    private fun recordings(answer: JsonObject?): List<JsonObject> =
        runCatching { answer?.get("recordings")?.jsonArray?.map { it.jsonObject } }.getOrNull().orEmpty()

    private fun credits(recording: JsonObject): List<String> =
        runCatching {
            recording["artist-credit"]?.jsonArray?.mapNotNull { it.jsonObject["name"]?.jsonPrimitive?.content }
        }.getOrNull().orEmpty()

    /**
     * One Last.fm read, paced. Stash's Last.fm proxy lets one network ask 120 new things a minute (answers it
     * already has are free), and a mix asks for hundreds, so new reads are spaced [PACE_MS] apart; an answer that
     * came back at once was a kept one and costs no wait. A rate limit waits [LIMITED_MS] and asks once more.
     * Null: no answer (not the same as an empty one, which is "not found").
     */
    private suspend fun <T> ask(read: suspend () -> Result<List<T>>): List<T>? {
        repeat(2) { attempt ->
            var before = 0L
            val t0 = pace.withLock {
                val wait = PACE_MS - (System.currentTimeMillis() - lastRead)
                if (wait > 0) delay(wait)
                before = lastRead
                System.currentTimeMillis().also { lastRead = it }
            }
            val answer = read()
            if (System.currentTimeMillis() - t0 < KEPT_MS && lastRead == t0) lastRead = before
            answer.getOrNull()?.let { return it }
            if (!answer.isTransientLastFmFailure()) return emptyList()
            if (attempt == 0 && answer.isLastFmRateLimited()) delay(LIMITED_MS) else return null
        }
        return null
    }

    /** [f] for each, a few at a time, in the same order. */
    private suspend fun <A, B> List<A>.each(f: suspend (A) -> B): List<B> = coroutineScope {
        map { a -> async { gate.withPermit { f(a) } } }.awaitAll()
    }

    companion object {
        /** Enough fitting songs for a mix and a few refreshes of it. */
        const val WANT = 90

        /** Last.fm's (and the proxy's) largest list. */
        const val LIST = 100
        const val ARTISTS = 300
        const val EXPAND = 40
        const val DEEP = 50
        const val PER_ARTIST = 12
        const val TRACKS = 300
        const val MOOD_TRACKS = 450
        const val TRACED = 36
        const val CHUNK = 12
        const val PARALLEL = 2
        const val PACE_MS = 600L
        const val KEPT_MS = 40L
        const val LIMITED_MS = 30_000L
        const val MOOD_FLOOR = 0.3
        const val JITTER = 0.15f
        const val KNOWN = 0.15f
        const val ERA_ARTISTS = 80
        const val ERA_PER_ARTIST = 3
        const val VERIFY = 150
        const val SURE = 90

        /** Lists read in turns: the first of each, then the second of each, and so on. */
        internal fun <T> turns(lists: List<List<T>>): List<T> =
            (0 until (lists.maxOfOrNull { it.size } ?: 0)).flatMap { i -> lists.mapNotNull { it.getOrNull(i) } }
    }
}
