package com.stash.core.data.mix.v2

import com.stash.core.common.TrackCanonical
import com.stash.core.data.lastfm.LastFmApiClient
import com.stash.core.data.lastfm.LastFmSimilarTrack
import com.stash.core.data.lastfm.LastFmTag
import com.stash.core.data.lastfm.isLastFmRateLimited
import com.stash.core.data.lastfm.isTransientLastFmFailure
import com.stash.core.data.library.RenamedSongs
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
import kotlinx.coroutines.withTimeoutOrNull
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
    private val renamedSongs: RenamedSongs? = null,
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
    private val gateNow = Semaphore(PARALLEL_NOW)
    private val pace = Mutex()
    private val recent = ArrayList<Long>() // the turn of each new read of the last minute
    internal var now: () -> Long = { System.currentTimeMillis() }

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

    /**
     * A mix's first songs, in seconds: what someone who has just pressed "Make the mix" waits for. [build] reads
     * hundreds of artists before its first song and takes minutes; this reads only the songs Last.fm lists under
     * each pick (for years, the songs whose own tags name a year or decade inside them), a few at once, and stops as
     * soon as [want] fit. The same rule decides who is in: the song's own tags carry every genre. [build] still
     * runs afterwards, for the deeper pool the mix's later days draw on.
     */
    suspend fun quick(picks: MixPicks, want: Int = QUICK_WANT, early: Boolean = false): Built {
        if (picks.blend && picks.genres.size > 1) {
            val parts = picks.genres.map { quickOne(picks.copy(genres = listOf(it), blend = false), want / picks.genres.size + 1, early) }
            val seen = HashSet<String>()
            val turns = (0 until (parts.maxOfOrNull { it.songs.size } ?: 0))
                .flatMap { i -> parts.mapNotNull { it.songs.getOrNull(i) } }
                .filter { seen.add(SongKey.of(it.artist, it.title)) }
            return Built(turns, parts.sumOf { it.looked })
        }
        return quickOne(picks, want, early)
    }

    /**
     * [quick]'s songs a few at a time, each group as soon as it is ready: at once for a mix without years; for one
     * with years, as MusicBrainz confirms each song first came out in them (tags alone put a 1975 song in the
     * 80s too often). The songs are asked about in turns by artist, so the first ones are not three bands' worth.
     * It starts with a small read (one group of the songs likeliest to be of the years), so the first songs are
     * confirmed within seconds, and then goes through the whole first pass. At most [QUICK_DATED] songs of each
     * are asked about, so this ends within a minute or so.
     */
    suspend fun firstFew(picks: MixPicks, note: (String) -> Unit = {}, each: suspend (Built) -> Unit) {
        val span = picks.years
        if (span == null) {
            val first = quick(picks)
            if (first.songs.isNotEmpty()) each(first)
            return
        }
        val asked = HashSet<String>()
        for (early in listOf(true, false)) {
            val began = now()
            val songs = quick(picks, early = early).songs.filter { SongKey.of(it.artist, it.title) !in asked }
            note("${if (early) "small" else "whole"} first pass: ${songs.size} songs to ask MusicBrainz about, after ${(now() - began) / 1000}s")
            val byArtist = songs.groupBy { ArtistKey.of(it.artist) }.values.toList()
            for (group in turns(byArtist).take(QUICK_DATED).chunked(QUICK_GROUP)) {
                group.forEach { asked += SongKey.of(it.artist, it.title) }
                val asking = now()
                val found = firstYears(group, span)
                note("MusicBrainz confirmed ${found.size} of ${group.size} in ${(now() - asking) / 1000}s")
                val sure = group.mapNotNull { s -> found[SongKey.of(s.artist, s.title)]?.let { s.copy(year = it) } }
                if (sure.isNotEmpty()) each(Built(sure, group.size))
            }
        }
    }

    /** [early]: for a years mix, only the first group of reads and no MusicBrainz artists, so it answers in seconds. */
    private suspend fun quickOne(picks: MixPicks, want: Int, early: Boolean = false): Built {
        val words = picks.words
        if (words.isEmpty() && picks.seeds.isEmpty()) return Built(emptyList(), 0)
        val genres = words.filter { !it.isMood }
        val gates = genres.ifEmpty { words }
        val ranks = if (genres.isEmpty()) emptyList() else words.filter { it.isMood }
        val span = picks.years
        // Years without a genre: there is no list of the years' songs to start from, so that is left to the full build.
        if (span != null && genres.isEmpty()) return Built(emptyList(), 0)

        val cands = LinkedHashMap<String, Cand>()
        fun add(artist: String, title: String) { cands.putIfAbsent(SongKey.of(artist, title), Cand(artist, title, 0)) }

        val nearOf = HashMap<String, Float>()
        val filed = HashSet<String>() // the artists MusicBrainz files under the genre in the years
        if (picks.seeds.isNotEmpty()) {
            val came = asTheyCame(picks.seeds)
            val theirs = (picks.seeds + came.values).mapTo(HashSet()) { SongKey.of(it.artist, it.title) }
            val beside = picks.seeds.each { s -> playedBeside(s, came[s]) { askNow { lastFm.getSimilarTracks(it.artist, it.title, NEIGHBOURS) } } }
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
        }

        // Each pick's list, a few pages deep: a genre's first hundred songs are often a handful of artists.
        val tags = gates.flatMap { it.says }.distinct()
        val pages = tags.flatMap { t -> (1..QUICK_PAGES).map { t to it } }.each { (t, p) -> askNow { lastFm.getTagTopTracks(t, LIST, p) }.orEmpty() }
        val lists = tags.indices.map { i -> (0 until QUICK_PAGES).flatMap { pages[i * QUICK_PAGES + it] } }
        val listed = turns(lists.map { l -> l.map { it.artist to it.title } }).distinctBy { SongKey.of(it.first, it.second) }
        // A song on more of the lists is likelier to be every pick at once: those are read first. Then in the
        // lists' own order (the songs most people tagged lead it), an artist's third song and on after everyone's
        // first two: a mix takes two an artist, so the few reads there are go to songs it can use.
        val times = lists.flatMap { l -> l.map { SongKey.of(it.artist, it.title) }.distinct() }.groupingBy { it }.eachCount()
        val nth = HashMap<String, Int>()
        val inOrder = listed.map { it to nth.merge(ArtistKey.of(it.first), 1, Int::plus)!! }
            .sortedWith(compareByDescending<Pair<Pair<String, String>, Int>> { times[SongKey.of(it.first.first, it.first.second)] ?: 0 }.thenBy { it.second > PER_ARTIST_FIRST })
            .map { it.first }
        if (span == null) {
            inOrder.forEach { add(it.first, it.second) }
        } else {
            // Years, for the first songs: [firstFew] has MusicBrainz confirm each one, about a song a second, so the
            // order matters. A song whose own tags name a year or decade inside them goes first. The
            // genre's songs most likely to be of the years are read first: the ones Last.fm also lists under the
            // decade, the ones by an artist it lists there, and the best-known songs of the artists MusicBrainz
            // files under the genre in those years.
            val decade = MixFit.decadesIn(span).each { askNow { lastFm.getTagTopTracks(it, LIST) }.orEmpty() }.flatten()
            val ofDecade = decade.mapTo(HashSet()) { SongKey.of(it.artist, it.title) }
            val decadeArtists = decade.mapTo(HashSet()) { ArtistKey.of(it.artist) }
            inOrder.filter { SongKey.of(it.first, it.second) in ofDecade }.forEach { add(it.first, it.second) }
            inOrder.filter { ArtistKey.of(it.first) in decadeArtists }.forEach { add(it.first, it.second) }
            val era = if (early) emptyList() else withTimeoutOrNull(QUICK_MB_MS) { eraArtists(genres, span) }.orEmpty().take(QUICK_ERA)
            era.mapTo(filed) { ArtistKey.of(it) }
            val theirs = era.each { a -> askNow { lastFm.getArtistTopTracks(a, LIST) }.orEmpty().take(QUICK_PER_ARTIST) }
            era.indices.filter { theirs[it].isNotEmpty() }.sortedByDescending { n -> theirs[n].maxOf { it.playcount } }
                .forEach { n -> theirs[n].forEach { add(era[n], it.title) } }
            inOrder.forEach { add(it.first, it.second) }
        }

        val fits = ArrayList<Song>()
        val tagged = ConcurrentHashMap.newKeySet<String>() // songs whose own tags name the years
        var looked = 0
        if (gates.isEmpty()) {
            cands.values.mapTo(fits) { Song(it.artist, it.title, 1f, near = nearOf[SongKey.of(it.artist, it.title)] ?: 0f) }
        }
        for (chunk in if (gates.isEmpty()) emptyList() else cands.values.take(if (early) QUICK_CHUNK else QUICK_READS).chunked(QUICK_CHUNK)) {
            // Enough songs, from enough artists that the two-an-artist rule still leaves a whole mix.
            if (fits.size >= want && fits.distinctBy { ArtistKey.of(it.artist) }.size >= want / 2) break
            looked += chunk.size
            chunk.each { c ->
                val key = SongKey.of(c.artist, c.title)
                val own = askNow { lastFm.getTrackTopTags(c.artist, c.title) } ?: return@each null
                // A song with too few tags of its own is left to the full build, unless it was asked for by a seed
                // or is by an artist MusicBrainz files under the genre in the years (Last.fm has no tags at all
                // for many older songs, well-known ones too): those are read by their artist's tags.
                val artist = when {
                    own.size >= MixFit.OWN_TAGS -> emptyList()
                    key in nearOf || ArtistKey.of(c.artist) in filed -> askNow { lastFm.getArtistTopTags(c.artist) }.orEmpty()
                    else -> return@each null
                }
                // Years: a song whose own tags name other years is not asked about; one whose tags name these goes first.
                if (span != null && MixFit.datedOutside(own, span)) return@each null
                if (span != null && MixFit.datedIn(own, span)) tagged += key
                val read = MixFit.tagsOf(own, artist)
                val mood = ranks.maxOfOrNull { m -> MixFit.carry(read, m).takeIf { it > 0f }?.let { 0.5f + 0.5f * it } ?: 0f } ?: 0f
                Song(c.artist, c.title, MixFit.fit(read, gates), own = own.size >= MixFit.OWN_TAGS, mood = mood, near = nearOf[key] ?: 0f)
            }.filterNotNull().filterTo(fits) { it.fit > 0f }
        }

        val seed = DailyShuffle.seed(picks.key, today())
        val ranked = fits.sortedWith(
            compareByDescending<Song> { SongKey.of(it.artist, it.title) in tagged }.thenByDescending {
                it.fit + MOOD_RANK * it.mood + NEAR_RANK * it.near +
                    JITTER * Random(seed xor SongKey.of(it.artist, it.title).hashCode().toLong()).nextFloat()
            },
        )
        return Built(ranked, looked)
    }

    /** The [seeds] the listener renamed (Edit details), each with the names it came with. */
    private suspend fun asTheyCame(seeds: List<Seed>): Map<Seed, Seed> {
        val renamed = renamedSongs?.all().orEmpty()
        return seeds.mapNotNull { s -> renamed.firstOrNull { it.isCalled(s.title, s.artist) }?.cameAs?.let { s to Seed(it.artist, it.title) } }.toMap()
    }

    /** The songs played alongside [seed]: by the names it [came] with first, by the listener's when Last.fm has nothing there. */
    private suspend fun playedBeside(seed: Seed, came: Seed?, read: suspend (Seed) -> List<LastFmSimilarTrack>?): List<LastFmSimilarTrack> =
        came?.let { read(it) }.orEmpty().ifEmpty { read(seed).orEmpty() }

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
            val came = asTheyCame(picks.seeds)
            val theirs = (picks.seeds + came.values).mapTo(HashSet()) { SongKey.of(it.artist, it.title) }
            val beside = picks.seeds.each { s -> playedBeside(s, came[s]) { ask { lastFm.getSimilarTracks(it.artist, it.title, NEIGHBOURS) } } }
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

    /**
     * The years [songs] first came out, for those that first came out in [span]: several songs to one MusicBrainz
     * question, because one song a question is a song a second. It asks for their recordings from inside the
     * years, then for any from before them; a song has a year here only with one inside and none before. When
     * an answer cannot hold every recording, the songs are asked about again in smaller groups.
     */
    internal suspend fun firstYears(songs: List<Song>, span: IntRange): Map<String, Int> {
        val out = HashMap<String, Int>()
        val ask = songs.filter { s ->
            val known = years[SongKey.of(s.artist, s.title)]
            if (known != null && known in span) out[SongKey.of(s.artist, s.title)] = known
            known == null
        }
        if (ask.isEmpty()) return out
        if (ask.size == 1) {
            val s = ask.single()
            firstYear(s.artist, s.title, span.first)?.takeIf { it in span }?.let { out[SongKey.of(s.artist, s.title)] = it }
            return out
        }
        // An answer holds a hundred recordings. When there are more, a much-recorded song has crowded the others
        // out, so the songs are asked about again in two halves (down to one at a time).
        suspend fun halves(them: List<Song>) = them.chunked((them.size + 1) / 2).forEach { out += firstYears(it, span) }
        fun cut(answer: JsonObject) = (runCatching { answer["count"]?.jsonPrimitive?.int }.getOrNull() ?: 0) > recordings(answer).size
        val any = ask.joinToString(" OR ") { "(recording:\"${escapeLucene(it.title)}\" AND artist:\"${escapeLucene(it.artist)}\")" }
        val inside = search("($any) AND firstreleasedate:[${span.first} TO ${span.last}-12-31]", 100) ?: return out
        if (cut(inside)) return out.also { halves(ask) }
        val found = earliest(inside, ask)
        if (found.isEmpty()) return out
        val before = search("($any) AND firstreleasedate:[1000 TO ${span.first - 1}-12-31]", 100) ?: return out
        if (cut(before)) return out.also { halves(ask.filter { SongKey.of(it.artist, it.title) in found }) }
        val older = earliest(before, ask)
        found.forEach { (key, year) ->
            years[key] = older[key] ?: year
            if (key !in older) out[key] = year
        }
        return out
    }

    /** The earliest year among [answer]'s recordings of each of [songs] (same title, credited to the same artist). */
    private fun earliest(answer: JsonObject?, songs: List<Song>): Map<String, Int> {
        val asked = songs.mapTo(HashSet()) { SongKey.of(it.artist, it.title) }
        val out = HashMap<String, Int>()
        recordings(answer).forEach { r ->
            val title = r["title"]?.jsonPrimitive?.content ?: return@forEach
            val year = r["first-release-date"]?.jsonPrimitive?.content?.take(4)?.toIntOrNull() ?: return@forEach
            credits(r).map { SongKey.of(it, title) }.filter { it in asked }.forEach { out.merge(it, year, ::minOf) }
        }
        return out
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
     * One Last.fm read. Stash's Last.fm proxy lets one network ask 120 new things a minute (answers it already has
     * are free). A mix's first songs ([urgent], at most [QUICK_READS] and a few lists) are never made to wait: that
     * is what brings them back in seconds. The full build keeps to [PER_MINUTE] new reads in any minute, counting
     * the urgent ones, so the two together stay inside the proxy's allowance; past that a read waits for the
     * oldest to be a minute old. An answer that came back at once was a kept one and is not counted. A rate limit
     * waits [LIMITED_MS] and asks once more. Null: no answer (not the same as an empty one, which is "not found").
     */
    private suspend fun <T> askNow(read: suspend () -> Result<List<T>>): List<T>? = ask(urgent = true, read)

    private suspend fun <T> ask(urgent: Boolean = false, read: suspend () -> Result<List<T>>): List<T>? {
        repeat(2) { attempt ->
            // The turn is booked under the lock and waited for outside it: a full build waiting its turn must not
            // hold up a new mix's first songs (it did: they queued behind it for half a minute).
            var wait = 0L
            val turn = pace.withLock {
                val at = now()
                recent.removeAll { at - it >= MINUTE_MS }
                if (!urgent && recent.size >= PER_MINUTE) {
                    // The read that has to be a minute old for there to be room for this one.
                    wait = (recent.sorted()[recent.size - PER_MINUTE] + MINUTE_MS - at).coerceAtLeast(0)
                }
                (at + wait).also { recent += it }
            }
            if (wait > 0) delay(wait)
            val started = now()
            val answer = (if (urgent) gateNow else gate).withPermit { read() }
            if (now() - started < KEPT_MS) pace.withLock { recent.remove(turn) }
            answer.getOrNull()?.let { return it }
            if (!answer.isTransientLastFmFailure()) return emptyList()
            if (attempt == 0 && answer.isLastFmRateLimited()) delay(LIMITED_MS) else return null
        }
        return null
    }

    /** [f] for each, at once, in the same order: how many reads run at a time is [ask]'s to keep. */
    private suspend fun <A, B> List<A>.each(f: suspend (A) -> B): List<B> = coroutineScope {
        map { a -> async { f(a) } }.awaitAll()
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
        const val PARALLEL = 3
        const val PARALLEL_NOW = 6
        const val PER_MINUTE = 45
        const val MINUTE_MS = 60_000L
        const val QUICK_WANT = 45
        const val QUICK_PAGES = 3
        const val PER_ARTIST_FIRST = 2
        const val QUICK_READS = 72
        const val QUICK_CHUNK = 24
        const val QUICK_ARTISTS = 12
        const val QUICK_ERA = 24
        const val QUICK_DATED = 64
        const val QUICK_GROUP = 8
        const val QUICK_MB_MS = 20_000L
        const val QUICK_PER_ARTIST = 3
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
