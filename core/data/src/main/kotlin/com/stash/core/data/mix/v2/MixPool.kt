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
import kotlin.math.sqrt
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
    data class Song(val artist: String, val title: String, val fit: Float, val year: Int? = null, val own: Boolean = true, val plays: Int = 0, val mood: Float = 0f, val near: Float = 0f)

    /** [songs] best first, every one fitting; [looked] is how many songs were read to find them. */
    data class Built(val songs: List<Song>, val looked: Int) {
        val fitting: Int get() = songs.size

        /** How many of them carry the mood that was asked for (the rest are the genres' songs nearest to it). */
        val withMood: Int get() = songs.count { it.mood >= 0.5f }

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
        if (words.isEmpty() && picks.seeds.isEmpty()) return Built(emptyList(), 0)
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

        // What the mood sounds like, from data: the tags its most-tagged artists carry besides the mood itself.
        // Hardly any song is tagged with a mood, so within the genres this is what ranks the rest toward it.
        val profile = HashMap<String, Float>()
        if (genres.isNotEmpty() && moods.isNotEmpty()) {
            val those = turns(moodArtists.map { l -> l.map { it.name } }).distinctBy { ArtistKey.of(it) }.take(PROFILE_ARTISTS)
            those.each { a -> artistTags[ArtistKey.of(a)] ?: ask { lastFm.getArtistTopTags(a) }.orEmpty() }.forEach { tags ->
                tags.sortedByDescending { it.weight }.take(MixFit.LEADING)
                    .filter { t -> moods.none { m -> m.says.any { MixFit.says(t.name, it) } } }
                    .forEach { profile.merge(MixFit.spoken(it.name), it.weight, Float::plus) }
            }
            val top = profile.entries.sortedByDescending { it.value }.take(PROFILE_TAGS)
            val most = top.firstOrNull()?.value ?: 1f
            profile.clear()
            top.forEach { profile[it.key] = it.value / most }
            trace("  the mood, by its artists: " + top.take(12).joinToString { "${it.key} ${it.value / most}" })
        }
        // How near a tag list is to the mood's profile, 0 to 1.
        fun near(tags: List<LastFmTag>): Float =
            (tags.sortedByDescending { it.weight }.take(MixFit.LEADING)
                .sumOf { (it.weight * (profile[MixFit.spoken(it.name)] ?: 0f)).toDouble() } / PROFILE_FULL).coerceAtMost(1.0).toFloat()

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
            val mood = moods.sumOf { MixFit.carry(tags, it, minWeight = 0f).toDouble() } + near(tags)
            // Last.fm's top lists for a small genre are led by artists hardly anyone plays, whose one tag is the
            // genre. An artist many people tagged has a long tag list: the known ones go first.
            val known = KNOWN_FLOOR + (1 - KNOWN_FLOOR) * (tags.size.toDouble() / KNOWN_TAGS).coerceAtMost(1.0)
            return (sqrt(genre) * known * (if (moods.isEmpty()) 1.0 else MOOD_FLOOR + mood)).toFloat()
        }
        val prime = asked.filter { lean(it) > 0f }.sortedByDescending { lean(it) }
        trace("${picks.key}: asked ${asked.size} artists, ${prime.size} are every genre: " + prime.take(15).joinToString { "$it ${lean(it)}" })

        val cands = LinkedHashMap<String, Cand>()
        fun add(artist: String, title: String, plays: Int = 0) { cands.putIfAbsent(SongKey.of(artist, title), Cand(artist, title, plays)) }

        // "Sounds like these songs": the songs Last.fm's listeners play alongside each one. A song near more of
        // them, and nearer, comes first; they are read before anything else, and still have to be the genres.
        val nearOf = HashMap<String, Float>()
        if (picks.seeds.isNotEmpty()) {
            val theirs = picks.seeds.mapTo(HashSet()) { SongKey.of(it.artist, it.title) }
            val beside = picks.seeds.each { s -> ask { lastFm.getSimilarTracks(s.artist, s.title, NEIGHBOURS) }.orEmpty() }
            beside.forEach { l ->
                l.forEach { n ->
                    val k = SongKey.of(n.artist, n.title)
                    if (k !in theirs) nearOf.merge(k, n.match / picks.seeds.size, Float::plus)
                }
            }
            beside.flatten().distinctBy { SongKey.of(it.artist, it.title) }
                .filter { SongKey.of(it.artist, it.title) in nearOf }
                .sortedByDescending { nearOf[SongKey.of(it.artist, it.title)] }
                .forEach { add(it.artist, it.title) }
            trace("  beside the ${picks.seeds.size} songs: ${nearOf.size}")
        }

        val span = picks.years
        if (span == null) {
            val listed = turns(topSongs.map { l -> l.map { it.artist to it.title } })
            listed.filter { lean(it.first) > 0f }.forEach { add(it.first, it.second) }
            val deep = prime.take(EXPAND).each { a -> ask { lastFm.getArtistTopTracks(a, DEEP) }.orEmpty().take(PER_ARTIST) }
            turns(deep).forEach { add(it.artist, it.title, it.playcount) }
            listed.forEach { add(it.first, it.second) }
        } else {
            // Years: only songs MusicBrainz dates inside them, of the artists who are the genre. Last.fm's top
            // artists of a genre are mostly today's, so the artists MusicBrainz files under the genre in those
            // years are asked first; Last.fm's tags still decide whether each of them is the genre.
            val then = eraArtists(genres, span).filter { ArtistKey.of(it) !in artistTags }.take(ERA_SEEDS)
            then.each { ask { lastFm.getArtistTopTags(it) }.orEmpty() }.forEachIndexed { i, t -> artistTags[ArtistKey.of(then[i])] = t }
            val era = eraArtists(genres, span).filter { lean(it) > 0f }
            trace("  of those years, by MusicBrainz: ${era.size} artists: " + era.take(15).joinToString())
            for (artist in turns(listOf(era, prime)).distinctBy { ArtistKey.of(it) }.take(ERA_ARTISTS)) {
                if (cands.size >= want * 2) break
                val inSpan = titlesIn(artist, span)
                trace("  $artist: ${inSpan?.size ?: "no answer for the"} titles in the years")
                if (inSpan.isNullOrEmpty()) continue
                ask { lastFm.getArtistTopTracks(artist, LIST) }.orEmpty()
                    .filter { TrackCanonical.title(it.title) in inSpan }.take(PER_ARTIST)
                    .forEach { add(artist, it.title, it.playcount) }
            }
        }

        // Read each song's own tags, a few at a time, until enough fit.
        val fits = ArrayList<Song>()
        var looked = 0
        trace("  ${cands.size} songs to read")
        // A mood ranks the songs that are the genres; it only decides who is in when the mix has no genre.
        val gates = genres.ifEmpty { words }
        val ranks = if (genres.isEmpty()) emptyList() else moods
        // Only "sounds like" songs were asked for: there is nothing to read a song's tags against.
        if (gates.isEmpty()) {
            cands.values.mapTo(fits) { Song(it.artist, it.title, 1f, near = nearOf[SongKey.of(it.artist, it.title)] ?: 0f) }
        }
        for (chunk in if (gates.isEmpty()) emptyList() else cands.values.take(TRACKS).chunked(CHUNK)) {
            val enough = fits.count { it.own } >= want && (ranks.isEmpty() || fits.count { it.mood >= 0.5f } >= MOOD_WANT)
            if (enough || (ranks.isNotEmpty() && looked >= MOOD_TRACKS && fits.count { it.own } >= want)) break
            looked += chunk.size
            chunk.each { c ->
                // No answer is not "no tags": a song Last.fm didn't answer for is not judged this time.
                val own = ask { lastFm.getTrackTopTags(c.artist, c.title) } ?: return@each null
                val artist = if (own.size >= MixFit.OWN_TAGS) emptyList() else artistTags[ArtistKey.of(c.artist)]
                    ?: ask { lastFm.getArtistTopTags(c.artist) }.orEmpty()
                if (looked <= TRACED) trace("  ${c.artist} - ${c.title}: " + own.take(8).joinToString("|") { "${it.name}=${it.weight}" })
                val read = MixFit.tagsOf(own, artist)
                // The mood, by the song's own tags; failing that by its artist's, which says less.
                val mood = ranks.maxOfOrNull { m ->
                    MixFit.carry(read, m).takeIf { it > 0f }?.let { 0.5f + 0.5f * it }
                        ?: if (MixFit.carry(artistTags[ArtistKey.of(c.artist)].orEmpty(), m, minWeight = 0f) > 0f) ARTIST_MOOD else 0f
                }?.takeIf { it > 0f } ?: if (ranks.isEmpty()) 0f else NEAR_MOOD * near(read)
                Song(
                    c.artist, c.title, MixFit.fit(read, gates), own = own.size >= MixFit.OWN_TAGS, plays = c.plays, mood = mood,
                    near = nearOf[SongKey.of(c.artist, c.title)] ?: 0f,
                )
                // A song nobody tagged counts only when its artist's listeners plainly play it, or it is played
                // alongside a song the mix was asked to sound like.
            }.filterNotNull().filterTo(fits) { it.fit > 0f && (it.own || it.plays >= KNOWN_PLAYS || it.near > 0f) }
        }

        // Best first; the day decides between songs that fit about as well, so tomorrow's mix opens differently.
        val seed = DailyShuffle.seed(picks.key, today())
        val ranked = fits.sortedWith(
            compareByDescending<Song> { it.own }.thenByDescending {
                // A song people play ranks a little ahead of one nobody does, among songs that fit about as well.
                it.fit + MOOD_RANK * it.mood + NEAR_RANK * it.near + KNOWN * (log10(it.plays + 1.0) / 6.0).coerceAtMost(1.0).toFloat() +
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
            val y = firstYear(s.artist, s.title, span.first) ?: continue
            if (y in span) {
                dated += s.copy(year = y)
                perArtist.merge(a, 1, Int::plus)
            }
        }
        return Built(dated, looked)
    }

    /** The titles (as keys) of [artist]'s recordings that MusicBrainz says first came out in [span]. */
    private suspend fun titlesIn(artist: String, span: IntRange): Set<String>? {
        val q = "artist:\"${escapeLucene(artist)}\" AND firstreleasedate:[${span.first} TO ${span.last}-12-31]"
        val key = ArtistKey.of(artist)
        val answer = search(q, 100) ?: return null
        return recordings(answer)
            .filter { r -> credits(r).any { ArtistKey.of(it) == key } }
            .mapNotNull { it["title"]?.jsonPrimitive?.content }
            .mapTo(HashSet()) { TrackCanonical.title(it) }
    }

    /** The year a song first came out, by MusicBrainz: the earliest among the recordings it is sure are this song. */
    internal suspend fun firstYear(artist: String, title: String, from: Int? = null): Int? {
        val key = SongKey.of(artist, title)
        years[key]?.let { return it.takeIf { y -> y > 0 } }
        val q = "recording:\"${escapeLucene(title)}\" AND artist:\"${escapeLucene(artist)}\""
        val answer = search(q, 25) ?: return null // not an answer: ask again next time
        val year = recordings(answer)
            .filter { (runCatching { it["score"]?.jsonPrimitive?.int }.getOrNull() ?: 0) >= SURE }
            .mapNotNull { it["first-release-date"]?.jsonPrimitive?.content?.take(4)?.toIntOrNull() }
            .minOrNull()
        // A much-recorded song has more recordings than one answer holds, so a year inside the asked years is
        // only believed when MusicBrainz, asked outright, has no surer recording from before them.
        val first = if (year != null && from != null && year >= from) {
            val older = search("$q AND firstreleasedate:[1000 TO ${from - 1}-12-31]", 10) ?: return null
            sure(older).minOrNull() ?: year
        } else year
        years[key] = first ?: -1
        return first
    }

    private fun sure(answer: JsonObject?): List<Int> = recordings(answer)
        .filter { (runCatching { it["score"]?.jsonPrimitive?.int }.getOrNull() ?: 0) >= SURE }
        .mapNotNull { it["first-release-date"]?.jsonPrimitive?.content?.take(4)?.toIntOrNull() }

    private val eras = ConcurrentHashMap<String, List<String>>()

    /** The wait before asking a busy MusicBrainz again (times the attempt). Tests set it to 0. */
    internal var mbWaitMs: Long = MB_WAIT_MS

    /** The artists MusicBrainz files under every one of [genres] with a recording first out in [span], most first. */
    private suspend fun eraArtists(genres: List<Word>, span: IntRange): List<String> {
        val key = genres.joinToString("+") { it.label } + "|$span"
        eras[key]?.let { return it }
        var answered = true
        val lists = genres.flatMap { it.says }.distinct().take(ERA_TAGS).map { tag ->
            val q = "tag:\"${escapeLucene(tag)}\" AND firstreleasedate:[${span.first} TO ${span.last}-12-31]"
            val answer = search(q, 100)
            if (answer == null) answered = false
            recordings(answer).mapNotNull { credits(it).firstOrNull() }.distinctBy { ArtistKey.of(it) }
        }
        // Kept only when MusicBrainz answered: a busy moment is not "no artists".
        return turns(lists).distinctBy { ArtistKey.of(it) }.also { if (answered) eras[key] = it }
    }

    /**
     * One MusicBrainz search. MusicBrainz often answers "busy"; it is asked again a few times, further apart,
     * before the engine goes on without an answer (null: not the same as nothing found).
     */
    private suspend fun search(query: String, limit: Int): JsonObject? {
        repeat(MB_TRIES) { attempt ->
            mb.searchRecordings(query, limit)?.let { return it }
            if (attempt < MB_TRIES - 1) delay(mbWaitMs * (attempt + 1))
        }
        return null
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
        const val MOOD_TRACKS = 200
        const val MOOD_WANT = 40
        const val MOOD_RANK = 0.6f
        const val NEAR_RANK = 1.0f
        const val NEIGHBOURS = 100
        const val ARTIST_MOOD = 0.3f
        const val KNOWN_PLAYS = 50_000
        const val NEAR_MOOD = 0.4f
        const val PROFILE_ARTISTS = 80
        const val PROFILE_TAGS = 30
        const val PROFILE_FULL = 1.2
        const val KNOWN_TAGS = 25
        const val KNOWN_FLOOR = 0.2
        const val TRACED = 36
        const val CHUNK = 12
        const val PARALLEL = 2
        const val PACE_MS = 600L
        const val KEPT_MS = 40L
        const val LIMITED_MS = 30_000L
        const val MOOD_FLOOR = 0.3
        const val JITTER = 0.15f
        const val KNOWN = 0.15f
        const val ERA_ARTISTS = 150
        const val ERA_SEEDS = 80
        const val MB_TRIES = 3
        const val MB_WAIT_MS = 4_000L
        const val ERA_TAGS = 4
        const val ERA_PER_ARTIST = 3
        const val VERIFY = 150
        const val SURE = 90

        /** Lists read in turns: the first of each, then the second of each, and so on. */
        internal fun <T> turns(lists: List<List<T>>): List<T> =
            (0 until (lists.maxOfOrNull { it.size } ?: 0)).flatMap { i -> lists.mapNotNull { it.getOrNull(i) } }
    }
}
