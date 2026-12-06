package com.stash.core.data.radio.v2

import com.stash.core.common.primaryArtist
import com.stash.core.data.db.dao.TrackBlocklistDao
import com.stash.core.data.db.dao.TrackSkipEventDao
import com.stash.core.data.genre.GenreNormalizer
import com.stash.core.data.lastfm.LastFmApiClient
import com.stash.core.data.lastfm.LastFmTopTrack
import com.stash.core.data.prefs.RadioDepthPreference
import com.stash.core.data.radio.RadioEngine
import com.stash.core.data.radio.RadioEngineId
import com.stash.core.data.radio.RadioPreview
import com.stash.core.data.radio.RadioPreviewSong
import com.stash.core.data.radio.RadioPreviewer
import com.stash.core.data.radio.RadioSeed
import com.stash.core.data.radio.RadioStation
import com.stash.core.data.recs.ArtistFamilies
import com.stash.core.data.recs.ArtistFamily
import com.stash.core.data.recs.ArtistKey
import com.stash.core.data.recs.DailyShuffle
import com.stash.core.data.recs.Freshness
import com.stash.core.data.recs.SongKey
import com.stash.core.model.MusicSource
import com.stash.core.model.Track
import com.stash.core.model.YouTubeVideoId
import com.stash.data.ytmusic.YTMusicApiClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import java.time.LocalDate
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.random.Random

/**
 * The Stash radio, v2 (design 2026-12-04, measured against v1 on a broad drawn test set).
 *
 * What it changes from v1 ([com.stash.core.data.radio.RadioStationGenerator], kept as Stash Classic):
 * - **Several seeds:** songs, artists, a playlist. Artists near several seeds lead ([StationPlan.rank]).
 * - **Families aren't new artists:** the seeds' other names and side projects are taken out of the neighbours.
 * - **Past the obvious:** neighbours come from a band of ranks ([RadioDepth]), and each artist's song is drawn
 *   from its top 10, 25 or 50, not its 6 most famous.
 * - **Not the same songs every time:** a daily shuffle, and nothing you heard or skipped in the last 14 days.
 * - **The seed doesn't take every other song:** 1 in 6 in the opening, then 1 in 10.
 * - **Skips teach it:** an artist skipped early is moved back; skipped twice, it is gone from the station.
 */
