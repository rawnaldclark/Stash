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
import com.stash.core.data.recs.OneSong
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
import java.util.concurrent.atomic.AtomicInteger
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
 * - each pick's top songs, the ones likeliest to be every pick first;
 * - the top songs of the artists who have one that fits, and of the ones whose own tags are every genre at once;
 * - for years, those artists' songs MusicBrainz dates inside them.
 * Looking stops once enough songs fit, or after [QUESTIONS] new questions to Last.fm, so a mix few songs fit comes back short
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

    /** [songs] best first, every one fitting; [looked] is how many songs were read to find them. [answered]: Last.fm was there to the end. */
    data class Built(val songs: List<Song>, val looked: Int, val answered: Boolean = true) {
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

    /**
     * The mix's songs, best first: at least [want] an artist's few can fill, when there are that many. Until it has [soon] of them
     * somebody is waiting for the mix, so it asks faster and hands the finds over a few at a time ([each]); the rest is for the days
     * after. [known] are songs the mix has or had ([OneSong.isKnown]), which are no finds, and [had] the artists ([ArtistKey]) of its earlier finds, who
     * are likely to have more. [most] is how many new questions it may ask Last.fm.
     */
    suspend fun build(
        picks: MixPicks, want: Int = WANT, soon: Int = 0, known: Set<String> = emptySet(), had: Set<String> = emptySet(), most: Int = QUESTIONS,
        each: suspend (Built) -> Unit = {},
    ): Built {
        if (picks.blend && picks.genres.size > 1) {
            val n = picks.genres.size
            suspend fun parts(want: Int, soon: Int) = picks.genres.map { one(picks.copy(genres = listOf(it), blend = false), want / n + 1, soon, known, had, most / n) {} }
            // Both genres' first songs before either's later ones: what is read once is kept, so the second round asks only for more.
            if (soon > 0) each(taken(parts(soon, soon)))
            return taken(parts(want, 0))
        }
        return one(picks, want, soon, known, had, most, each)
    }

    /** The genres' songs in turns, each song once ([OneSong]). */
    private fun taken(parts: List<Built>): Built {
        val once = OneSong.Once()
        return Built(turns(parts.map { it.songs }).filter { once.add(it.artist, it.title) }, parts.sumOf { it.looked }, parts.all { it.answered })
    }

    /**
     * [plays]: Last.fm's play count, known only for a song found on its artist's own list; 0 = not known. [inside]: MusicBrainz has a
     * recording of it from the mix's years.
     */
    private class Cand(val artist: String, val title: String, val plays: Int, val inside: Boolean = false)

    /**
     * The songs a search has come across, beside the [known] ones: a song's radio edit is the song. A remix is its own, except where
     * the year counts ([dated]): MusicBrainz is asked by the song's name, so it would give a new remix the old song's year.
     */
    private class Seen(private val known: Set<String>, private val dated: Boolean) {
        private val once = OneSong.Once()
        private val names = HashSet<String>()

        /** Whether it is new, and from now on it isn't. */
        fun add(artist: String, title: String): Boolean {
            val name = SongKey.of(artist, title)
            if (dated && name in names || OneSong.isKnown(known, artist, title) || !once.add(artist, title)) return false
            names += name
            return true
        }

        fun forget(artist: String, title: String) {
            names -= SongKey.of(artist, title)
            once.forget(artist, title)
        }
    }

    /**
     * A mix's first songs, in seconds: what someone who has just pressed "Make the mix" waits for. [build] goes as far as it takes
     * and may take minutes; this reads only the songs Last.fm lists under each pick (for years, the songs whose own tags name a year
     * or decade inside them), a few at once, and stops as soon as [want] fit. The same rule decides who is in: the song's own tags
     * carry every genre. [build] runs afterwards, for the deeper pool the mix's later days draw on; what was read here it has for free.
     */
    suspend fun quick(picks: MixPicks, want: Int = QUICK_WANT, early: Boolean = false, known: Set<String> = emptySet()): Built = quick(picks, want, early, known, Spent())

    private suspend fun quick(picks: MixPicks, want: Int, early: Boolean, known: Set<String>, spent: Spent): Built {
        if (picks.blend && picks.genres.size > 1) {
            return taken(picks.genres.map { quickOne(picks.copy(genres = listOf(it), blend = false), want / picks.genres.size + 1, early, known, spent) })
        }
        return quickOne(picks, want, early, known, spent)
    }

    /**
     * [quick]'s songs a few at a time, each group as soon as it is ready: at once for a mix without years; for one
     * with years, as MusicBrainz confirms each song first came out in them (tags alone put a 1975 song in the
     * 80s too often). The songs are asked about in turns by artist, so the first ones are not three bands' worth.
     * It starts with a small read (one group of the songs likeliest to be of the years), so the first songs are
     * confirmed within seconds, and then goes through the whole first pass. At most [QUICK_DATED] songs of each
     * are asked about, so this ends within a minute or so.
     */
    suspend fun firstFew(picks: MixPicks, note: (String) -> Unit = {}, known: Set<String> = emptySet(), each: suspend (Built) -> Unit) {
        val span = picks.years
        if (span == null) {
            val first = quick(picks, known = known)
            if (first.songs.isNotEmpty()) each(first)
            return
        }
        val asked = HashSet<String>()
        val spent = Spent()
        for (early in listOf(true, false)) {
            val began = now()
            val songs = quick(picks, QUICK_WANT, early, known, spent).songs.filter { SongKey.of(it.artist, it.title) !in asked }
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
    private suspend fun quickOne(picks: MixPicks, want: Int, early: Boolean, known: Set<String>, spent: Spent): Built {
        suspend fun <T> askNow(read: suspend () -> Result<List<T>>): List<T>? = ask(Int.MAX_VALUE, spent, read)
        val words = picks.words
        if (words.isEmpty() && picks.seeds.isEmpty()) return Built(emptyList(), 0)
        val genres = words.filter { !it.isMood }
        val gates = genres.ifEmpty { words }
        val ranks = if (genres.isEmpty()) emptyList() else words.filter { it.isMood }
        val span = picks.years
        // Years without a genre: there is no list of the years' songs to start from, so that is left to the full build.
        if (span != null && genres.isEmpty()) return Built(emptyList(), 0)

        val cands = ArrayList<Cand>()
        val seen = Seen(known, dated = span != null)
        fun add(artist: String, title: String) {
            if (seen.add(artist, title)) cands += Cand(artist, title, 0)
        }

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
        val listed = OneSong.Once().let { once -> turns(lists.map { l -> l.map { it.artist to it.title } }).filter { once.add(it.first, it.second) } }
        // A song on more of the lists is likelier to be every pick at once: those are read first. Then in the
        // lists' own order (the songs most people tagged lead it), an artist's third song and on after everyone's
        // first two: a mix takes two an artist, so the few reads there are go to songs it can use.
        val times = lists.flatMap { l -> l.map { SongKey.of(it.artist, it.title) }.distinct() }.groupingBy { it }.eachCount()
        // For a mix that is several picks at once, an artist on every pick's lists comes before one on some of them.
        val onAll = if (gates.size < 2) emptyMap() else {
            val theirs = gates.each { g -> g.says.flatMapTo(HashSet()) { t -> askNow { lastFm.getTagTopArtists(t, LIST) }.orEmpty().map { ArtistKey.of(it.name) } } }
            listed.map { ArtistKey.of(it.first) }.distinct().associateWith { a ->
                gates.indices.count { g -> a in theirs[g] || gates[g].says.any { t -> lists[tags.indexOf(t)].any { ArtistKey.of(it.artist) == a } } }
            }
        }
        val nth = HashMap<String, Int>()
        val inOrder = listed.map { it to nth.merge(ArtistKey.of(it.first), 1, Int::plus)!! }
            .sortedWith(
                compareByDescending<Pair<Pair<String, String>, Int>> { times[SongKey.of(it.first.first, it.first.second)] ?: 0 }
                    .thenByDescending { onAll[ArtistKey.of(it.first.first)] ?: 0 }.thenBy { it.second > PER_ARTIST_FIRST },
            )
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
            cands.mapTo(fits) { Song(it.artist, it.title, 1f, near = nearOf[SongKey.of(it.artist, it.title)] ?: 0f) }
        }
        for (chunk in if (gates.isEmpty()) emptyList() else cands.take(if (early) QUICK_CHUNK else QUICK_READS).chunked(QUICK_CHUNK)) {
            // Enough songs, from enough artists that the two-an-artist rule still leaves a whole mix.
            if (fits.size >= want && fits.distinctBy { ArtistKey.of(it.artist) }.size >= want / 2) break
            if (spent.asked.get() + chunk.size > QUICK_QUESTIONS) break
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

    private suspend fun one(picks: MixPicks, want: Int, soon: Int, known: Set<String>, had: Set<String>, most: Int, each: suspend (Built) -> Unit): Built =
        if (picks.words.isEmpty() && picks.seeds.isEmpty()) Built(emptyList(), 0)
        else Search(picks, want, soon, known, had, most, each).run()

    /** An artist as a search knows them so far; [at] is their place among everyone it came across. */
    private class Act(val name: String, val at: Int) {
        /** How likely their songs are every pick, and [hint], the same said finer, by their places on the lists. */
        var guess = Guess.Some
        var hint = 0f

        /** Their tags, once read; how much those say the pick they say least ([MixFit.carry]), and how good a source that makes them. */
        var tags: List<LastFmTag>? = null
        var least = 0f
        var lean = 0f

        /** Of their songs that were read: the ones that fit, the ones that don't, and the ones that would but are from other years. */
        var fits = 0
        var misses = 0
        var outside = 0

        /** Their tags were asked for, and their own top songs. */
        var read = false
        var asked = false
        val waiting = ArrayList<Cand>()
    }

    /**
     * What is known of an artist before a song of theirs is read says how likely it fits: the mix had one before, they are on every
     * pick's list, on some, only beside a song the mix should sound like, or their own tags carry every pick, or don't. [chance] is
     * what is assumed until songs were read, and an artist [worthATry] gets one however the others did.
     */
    private enum class Guess(val chance: Float, val worthATry: Boolean = false) {
        Had(.8f, true), Every(.75f, true), Some(.3f), Beside(.5f), Read(.7f, true), No(.03f)
    }

    /**
     * One search. Nothing is asked before it is needed: the songs likeliest to fit are read first, by the lists they and their artists
     * are on, and what was read says what to read next. An artist one of whose songs fits is asked for more; one whose songs don't
     * is left alone, and nobody is read past the few songs a mix may take of them.
     *
     * The search before this one asked for 300 artists' tags before it read its first song: seven minutes, at 45 questions a minute.
     */
    private inner class Search(
        private val picks: MixPicks, private val want: Int, private val soon: Int, known: Set<String>, private val had: Set<String>, private val most: Int,
        private val each: suspend (Built) -> Unit,
    ) {
        private val words = picks.words
        private val genres = words.filter { !it.isMood }

        // A mood ranks the songs that are the genres; it only decides who is in when the mix has no genre.
        private val gates = genres.ifEmpty { words }
        private val moods = if (genres.isEmpty()) emptyList() else words.filter { it.isMood }
        private val span = picks.years

        private val acts = LinkedHashMap<String, Act>()
        private val seen = Seen(known, dated = span != null)
        private val nearOf = HashMap<String, Float>()

        /** The songs and artists on the moods' lists. */
        private val moodSongs = HashSet<String>()
        private val moodActs = HashSet<String>()

        /** The artists MusicBrainz files under the genre in the mix's years. */
        private val era = HashSet<String>()

        /** By guess, how many songs were read and how many of them fit. */
        private val reads = IntArray(Guess.entries.size)
        private val hits = IntArray(Guess.entries.size)
        private val fits = ArrayList<Song>()

        /** Songs that fit but for their year, which MusicBrainz has the last word on, and how many it was asked about. */
        private val undated = ArrayList<Pair<Act, Song>>()
        private var dated = 0
        private var looked = 0

        /** How many of [fits] were handed over already. */
        private var handed = 0
        private var moodAsked = 0

        /** How many fit of each chunk that was read. */
        private val came = ArrayDeque<Int>()
        private val spent = Spent()

        /** What each song that fits says of itself, to rank the ones no mood is said of. */
        private val said = HashMap<String, List<LastFmTag>>()

        private fun act(name: String) = acts.getOrPut(ArtistKey.of(name)) { Act(name, acts.size) }
        private fun add(artist: String, title: String, plays: Int = 0, inside: Boolean = false) {
            val a = act(artist) // an artist whose song the mix has already may have more
            if (seen.add(artist, title)) a.waiting += Cand(artist, title, plays, inside)
        }

        /** The finds a mix can draw on: an artist's fifth song never gets into the queue. */
        private val usable get() = acts.values.sumOf { minOf(it.fits, PER_ACT) }
        private suspend fun <T> ask(read: suspend () -> Result<List<T>>): List<T>? = ask(if (usable < soon) PER_MINUTE_SOON else PER_MINUTE, spent, read)

        private val answered get() = spent.silent.get() < SILENT

        /** Another round of questions is worth it: there are songs and questions left, and Last.fm answers. */
        private val goOn get() = spent.asked.get() < most && dated < VERIFY && answered

        suspend fun run(): Built {
            lists()
            if (gates.isEmpty()) {
                // Only "sounds like" songs were asked for: there is nothing to read a song's tags against.
                acts.values.flatMap { a -> a.waiting.map { a to Song(it.artist, it.title, 1f, near = nearOf[SongKey.of(it.artist, it.title)] ?: 0f) } }
                    .sortedByDescending { it.second.near }.let { if (span == null) it.mapTo(fits) { s -> s.second } else undated += it }
                while (undated.isNotEmpty() && fits.size < want && dated < VERIFY) { date(); hand() }
                return Built(ranked(fits), 0, answered)
            }
            while (goOn) {
                // With enough songs that are the genres, the mood's own are still looked for, among the artists who are on its lists.
                val moodOnly = usable >= want
                if (moodOnly && fits.count { it.mood >= 0.5f } >= (if (moods.isEmpty()) 0 else MOOD_WANT)) break
                // Songs that hardly ever fit are read only once there is nobody left to ask for better ones.
                val some = likeliest(moodOnly)
                val good = some.filter { (a, c) -> chance(a) * tagged(c) >= LIKELY }
                if (good.size < CHUNK / 2 && widen(moodOnly)) continue
                // Years have few artists. With none left, the ones that fit are read further: the queue takes the best few songs of each.
                val next = good.ifEmpty { some }.ifEmpty { if (span == null || moodOnly) some else likeliest(moodOnly = false, most = PER_ARTIST) }
                if (next.isEmpty()) break
                val askedBefore = spent.asked.get()
                val fit = read(next)
                while (undated.size >= QUICK_GROUP || undated.isNotEmpty() && usable < soon) date()
                // Songs the phone still knows from the last search cost nothing, and say nothing about the ones after them.
                if (spent.asked.get() - askedBefore >= next.size / 2) came.addLast(fit)
                hand()
                // The lists have run dry: what is still to read hardly ever fits. Songs of other years are most of what a mix of years reads.
                if (usable >= soon && came.size >= DRY && came.takeLast(DRY).sum() < DRY * CHUNK / (if (span == null) 8 else 20)) break
            }
            while (undated.isNotEmpty() && dated < VERIFY) date()
            trace(Guess.entries.joinToString(" ", "${picks.key}: ") { "$it ${hits[it.ordinal]}/${reads[it.ordinal]}" } + ", $usable to use")
            return Built(ranked(fits), looked, answered)
        }

        /** Each pick's lists: a page of artists, and the pages of songs a mix's first songs were read from, which the phone still has. */
        private suspend fun lists() {
            if (picks.seeds.isNotEmpty()) {
                val came = asTheyCame(picks.seeds)
                val theirs = (picks.seeds + came.values).mapTo(HashSet()) { SongKey.of(it.artist, it.title) }
                val beside = picks.seeds.each { s -> playedBeside(s, came[s]) { ask { lastFm.getSimilarTracks(it.artist, it.title, NEIGHBOURS) } } }
                beside.flatten().forEach { n ->
                    val k = SongKey.of(n.artist, n.title)
                    if (k !in theirs) nearOf.merge(k, n.match / picks.seeds.size, Float::plus)
                }
                beside.flatten().distinctBy { SongKey.of(it.artist, it.title) }.filter { SongKey.of(it.artist, it.title) in nearOf }
                    .sortedByDescending { nearOf[SongKey.of(it.artist, it.title)] }.forEach { add(it.artist, it.title) }
            }
            val says = moods.flatMap { it.says }.distinct()
            val moodList = turns(says.each { ask { lastFm.getTagTopTracks(it, LIST) }.orEmpty() })
            moodList.forEach { moodSongs += SongKey.of(it.artist, it.title); moodActs += ArtistKey.of(it.artist) }
            says.each { ask { lastFm.getTagTopArtists(it, LIST) }.orEmpty() }.forEach { l -> l.forEach { moodActs += ArtistKey.of(it.name) } }
            // For each pick, how sure its lists are of an artist: its own list by place, its songs' list a little less.
            val sure = gates.map { HashMap<String, Float>() }
            val songs = gates.mapIndexed { i, g ->
                val pages = g.says.flatMap { t -> (1..QUICK_PAGES).map { t to it } }.each { (t, p) -> ask { lastFm.getTagTopTracks(t, LIST, p) }.orEmpty() }
                g.says.each { ask { lastFm.getTagTopArtists(it, LIST) }.orEmpty() }.forEach { l ->
                    l.forEachIndexed { n, a -> sure[i].merge(ArtistKey.of(act(a.name).name), 1f - n / 200f, ::maxOf) }
                }
                pages.flatten().onEach { sure[i].merge(ArtistKey.of(it.artist), .7f, ::maxOf) }
            }
            if (span == null) {
                turns(songs).forEach { add(it.artist, it.title) }
            } else {
                // Last.fm's lists of a genre are mostly today's. The artists MusicBrainz files under it in those years come first, and
                // of the lists' songs only theirs, and the ones Last.fm has under the decade too: any song read has to be dated.
                eraArtists(genres, span).forEach { a -> ArtistKey.of(act(a).name).let { k -> era += k; sure.forEach { it.merge(k, .8f, ::maxOf) } } }
                val decade = MixFit.decadesIn(span).each { ask { lastFm.getTagTopTracks(it, LIST) }.orEmpty() }.flatten().mapTo(HashSet()) { ArtistKey.of(it.artist) }
                turns(songs).forEach { if (ArtistKey.of(it.artist).let { k -> k in era || k in decade }) add(it.artist, it.title) }
            }
            moodList.forEach { if (sure.all { l -> ArtistKey.of(it.artist) in l } && (span == null || ArtistKey.of(it.artist) in era)) add(it.artist, it.title) }
            for ((key, a) in acts) {
                val on = sure.count { key in it }
                a.guess = if (key in had) Guess.Had else if (on == gates.size) Guess.Every else if (on > 0) Guess.Some else Guess.Beside
                a.hint = sure.fold(1f) { h, s -> h * (s[key] ?: .1f) } * (if (key in moodActs) 1.5f else 1f) * (if (key in era) 2f else 1f)
            }
        }

        private fun chance(a: Act): Float {
            val g = a.guess.ordinal
            val first = ((hits[g] + 3 * a.guess.chance) / (reads[g] + 3)).coerceAtLeast(if (a.guess.worthATry) LIKELY else 0f)
            val n = a.fits + a.misses + a.outside
            return if (n > 0) (a.fits + first) / (n + 1) else if (a.guess == Guess.Read) (first * (.3f + 1.4f * a.least)).coerceAtLeast(LIKELY) else first
        }

        /** How likely a song has tags of its own to judge it by, by its play count where that is known: hardly anyone tags a song few play. */
        private fun tagged(c: Cand): Float = if (c.plays == 0) 1f else FEW_PLAYS + (1 - FEW_PLAYS) * (c.plays / KNOWN_PLAYS.toFloat()).coerceAtMost(1f)

        /** The next songs to read: a chunk of the likeliest, at most two of an artist, and none of one who has [most] already. */
        private fun likeliest(moodOnly: Boolean, most: Int = PER_ACT): List<Pair<Act, Cand>> = acts.values
            .filter { it.fits < most && it.waiting.isNotEmpty() }
            .flatMap { a ->
                val likely = chance(a)
                val ofMood = ArtistKey.of(a.name) in moodActs
                fun listed(c: Cand) = SongKey.of(c.artist, c.title) in moodSongs
                a.waiting.filter { !moodOnly || ofMood || listed(it) }.sortedByDescending { listed(it) }.take(minOf(2, most - a.fits)).mapIndexed { n, c ->
                    val mood = if (listed(c)) 1.4f else if (ofMood) 1.2f else 1f
                    Triple(a, c, likely * tagged(c) * mood + NEAR_FIRST * (nearOf[SongKey.of(c.artist, c.title)] ?: 0f) - n * .05f - a.at * .0003f)
                }
            }
            .sortedByDescending { it.third }.take(CHUNK).map { it.first to it.second }

        /**
         * More songs to choose from: the own top songs of the artists who had one that fits, now or before, and of the next artists on
         * the picks' lists, whose tags are read first (one question, before the one for their songs). False: there is nobody left.
         */
        private suspend fun widen(moodOnly: Boolean): Boolean {
            val more = ArrayList<Act>()
            if (moodOnly) {
                if (moodAsked >= MOOD_ACTS) return false
                val ofMood = acts.values.filter { it.guess == Guess.Every && ArtistKey.of(it.name) in moodActs && !it.asked && it.fits < PER_ACT }
                more += ofMood.filter { it.fits > 0 && it.waiting.isEmpty() }.sortedByDescending { it.fits }.take(WIDEN)
                more += (ofMood - more.toSet()).sortedByDescending { it.hint }.take(WIDEN - more.size)
                moodAsked += more.size
                if (more.isEmpty()) return false
            } else {
                val open = acts.values.filter { !it.asked && it.fits < PER_ACT && it.waiting.isEmpty() }
                more += open.filter { it.fits > 0 || it.guess == Guess.Had }.sortedByDescending { it.fits }.take(WIDEN)
                if (more.size < WIDEN) {
                    val new = open.filter { it.fits + it.misses == 0 && it !in more }
                    val unread = new.filter { !it.read && it.hint > 0f }.sortedByDescending { it.hint }.take(WIDEN)
                    unread.each { learn(it) }
                    more += new.filter { it.lean > 0f }.sortedByDescending { it.lean }.take(WIDEN - more.size)
                    if (more.isEmpty()) return unread.isNotEmpty()
                }
            }
            more.each { a ->
                a.asked = true
                a.outside = 0
                // For years, only the songs MusicBrainz dates inside them are worth a read.
                val inside = if (span == null) null else titlesIn(a.name, span).orEmpty().ifEmpty { return@each emptyList() }
                val top = ask { lastFm.getArtistTopTracks(a.name, if (inside == null) DEEP else LIST) }.orEmpty()
                if (inside == null) top else top.filter { TrackCanonical.title(it.title) in inside }
            }.forEach { l -> l.take(PER_ARTIST).forEach { add(it.artist, it.title, it.playcount, inside = span != null) } }
            return true
        }

        private suspend fun learn(a: Act): List<LastFmTag> {
            a.tags?.let { return it }
            a.read = true
            val tags = ask { lastFm.getArtistTopTags(a.name) } ?: return emptyList()
            a.tags = tags
            val carried = gates.map { MixFit.carry(tags, it, minWeight = 0f) }
            a.least = carried.min()
            // Last.fm's list of a small genre is led by artists hardly anyone plays, whose one tag is the genre. An artist many
            // people tagged has a long tag list: the known ones go first.
            val known = KNOWN_FLOOR + (1 - KNOWN_FLOOR) * (tags.size.toDouble() / KNOWN_TAGS).coerceAtMost(1.0)
            val mood = if (moods.isEmpty()) 1.0 else MOOD_FLOOR + moods.sumOf { MixFit.carry(tags, it, minWeight = 0f).toDouble() }
            // A pick their tags hardly say is one their songs' tags don't.
            a.lean = if (a.least < MixFit.MIN_WEIGHT) 0f else (sqrt(carried.fold(1.0) { p, c -> p * c }.pow(1.0 / gates.size)) * known * mood).toFloat()
            if (a.fits + a.misses == 0) a.guess = if (a.lean > 0f) Guess.Read else Guess.No
            return tags
        }

        /** Reads [songs]' own tags and keeps the ones that fit; how many do, whatever their year. */
        private suspend fun read(songs: List<Pair<Act, Cand>>): Int {
            var fitting = 0
            looked += songs.size
            songs.forEach { (a, c) -> a.waiting.remove(c) }
            // No answer is not "no tags": a song Last.fm didn't answer for is not judged this time.
            val answers = songs.each { (_, c) -> ask { lastFm.getTrackTopTags(c.artist, c.title) } }
            // A song nobody tagged counts only when its artist's listeners plainly play it, or it is played alongside a song the mix
            // was asked to sound like; then its artist's tags are read.
            fun counts(c: Cand, own: List<LastFmTag>) = own.size >= MixFit.OWN_TAGS || c.plays >= KNOWN_PLAYS || SongKey.of(c.artist, c.title) in nearOf
            songs.filterIndexed { i, (_, c) -> answers[i]?.let { it.size < MixFit.OWN_TAGS && counts(c, it) } == true }.map { it.first }.distinct().each { learn(it) }
            songs.forEachIndexed { i, (a, c) ->
                val own = answers[i] ?: return@forEachIndexed
                val key = SongKey.of(c.artist, c.title)
                val read = MixFit.tagsOf(own, if (own.size >= MixFit.OWN_TAGS) emptyList() else a.tags.orEmpty())
                val fit = if (counts(c, own)) MixFit.fit(read, gates) else 0f
                reads[a.guess.ordinal]++
                // From a genre's list, with too few tags to go by: it is read again when its artist's own list says how much it is played.
                if (c.plays == 0 && !counts(c, own)) { seen.forget(c.artist, c.title); return@forEachIndexed }
                // Nobody tagged this one, so nobody tagged the ones of theirs that are played less.
                if (c.plays > 0 && !counts(c, own)) a.waiting.removeAll { it.plays in 1..c.plays / 2 }
                if (fit <= 0f) { a.misses++; return@forEachIndexed }
                // A song whose own tags name other years is not asked about, unless MusicBrainz has it from these.
                if (span != null && !c.inside && MixFit.datedOutside(own, span)) { a.outside++; return@forEachIndexed }
                // The mood, by the song's own tags; failing that by its artist's, which says less.
                val mood = moods.maxOfOrNull { m ->
                    MixFit.carry(read, m).takeIf { it > 0f }?.let { 0.5f + 0.5f * it } ?: if (MixFit.carry(a.tags.orEmpty(), m, minWeight = 0f) > 0f) ARTIST_MOOD else 0f
                } ?: 0f
                if (moods.isNotEmpty()) said[key] = read
                fitting++
                val song = Song(c.artist, c.title, fit, own = own.size >= MixFit.OWN_TAGS, plays = c.plays, mood = mood, near = nearOf[key] ?: 0f)
                if (span == null) keep(a, song) else undated += a to song
            }
            return fitting
        }

        private fun keep(a: Act, song: Song) {
            hits[a.guess.ordinal]++
            a.fits++
            fits += song
        }

        /** Asks MusicBrainz about the next few songs' years at once: the ones that first came out in the mix's are in. */
        private suspend fun date() {
            val group = undated.take(QUICK_GROUP)
            undated.subList(0, group.size).clear()
            dated += group.size
            val found = firstYears(group.map { it.second }, span ?: return)
            for ((a, s) in group) found[SongKey.of(s.artist, s.title)]?.let { keep(a, s.copy(year = it)) } ?: a.outside++
        }

        /** Hands the newest finds over while the mix is short: [GROUP] at a time, or fewer when that completes it. */
        private suspend fun hand() {
            if (handed >= soon) return
            val new = fits.drop(handed)
            if (new.size < minOf(GROUP, soon - handed)) return
            handed = fits.size
            each(Built(ranked(new), looked))
        }

        // Best first; the day decides between songs that fit about as well, so tomorrow's mix opens differently.
        private fun ranked(songs: List<Song>): List<Song> {
            val seed = DailyShuffle.seed(picks.key, today())
            val near = nearMood()
            return songs.map { if (it.mood > 0f) it else it.copy(mood = near(it)) }.sortedWith(
                compareByDescending<Song> { it.own }.thenByDescending {
                    // A song people play ranks a little ahead of one nobody does, among songs that fit about as well.
                    it.fit + MOOD_RANK * it.mood + NEAR_RANK * it.near + KNOWN * (log10(it.plays + 1.0) / 6.0).coerceAtMost(1.0).toFloat() +
                        JITTER * Random(seed xor SongKey.of(it.artist, it.title).hashCode().toLong()).nextFloat()
                },
            )
        }

        /**
         * How near a song nobody tagged with the mood comes to it, up to [NEAR_MOOD]. Hardly any song is tagged with a mood, so what
         * the mood sounds like within the genres is taken from the ones here that are: the other tags they carry.
         */
        private fun nearMood(): (Song) -> Float {
            fun leading(s: Song) = said[SongKey.of(s.artist, s.title)].orEmpty().sortedByDescending { it.weight }.take(MixFit.LEADING)
            val profile = HashMap<String, Float>()
            fits.filter { it.mood >= 0.5f }.flatMap { leading(it) }.filter { t -> words.none { w -> w.says.any { MixFit.says(t.name, it) } } }
                .forEach { profile.merge(MixFit.spoken(it.name), it.weight, Float::plus) }
            val top = profile.entries.sortedByDescending { it.value }.take(PROFILE_TAGS).associate { it.key to it.value }
            val most = top.values.maxOrNull() ?: return { 0f }
            return { s ->
                val shared = leading(s).sumOf { (it.weight * (top[MixFit.spoken(it.name)] ?: 0f) / most).toDouble() }
                NEAR_MOOD * (shared / PROFILE_FULL).coerceAtMost(1.0).toFloat()
            }
        }
    }

    /** The new questions one search has asked (an answer the phone still had is free), and how many in a row got no answer. */
    private class Spent {
        val asked = AtomicInteger()
        val silent = AtomicInteger()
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
    private suspend fun <T> ask(perMinute: Int, spent: Spent, read: suspend () -> Result<List<T>>): List<T>? {
        repeat(2) { attempt ->
            // The turn is booked under the lock and waited for outside it: a full build waiting its turn must not
            // hold up a new mix's first songs (it did: they queued behind it for half a minute).
            var wait = 0L
            val turn = pace.withLock {
                val at = now()
                recent.removeAll { at - it >= MINUTE_MS }
                if (recent.size >= perMinute) {
                    // The read that has to be a minute old for there to be room for this one.
                    wait = (recent.sorted()[recent.size - perMinute] + MINUTE_MS - at).coerceAtLeast(0)
                }
                (at + wait).also { recent += it }
            }
            if (wait > 0) delay(wait)
            val started = now()
            val answer = (if (perMinute > PER_MINUTE) gateNow else gate).withPermit { read() }
            if (now() - started < KEPT_MS) pace.withLock { recent.remove(turn) } else spent.asked.incrementAndGet()
            if (answer.isSuccess || !answer.isTransientLastFmFailure()) {
                spent.silent.set(0)
                return answer.getOrNull().orEmpty()
            }
            spent.silent.incrementAndGet()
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
        const val WANT = 75

        /** Last.fm's (and the proxy's) largest list. */
        const val LIST = 100
        const val DEEP = 50
        const val PER_ARTIST = 12
        const val MOOD_WANT = 40
        const val MOOD_RANK = 0.6f
        const val NEAR_RANK = 1.0f
        const val NEIGHBOURS = 100
        const val ARTIST_MOOD = 0.3f
        const val KNOWN_PLAYS = 50_000
        const val NEAR_MOOD = 0.4f
        const val PROFILE_TAGS = 30
        const val PROFILE_FULL = 1.2
        const val KNOWN_TAGS = 25
        const val KNOWN_FLOOR = 0.2
        const val CHUNK = 12
        const val PARALLEL = 3
        const val PARALLEL_NOW = 6
        const val PER_MINUTE = 45

        /** While somebody waits for the mix's songs. The proxy lets one network ask 120; the finds' covers are looked up beside this. */
        const val PER_MINUTE_SOON = 75

        /** New questions a mix's first songs may take, which never wait for their turn: past 120 in a minute the proxy refuses. */
        const val QUICK_QUESTIONS = 110

        /** Questions in a row without an answer: Last.fm can't be reached, so what there is has to do. */
        const val SILENT = 24

        /** New questions one search may ask. */
        const val QUESTIONS = 240

        /** The most of an artist's songs that get into a mix's queue. */
        const val PER_ACT = 4

        /** Songs likelier than this to fit are read before the search widens. */
        const val LIKELY = 0.35f
        const val WIDEN = 6
        const val FEW_PLAYS = 0.4f

        /** Artists on a mood's lists whose songs are asked for, and the chunks in a row that say the lists have run dry. */
        const val MOOD_ACTS = 24
        const val DRY = 5
        const val GROUP = 6
        const val NEAR_FIRST = 0.3f
        const val MINUTE_MS = 60_000L
        const val QUICK_WANT = 45
        const val QUICK_PAGES = 3
        const val PER_ARTIST_FIRST = 2
        const val QUICK_READS = 72
        const val QUICK_CHUNK = 24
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
        const val MB_TRIES = 3
        const val MB_WAIT_MS = 4_000L
        const val ERA_TAGS = 4
        const val VERIFY = 150
        const val SURE = 90

        /** Lists read in turns: the first of each, then the second of each, and so on. */
        internal fun <T> turns(lists: List<List<T>>): List<T> =
            (0 until (lists.maxOfOrNull { it.size } ?: 0)).flatMap { i -> lists.mapNotNull { it.getOrNull(i) } }
    }
}