@Singleton
class StashRadioEngine @Inject constructor(
    private val lastFm: LastFmApiClient,
    private val yt: YTMusicApiClient,
    private val families: ArtistFamilies,
    private val freshness: Freshness,
    private val skips: TrackSkipEventDao,
    private val blocklist: TrackBlocklistDao,
    private val depthPreference: RadioDepthPreference,
) : RadioEngine, RadioPreviewer {

    override val id: RadioEngineId = RadioEngineId.STASH

    /** Test seams: the clock and the day. */
    internal var now: () -> Long = System::currentTimeMillis
    internal var today: () -> LocalDate = { LocalDate.now() }

    /** A station built for the Start a radio sheet and not started yet. */
    private class Prepared(
        val seed: RadioSeed, val depth: RadioDepth, val day: LocalDate, val at: Long,
        val station: Station, val first: List<Track>,
    )

    private val preparedLock = Mutex()
    private var prepared: Prepared? = null

    private fun Prepared.serves(seed: RadioSeed, depth: RadioDepth) =
        this.seed == seed && this.depth == depth && day == today() && now() - at < PREVIEW_KEPT_MS

    private suspend fun build(seed: RadioSeed, depth: RadioDepth): Prepared {
        val station = Station(SeedSet.of(seed), depth)
        station.prepare()
        return Prepared(seed, depth, today(), now(), station, station.next(FIRST_BATCH))
    }

    /**
     * The station the sheet previewed, when it was for this seed and depth: the listener hears what they were shown,
     * and it starts at once. A station is used once, so the next start builds its own.
     */
    override suspend fun start(seed: RadioSeed): Pair<RadioStation, List<Track>> {
        val depth = depthPreference.depth()
        val ready = preparedLock.withLock { prepared.also { prepared = null } }?.takeIf { it.serves(seed, depth) }
            ?: build(seed, depth)
        return ready.station to ready.first
    }

    /** Builds the station and keeps it for [start]. The lock is held while it builds, so a start waits for it. */
    override suspend fun preview(seed: RadioSeed): RadioPreview {
        val depth = depthPreference.depth()
        val ready = preparedLock.withLock {
            prepared?.takeIf { it.serves(seed, depth) } ?: build(seed, depth).also { prepared = it }
        }
        return RadioPreview(
            leans = ready.station.leans(),
            firstUp = ready.first.filterNot(ready.station::fromSeed).take(PREVIEW_SONGS)
                .map { RadioPreviewSong(it, ready.station.nearOf(it)) },
        )
    }

    /** What a station starts from, whatever was tapped. */
    internal data class SeedSet(val songs: List<RadioSeed.Song>, val artists: List<String>) {
        companion object {
            fun of(seed: RadioSeed): SeedSet = when (seed) {
                is RadioSeed.Song -> SeedSet(listOf(seed), emptyList())
                is RadioSeed.Artist -> SeedSet(emptyList(), listOf(seed.name))
                is RadioSeed.Many -> SeedSet(seed.songs, seed.artists.map { it.name })
            }
        }
    }

    private data class SimilarSong(val artist: String, val title: String, val match: Float)

    /** [block], with a failure read as no answer; cancellation still cancels. */
    private suspend inline fun <T> quietly(block: () -> T): T? = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        null
    }

    private data class Pick(val artist: String, val title: String, val videoId: String?, val art: String?, val fromSeed: Boolean)

    private inner class Station(private val seeds: SeedSet, private val depth: RadioDepth) : RadioStation {

        private val startedAt = now()

        /** The seed artists and how much each counts: a song is 1, an artist asked for by name is 2. */
        private val seedWeights: Map<String, Double> = buildMap<String, Double> {
            seeds.songs.forEach { val a = it.artist.primaryArtist(); put(a, (get(a) ?: 0.0) + 1.0) }
            seeds.artists.forEach { put(it, (get(it) ?: 0.0) + 2.0) }
        }.entries.sortedByDescending { it.value }.take(MAX_SEED_ARTISTS).associate { it.key to it.value }

        private val shuffleSeed = DailyShuffle.seed(
            DailyShuffle.stationKey(seeds.artists + seeds.songs.map { "${it.artist}\u0002${it.title}" }), today(),
        )
        private val random = Random(shuffleSeed)

        private var seedFamilies: List<ArtistFamily> = emptyList()
        private var neighbourLists: List<SeedNeighbours> = emptyList()
        private val preferredTitles = HashMap<String, MutableList<String>>() // artist key -> songs Last.fm found similar
        private var ranked: List<StationArtist> = emptyList()
        private var widenedBy = 0
        private var round = 1

        private var heard: Map<String, Long> = emptyMap()
        private var excluded: Set<String> = emptySet() // banned and blocked song keys
        private var blockedVideos: Set<String> = emptySet()
        private val emitted = HashSet<String>() // song keys and "vid:" ids already in the station
        private val uses = HashMap<String, Int>()
        private val dropped = HashSet<String>()
        private val recent = ArrayDeque<String>() // artist keys, newest last
        private val recentFamilies = ArrayDeque<ArtistFamily>()
        private val topTracks = HashMap<String, List<LastFmTopTrack>>()
        private val seedQueue = ArrayDeque<Pick>()
        private val seedVideos = HashSet<String>() // the videos that played from a seed's own place
        private var seedArtistTurn = 0
        private var position = 0

        suspend fun prepare() = coroutineScope {
            // MusicBrainz is slow (one call a second): the station waits a moment for the seeds' families, in parallel
            // with Last.fm, and a lookup that takes longer still lands for the later batches and the next start.
            val familyJobs = seedWeights.keys.map { async { families.within(it, FAMILY_WAIT_MS) } }
            val heardJob = async { freshness.heard() }
            val bannedJob = async {
                skips.getEarlySkipBannedCanonicalKeys(BAN_SKIPS, now() - BAN_WINDOW_MS, Freshness.EARLY_SKIP_MS).toSet()
            }
            val blockedJob = async { blocklist.getAllKeys().toSet() }
            val blockedVidsJob = async { blocklist.getAllYoutubeIds().toSet() }
            val artistJobs = seedWeights.map { (name, w) ->
                async {
                    val similar = lastFm.getSimilarArtists(name, NEIGHBOURS).getOrDefault(emptyList())
                    val list = similar.map { Neighbour(it.name, it.match) }
                    SeedNeighbours(name, w, if (list.size < MIN_NEIGHBOURS) list + fallbackNeighbours(name, list) else list)
                }
            }
            val songJobs = seeds.songs.take(MAX_SEED_SONG_LOOKUPS).map { s ->
                async {
                    val lead = s.artist.primaryArtist()
                    val similar = lastFm.getSimilarTracks(lead, s.title, SIMILAR_TRACKS).getOrDefault(emptyList())
                        .map { SimilarSong(it.artist, it.title, it.match) }
                    lead to if (similar.size < MIN_NEIGHBOURS) similar + relatedSongs(s) else similar
                }
            }
            heard = heardJob.await()
            excluded = bannedJob.await() + blockedJob.await()
            blockedVideos = blockedVidsJob.await()
            // Filled here, after the lookups, not inside them: they may run on several threads.
            val songNeighbours = songJobs.awaitAll().map { (lead, similar) ->
                similar.forEach { preferredTitles.getOrPut(ArtistKey.of(it.artist)) { mutableListOf() } += it.title }
                SeedNeighbours(lead, 1.0, similar.distinctBy { ArtistKey.of(it.artist) }.map { Neighbour(it.artist, it.match) })
            }
            neighbourLists = artistJobs.awaitAll() + songNeighbours
            seedFamilies = familyJobs.awaitAll()
            rerank()
            // The first artists' top songs, in parallel: the first batch would otherwise wait on them one by one.
            ranked.take(PREFETCH_ARTISTS)
                .map { a -> async { ArtistKey.of(a.name) to lastFm.getArtistTopTracks(a.name, depth.songs).getOrDefault(emptyList()) } }
                .awaitAll()
                .forEach { (key, list) -> topTracks[key] = list }
            buildSeedQueue()
        }

        /**
         * Neighbours for an artist Last.fm knows little or nothing about (4 of the first 8 library artists in the broad
         * test set had no similar artists, and v1 gave them no station): YouTube Music's "Fans might also like" first,
         * then the artists that carry the artist's own genre tags.
         */
        private suspend fun fallbackNeighbours(name: String, have: List<Neighbour>): List<Neighbour> {
            val seen = (have.map { ArtistKey.of(it.name) } + ArtistKey.of(name)).toHashSet()
            val out = ArrayList<Neighbour>()
            fun add(artist: String, match: Float) { if (seen.add(ArtistKey.of(artist))) out += Neighbour(artist, match) }
            val related = quietly { yt.resolveArtist(name)?.id?.let { yt.getArtistPage(it).related } }.orEmpty()
            related.forEachIndexed { i, a -> add(a.name, (0.9f - i * 0.03f).coerceAtLeast(0.3f)) }
            if (have.size + out.size < MIN_NEIGHBOURS) {
                val tags = lastFm.getArtistTopTags(name).getOrDefault(emptyList())
                val genres = GenreNormalizer.topGenres(tags).map { it.genre }
                    .ifEmpty { tags.sortedByDescending { it.weight }.map { it.name } }
                    .take(FALLBACK_TAGS)
                val lists = genres.map { lastFm.getTagTopArtists(it, TAG_ARTISTS).getOrDefault(emptyList()) }
                // The tags taken in turn, so one doesn't fill the station before the other is heard.
                for (r in 0 until (lists.maxOfOrNull { it.size } ?: 0)) for (l in lists) l.getOrNull(r)?.let { add(it.name, 0.25f) }
            }
            return out
        }

        /** YouTube Music's related songs for a seed song Last.fm has little for (v1 did the same below 10). */
        private suspend fun relatedSongs(s: RadioSeed.Song): List<SimilarSong> {
            val videoId = s.ytVideoId?.takeIf { it.isNotBlank() }
                ?: quietly { yt.searchCanonicalMatch(s.artist.primaryArtist(), s.title)?.videoId }
                ?: return emptyList()
            return quietly { yt.getRelatedSongs(videoId) }.orEmpty()
                .mapIndexed { i, t -> SimilarSong(t.artist.primaryArtist(), t.title, (0.9f - i * 0.02f).coerceAtLeast(0.3f)) }
        }

        private fun isSeedFamily(name: String) = seedFamilies.any { name in it }

        /** The artists the station draws on most, for "Leans on ...". */
        fun leans(): List<String> = ranked.take(LEANS).map { it.name }

        /** Whether [track] is one of the seeds' own songs. */
        fun fromSeed(track: Track): Boolean = track.youtubeId in seedVideos

        /** The seeds [track]'s artist sits near; empty for a seed's own song. */
        fun nearOf(track: Track): List<String> {
            val key = ArtistKey.of(track.artist)
            return ranked.firstOrNull { it.key == key }?.near?.toList().orEmpty()
        }

        private fun rerank() {
            ranked = StationPlan.rank(neighbourLists, ::isSeedFamily, depth, shuffleSeed, widenedBy) { key ->
                if (key in dropped) 0.0 else 1.0
            }
        }

        private suspend fun topOf(artist: String): List<LastFmTopTrack> {
            val key = ArtistKey.of(artist)
            topTracks[key]?.let { return it }
            val list = lastFm.getArtistTopTracks(artist, depth.songs).getOrDefault(emptyList())
            topTracks[key] = list
            return list
        }

        private fun songKey(artist: String, title: String) = SongKey.of(artist, title)

        private fun usable(artist: String, title: String): Boolean {
            val k = songKey(artist, title)
            return k !in emitted && k !in excluded && k !in heard
        }

        /** The seeds' own songs: the ones started from (the first always plays), then the seed artists' songs. */
        private fun buildSeedQueue() {
            val first = seeds.songs.firstOrNull() ?: return
            seedQueue += Pick(first.artist, first.title, first.ytVideoId, null, true)
            // A playlist's other songs, in today's order, leaving out what was heard lately.
            seeds.songs.drop(1)
                .filter { val k = songKey(it.artist, it.title); k !in heard && k !in excluded }
                .shuffled(random)
                .forEach { seedQueue += Pick(it.artist, it.title, it.ytVideoId, null, true) }
        }

        private suspend fun nextSeedPick(): Pick? {
            seedQueue.removeFirstOrNull()?.let { return it }
            val names = seedWeights.keys.toList()
            repeat(names.size) {
                val name = names[seedArtistTurn++ % names.size]
                songFor(name, preferred = emptyList())?.let { return it.copy(fromSeed = true) }
            }
            // Nothing new of the seeds is left: the seed song heard longest ago plays rather than none.
            return seeds.songs.filter { songKey(it.artist, it.title) !in emitted }
                .minByOrNull { heard[songKey(it.artist, it.title)] ?: 0L }
                ?.let { Pick(it.artist, it.title, it.ytVideoId, null, true) }
        }

        /** One of [artist]'s songs for this station: a song Last.fm found similar first, else one of its top songs. */
        private suspend fun songFor(artist: String, preferred: List<String>): Pick? {
            preferred.firstOrNull { usable(artist, it) }?.let { return Pick(artist, it, null, null, false) }
            val top = topOf(artist).take(depth.songs).filter { usable(artist, it.title) }
            if (top.isEmpty()) return null
            val i = StationPlan.pick(top.indices.map { depth.songWeight(it) }, random)
            return top.getOrNull(i)?.let { Pick(artist, it.title, null, null, false) }
        }

        private suspend fun nextNeighbourPick(): Pick? {
            while (true) {
                for (a in ranked) {
                    if (a.key in dropped || (uses[a.key] ?: 0) >= round) continue
                    if (a.key in recent.takeLast(StationPlan.ARTIST_GAP)) continue
                    if (recentFamilies.takeLast(StationPlan.FAMILY_GAP).any { a.name in it }) continue
                    val song = songFor(a.name, preferredTitles[a.key].orEmpty())
                    if (song == null) { dropped += a.key; continue } // nothing of theirs left to play
                    uses[a.key] = (uses[a.key] ?: 0) + 1
                    return song
                }
                when {
                    round < MAX_ROUNDS -> round++
                    widenedBy < MAX_WIDEN -> { widenedBy += WIDEN_STEP; round = 1; rerank() }
                    else -> return null
                }
            }
        }

        /** Early skips since the station started: one moves the artist back, two take it out. */
        private suspend fun learnFromSkips() {
            val skipped = freshness.earlySkippedArtists(startedAt)
            if (skipped.isEmpty()) return
            var changed = false
            for ((key, n) in skipped) {
                if (n >= Freshness.DROP_AFTER_SKIPS && dropped.add(key)) changed = true
                else if (n == 1) uses[key] = maxOf(uses[key] ?: 0, round) // its next turn waits a round
            }
            if (changed) rerank()
        }

        suspend fun next(size: Int): List<Track> {
            if (position > 0) {
                learnFromSkips()
                // A family lookup that outlasted the start has landed by now: later batches use it.
                val latest = seedWeights.keys.map { families.known(it) }
                if (latest != seedFamilies) { seedFamilies = latest; rerank() }
            }
            val out = ArrayList<Track>(size)
            var rounds = 0
            while (out.size < size && rounds++ < RESOLVE_ROUNDS) {
                // Plan the places left as if every song will be found, then look them all up at once: one by one,
                // a batch of 12 waits on 12 YouTube searches in a row.
                val picks = ArrayList<Pick>()
                while (out.size + picks.size < size) {
                    val wantSeed = StationPlan.isSeedSlot(position + picks.size)
                    val pick = (if (wantSeed) nextSeedPick() ?: nextNeighbourPick() else nextNeighbourPick() ?: nextSeedPick())
                        ?: break
                    picks += pick
                    note(pick)
                }
                if (picks.isEmpty()) break
                for ((i, track) in resolveAll(picks).withIndex()) {
                    if (track == null || out.size >= size) continue
                    val vid = "vid:${track.youtubeId}"
                    if (vid in emitted || track.youtubeId in blockedVideos) continue // two titles, one video
                    emitted += vid
                    if (picks[i].fromSeed) track.youtubeId?.let(seedVideos::add)
                    out += track
                    position++
                }
            }
            return out
        }

        /** Counts [pick] as played for the station's rules: no repeat of the song, the artist and family spaced out. */
        private suspend fun note(pick: Pick) {
            emitted += songKey(pick.artist, pick.title)
            recent += ArtistKey.of(pick.artist)
            recentFamilies += families.known(pick.artist)
            while (recent.size > StationPlan.ARTIST_GAP) recent.removeFirst()
            while (recentFamilies.size > StationPlan.FAMILY_GAP) recentFamilies.removeFirst()
        }

        override suspend fun nextBatch(): List<Track> = next(GROW_BATCH)

        /** [picks] found on YouTube, [RESOLVE_PARALLELISM] at a time, in order; null where nothing matched. */
        private suspend fun resolveAll(picks: List<Pick>): List<Track?> = coroutineScope {
            val gate = Semaphore(RESOLVE_PARALLELISM)
            picks.map { p -> async { gate.withPermit { resolve(p) } } }.awaitAll()
        }

        private suspend fun resolve(pick: Pick): Track? {
            val (videoId, art) = pick.videoId?.takeIf { it.isNotBlank() }?.let { it to pick.art }
                ?: quietly { yt.searchCanonicalMatch(pick.artist.primaryArtist(), pick.title)?.let { it.videoId to it.thumbnailUrl } }
                ?: return null
            return Track(
                id = videoId.hashCode().toLong(),
                title = pick.title,
                artist = pick.artist,
                durationMs = 0L,
                albumArtUrl = art ?: videoId.takeIf(YouTubeVideoId::isValid)?.let { "https://i.ytimg.com/vi/$it/maxresdefault.jpg" },
                youtubeId = videoId,
                source = MusicSource.YOUTUBE,
                isStreamable = true,
            )
        }
    }

    companion object {
        const val FIRST_BATCH = 12
        const val GROW_BATCH = 12
        const val NEIGHBOURS = 100
        const val SIMILAR_TRACKS = 100
        const val MIN_NEIGHBOURS = 10
        const val FALLBACK_TAGS = 2
        const val TAG_ARTISTS = 60
        const val MAX_SEED_ARTISTS = 8
        const val MAX_SEED_SONG_LOOKUPS = 5
        const val PREFETCH_ARTISTS = 14
        const val MAX_ROUNDS = 3
        const val RESOLVE_ROUNDS = 3
        const val RESOLVE_PARALLELISM = 5
        const val FAMILY_WAIT_MS = 3_000L
        const val WIDEN_STEP = 15
        const val MAX_WIDEN = 60
        const val BAN_SKIPS = 3
        const val BAN_WINDOW_MS = 90L * 24 * 60 * 60 * 1000
        const val PREVIEW_SONGS = 3
        const val LEANS = 4
        const val PREVIEW_KEPT_MS = 10L * 60 * 1000
    }
}
