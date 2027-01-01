package com.stash.core.data.madeforyou

import com.stash.core.data.db.dao.PlaylistDao
import com.stash.core.data.db.dao.TrackDao
import com.stash.core.data.db.entity.TrackEntity
import com.stash.core.data.lastfm.LastFmApiClient
import com.stash.core.data.lastfm.LastFmApiException
import com.stash.core.data.library.RenamedSongs
import com.stash.core.data.library.findSameSongByWords
import com.stash.core.data.mapper.toDomain
import com.stash.core.data.mix.LeftOut
import com.stash.core.data.repository.MusicRepository
import com.stash.core.model.MusicSource
import com.stash.core.model.Track
import com.stash.core.model.isCloudSong
import javax.inject.Inject
import javax.inject.Singleton
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

/** One song of a made playlist, as the result screen shows it. */
data class Pick(
    val title: String,
    val artist: String,
    val why: String,
    /** Not one of the listener's own songs. */
    val isNew: Boolean,
    /** The library row, when there is one already (their own song, or a new one met before). */
    val trackId: Long? = null,
    /** A cover: a file path or a URL. */
    val art: String? = null,
) {
    val key: String get() = "${title.lowercase()}|${artist.lowercase()}"
}

/** One version of a playlist: the first answer, or the answer to a change. */
data class Version(
    val name: String,
    val did: String,
    val picks: List<Pick>,
    val allowance: Allowance?,
    val note: String = "",
    /** Made for a listener who is not a supporter, by the smaller model. */
    val free: Boolean = false,
    /** The keys of the songs the last change or swap put in. */
    val marks: Set<String> = emptySet(),
    /** The songs it was chosen from and that are not in it; [MadeForYou.spares] makes spares of a few. */
    val pool: List<WireSong> = emptyList(),
)

/** What happens while a playlist is being made, for the making screen. May arrive on any thread. */
sealed interface Live {
    /** The next piece of a summary of the thinking. */
    data class Thought(val text: String) : Live

    /** A song was chosen and holds up against this phone: [pick], with a line on the turn taken there, if any. */
    data class Landed(val pick: Pick, val aside: String) : Live

    /** The playlist is planned: songs by these [artists] are being looked up for it to choose from. */
    data class Looking(val artists: List<String>) : Live

    /** Some songs fell out (already theirs, or not real) and others are being asked for. */
    data object Refill : Live
}

/** What the listener asked for; it travels with every change so the playlist keeps to it. */
data class Brief(
    val ask: String,
    val lean: List<String> = emptyList(),
    val avoid: List<String> = emptyList(),
    val count: Int = DEFAULT_COUNT,
    /** "mine", "blend" or "new". */
    val balance: String = "blend",
    /** Playlists of the listener's to build around. */
    val around: List<AroundList> = emptyList(),
) {
    companion object {
        const val DEFAULT_COUNT = 25
        const val MIN_COUNT = 10
        const val MAX_COUNT = 50
    }
}

/** The listener's library, as far as sorting picks needs it. */
fun interface PickLibrary {
    /** The library's row for this song by its words, or null. */
    suspend fun find(title: String, artist: String): Owned?

    /** [mine]: the listener plays, liked or downloaded it (a row left by an earlier new song is not theirs). */
    data class Owned(val trackId: Long, val mine: Boolean, val art: String?)
}

/** Whether a song the listener does not have exists. */
fun interface PickCatalog {
    suspend fun look(title: String, artist: String): Found

    sealed interface Found {
        data class Yes(val art: String?) : Found
        data object No : Found

        /** The catalog did not answer: nothing is known, so the song is kept. */
        data object Unknown : Found
    }
}

/** Real songs by artists a playlist's plan named, none of them the listener's own: what its new songs are chosen from. */
fun interface PickCandidates {
    suspend fun of(artists: List<String>): List<WireSong>
}

/**
 * "Made for you": asks the playlists Worker for a playlist from the listener's summary, then sorts what came back
 * against this phone. A song the answer calls new that is in the library becomes one of theirs; a new song no
 * catalog knows is dropped. When enough picks fall out that way, the Worker is asked once more to put others in
 * their place.
 *
 * A first playlist with new songs in it is made in two steps, so that none of them is written from memory: the
 * Worker plans it (an idea, and artists), their real songs are looked up here, and the playlist is chosen from those.
 *
 * Songs in the listener's own cloud storage (Dropbox, OneDrive, Google Drive) are never sent: the summary leaves them
 * out ([ListeningSummary]), and [withoutCloud] takes them out of every request.
 */
@Singleton
class MadeForYou(
    private val client: MadeForYouClient,
    private val library: PickLibrary,
    private val catalog: PickCatalog,
    private val save: suspend (Pick) -> Long,
    /** Saves a playlist (name, song ids in order, cover) and gives its id; with an id, replaces that playlist's songs and cover. */
    private val savePlaylist: suspend (Long?, String, List<Long>, String?) -> Long,
    private val load: suspend (List<Long>) -> List<Track> = { emptyList() },
    private val candidates: PickCandidates = PickCandidates { emptyList() },
) {
    @Inject constructor(client: MadeForYouClient, trackDao: TrackDao, playlistDao: PlaylistDao, lastFm: LastFmApiClient, music: MusicRepository, renamed: RenamedSongs? = null) : this(
        client = client,
        library = PickLibrary { title, artist ->
            // The summary calls a song the listener renamed what they call it, and the answer does too; the library's rule goes by its first names.
            val renamedTo = renamed?.all().orEmpty().filter { it.isCalled(title, artist) }.map { it.row }
            owned(renamedTo.ifEmpty { trackDao.findSameSongByWords(title, artist, youtubeId = null, spotifyUri = null) })
        },
        catalog = PickCatalog { title, artist ->
            val info = lastFm.getTrackInfo(artist, title)
            val error = info.exceptionOrNull()
            when {
                error is CancellationException -> throw error
                info.isSuccess -> info.getOrThrow().let { if (it.listeners > 0) PickCatalog.Found.Yes(it.bestImageUrl) else PickCatalog.Found.No }
                error is LastFmApiException && (error.code == LastFmApiException.NOT_FOUND || error.code == LastFmApiException.INVALID_RESOURCE) -> PickCatalog.Found.No
                else -> PickCatalog.Found.Unknown
            }
        },
        save = { pick ->
            music.ensureTrackPersisted(Track(title = pick.title, artist = pick.artist, source = MusicSource.YOUTUBE, albumArtUrl = pick.art?.takeIf { it.startsWith("http") }, isStreamable = true))
        },
        savePlaylist = { existing, name, ids, art ->
            withContext(NonCancellable) {
                val id = existing?.takeIf { playlistDao.getById(it) != null }
                    ?: music.ensureCustomPlaylist(name, SOURCE_PREFIX + java.util.UUID.randomUUID(), art)
                if (existing == id) {
                    playlistDao.clearPlaylistTracks(id)
                    playlistDao.updateArtUrl(id, art)
                }
                music.addTracksToPlaylist(ids, id)
                id
            }
        },
        load = { ids -> trackDao.getByIds(ids).associateBy { it.id }.let { rows -> ids.mapNotNull { rows[it]?.toDomain() } } },
        candidates = PickCandidates { artists ->
            coroutineScope {
                val gate = Semaphore(LOOKUPS_AT_ONCE)
                artists.map { artist ->
                    async {
                        val top = gate.withPermit { lastFm.getArtistTopTracks(artist, TOP_SONGS_READ) }.getOrElse { if (it is CancellationException) throw it else emptyList() }
                        top.filter { it.title.isNotBlank() && owned(trackDao.findSameSongByWords(it.title, it.artist, youtubeId = null, spotifyUri = null))?.mine != true }
                            .take(SONGS_AN_ARTIST).map { WireSong(it.title, it.artist) }
                    }
                }.awaitAll().flatten().distinctBy { it.title.lowercase() + "|" + it.artist.lowercase() }.take(MAX_CANDIDATES)
            }
        },
    )

    suspend fun allowance(): Answer<Allowance> = client.allowance()

    /**
     * A first playlist for [brief]. [used] are songs in playlists made lately: this one is made of others. With
     * [live], it is told what happens while the playlist is made.
     */
    suspend fun make(profile: String, brief: Brief, used: List<WireSong> = emptyList(), said: List<String> = emptyList(), live: ((Live) -> Unit)? = null): Answer<Version> =
        ask(profile, brief, request(profile, brief).copy(used = used, said = said), known = emptyMap(), removed = emptyList(), live = live, listed = brief.balance != "mine")

    /**
     * [current] after [change]. [removed] is every song the listener took out by hand so far; it never comes back.
     * A song the change leaves alone keeps its line and cover. With [live], it is told what happens while the
     * change is made, as a first playlist is. Songs that are not sent stay where they were, since no change is about
     * them: cloud songs, and in a playlist made very long by hand those past the most the Worker takes.
     */
    suspend fun change(profile: String, brief: Brief, current: Version, change: String, removed: List<Pick>, live: ((Live) -> Unit)? = null): Answer<Version> {
        val cloud = cloudAmong(current.picks.mapNotNull { it.trackId })
        val sent = current.picks.filter { it.trackId !in cloud }.take(Brief.MAX_COUNT)
        val answer = ask(
            profile, brief,
            request(profile, brief).copy(prior = sent.map(::wire), change = change, removed = removed.map(::wire)),
            known = current.picks.associateBy { it.key }, removed = removed, live = live,
        )
        if (answer !is Answer.Ok) return answer
        val held = current.picks.mapTo(HashSet()) { it.key } - sent.mapTo(HashSet()) { it.key }
        return if (held.isEmpty()) answer else Answer.Ok(answer.value.copy(picks = putBack(answer.value.picks, current.picks, held)))
    }

    /** [picks] with the songs of [before] that are [held] in their places: each after the song it followed there, if that is still in. */
    private fun putBack(picks: List<Pick>, before: List<Pick>, held: Set<String>): List<Pick> {
        val whole = picks.filter { it.key !in held }.toMutableList()
        before.forEachIndexed { i, pick ->
            if (pick.key !in held) return@forEachIndexed
            val after = before.take(i).lastOrNull { b -> whole.any { it.key == b.key } }
            whole.add(if (after == null) 0 else whole.indexOfFirst { it.key == after.key } + 1, pick)
        }
        return whole
    }

    /** Which of [ids] are rows of songs that play from the listener's own cloud storage. */
    private suspend fun cloudAmong(ids: List<Long>): Set<Long> =
        if (ids.isEmpty()) emptySet() else load(ids.distinct()).filter { it.isCloudSong }.mapTo(HashSet()) { it.id }

    /** [request] without the listener's cloud songs, wherever they are in it. */
    private suspend fun withoutCloud(request: PlaylistRequest): PlaylistRequest {
        val cloud = cloudAmong((request.around.flatMap { it.songs } + request.prior + request.removed + request.used).mapNotNull { it.trackId })
        if (cloud.isEmpty()) return request
        fun List<WireSong>.sent() = filter { it.trackId !in cloud }
        return request.copy(
            around = request.around.map { it.copy(songs = it.songs.sent()) }.filter { it.songs.isNotEmpty() },
            prior = request.prior.sent(), removed = request.removed.sent(), used = request.used.sent(),
        )
    }

    private suspend fun ask(
        profile: String, brief: Brief, asked: PlaylistRequest, known: Map<String, Pick>, removed: List<Pick>, live: ((Live) -> Unit)? = null,
        /** New songs are chosen from songs looked up for a plan, not written from memory. */
        listed: Boolean = false,
    ): Answer<Version> {
        val gone = removed.mapTo(HashSet()) { it.key }
        // The Worker is told who is left out, and it is made sure of here. Not for a change, whose own words may ask for one of them.
        val out = LeftOut(if (asked.change.isBlank()) brief.avoid else emptyList())
        // One set of checks for the whole making: a song looked up as it arrived is not looked up again.
        val checks = Checks(known)
        val shown = java.util.Collections.synchronizedSet(HashSet<String>())
        var request = asked
        var whole: PlaylistAnswer? = null
        if (listed) {
            when (val plan = fetch(asked.copy(plan = true), checks, gone, out, shown, live)) {
                // A Worker from before plans answers with the playlist itself.
                is Answer.Ok -> if (plan.value.artists.isEmpty()) whole = plan.value else {
                    live?.invoke(Live.Looking(plan.value.artists))
                    val found = out.keep(candidates.of(plan.value.artists)) { it.artist }
                    // Too few (the lookups failed): the playlist is made the old way, and checked song by song.
                    if (found.size >= ENOUGH_CANDIDATES) request = asked.copy(idea = plan.value.idea, candidates = found)
                }
                else -> @Suppress("UNCHECKED_CAST") return plan as Answer<Version>
            }
        }
        val first = whole ?: when (val a = fetch(request, checks, gone, out, shown, live)) {
            is Answer.Ok -> a.value
            else -> @Suppress("UNCHECKED_CAST") return a as Answer<Version>
        }
        var sorted = sort(out.keep(first.songs) { it.artist }, checks, gone)
        var answer = first
        // A change may ask for another length, so after one the answer's own length is what was asked for.
        val wanted = if (request.change.isBlank()) brief.count else first.songs.size.coerceIn(Brief.MIN_COUNT, Brief.MAX_COUNT)
        // Enough fell out (already theirs, or not real) that the playlist is not what was asked for: one top-up.
        if (sorted.missing.size + sorted.owned.size >= TOP_UP_AT || sorted.picks.size < wanted - SHORT_BY) {
            live?.invoke(Live.Refill)
            val again = fetch(
                request(profile, brief).copy(
                    count = wanted, prior = sorted.picks.map(::wire), removed = removed.map(::wire),
                    owned = sorted.owned, missing = sorted.missing, used = request.used, said = request.said, idea = request.idea, candidates = request.candidates,
                ),
                checks, gone, out, shown, live,
            )
            if (again is Answer.Ok) {
                // The checks remember the first answer: its picks keep their lines, and what was not real stays out.
                val second = sort(out.keep(again.value.songs) { it.artist }, checks, gone)
                if (second.picks.size >= sorted.picks.size) {
                    sorted = second
                    // The first answer's words describe what was asked; the top-up's only say it filled in.
                    answer = first.copy(allowance = again.value.allowance ?: first.allowance)
                }
            }
        }
        if (sorted.picks.isEmpty()) return Answer.Failed
        var picks = sorted.picks.take(wanted + 5)
        // A song or two short is not worth another ask: others it was choosing from, looked up as a swap's are, come in at the end.
        if (asked.change.isBlank() && picks.size < wanted && request.candidates.isNotEmpty()) {
            val more = spares(Version(answer.name, "", picks, null, pool = request.candidates), removed, brief.avoid)
            val filled = (picks + more).distinctBy(::sameSong).take(wanted)
            filled.drop(picks.size).forEach { live?.invoke(Live.Landed(it, "")) }
            picks = filled
        }
        fun told(text: String) = recounted(text, said = first.songs.size, got = picks.size)
        val inIt = picks.mapTo(HashSet(gone)) { it.key }
        return Answer.Ok(
            Version(answer.name.ifBlank { DEFAULT_NAME }, told(answer.did), picks, answer.allowance, told(answer.note), pool = request.candidates.filter { key(it) !in inIt }),
        )
    }

    /**
     * Asks the Worker. With [live], the answer is read as it is made: each song is checked against the phone the
     * moment it arrives, and [live] hears of it, in the order written, once it holds up ([shown] keeps a song from
     * being told twice).
     */
    private suspend fun fetch(asked: PlaylistRequest, checks: Checks, gone: Set<String>, out: LeftOut, shown: MutableSet<String>, live: ((Live) -> Unit)?): Answer<PlaylistAnswer> {
        val request = withoutCloud(asked)
        if (live == null) return client.playlist(request)
        return coroutineScope {
            val line = Channel<Pair<WireSong, Deferred<Outcome>>>(Channel.UNLIMITED)
            val shower = launch {
                for ((song, outcome) in line) {
                    val pick = outcome.await().pick ?: continue
                    if (shown.add(sameSong(pick))) live(Live.Landed(pick, song.aside))
                }
            }
            val answer = try {
                client.playlist(request) { wire ->
                    when (wire) {
                        is Wire.Thought -> live(Live.Thought(wire.text))
                        is Wire.Song -> if (key(wire.song) !in gone && wire.song.artist !in out) line.trySend(wire.song to async { checks.of(wire.song) })
                    }
                }
            } finally {
                line.close()
            }
            shower.join()
            answer
        }
    }

    internal data class Sorted(val picks: List<Pick>, val owned: List<WireSong>, val missing: List<WireSong>)

    /** How one song stands against the phone: a [pick], or none when it is [missing]; [owned] when offered as new but theirs. */
    internal data class Outcome(val pick: Pick?, val owned: Boolean = false, val missing: Boolean = false)

    /**
     * Songs against the phone, each looked up once. [known] are picks already checked (kept as they are, line and
     * cover included).
     */
    internal inner class Checks(private val known: Map<String, Pick>) {
        private val gate = Semaphore(CHECKS_AT_ONCE)
        private val done = ConcurrentHashMap<String, Outcome>()

        suspend fun of(song: WireSong): Outcome {
            val key = key(song)
            done[key]?.let { return it }
            val outcome = known[key]?.let { Outcome(it) } ?: look(song)
            return done.putIfAbsent(key, outcome) ?: outcome
        }

        private suspend fun look(song: WireSong): Outcome {
            val row = library.find(song.title, song.artist)
            return when {
                row != null && row.mine -> Outcome(Pick(song.title, song.artist, song.why, isNew = false, trackId = row.trackId, art = row.art), owned = !song.fromLibrary)
                row != null -> Outcome(Pick(song.title, song.artist, song.why, isNew = true, trackId = row.trackId, art = row.art))
                else -> when (val found = gate.withPermit { catalog.look(song.title, song.artist) }) {
                    is PickCatalog.Found.Yes -> Outcome(Pick(song.title, song.artist, song.why, isNew = true, art = found.art))
                    PickCatalog.Found.Unknown -> Outcome(Pick(song.title, song.artist, song.why, isNew = true))
                    PickCatalog.Found.No -> Outcome(null, missing = true)
                }
            }
        }
    }

    /** [songs] against the phone, in order; [gone] are keys that must not appear. */
    internal suspend fun sort(songs: List<WireSong>, checks: Checks, gone: Set<String>): Sorted = coroutineScope {
        val all = songs.distinctBy(::key).filter { key(it) !in gone }.map { song -> song to async { checks.of(song) } }.map { (song, outcome) -> song to outcome.await() }
        Sorted(
            picks = all.mapNotNull { it.second.pick }.distinctBy(::sameSong),
            owned = all.filter { it.second.owned }.map { WireSong(it.first.title, it.first.artist) },
            missing = all.filter { it.second.missing }.map { WireSong(it.first.title, it.first.artist) },
        )
    }

    private fun key(song: WireSong) = "${song.title.lowercase()}|${song.artist.lowercase()}"

    /**
     * What makes two picks one song of a playlist: the library's row, when both have it ("Glue" and "Glue (Remastered)"
     * can be the same one). The library keeps a row once in a playlist, so the page would count one song more than it.
     */
    private fun sameSong(pick: Pick): String = pick.trackId?.let { "#$it" } ?: pick.key

    /**
     * A few songs to swap in for new ones of [version], from those it was chosen from: by the artists it has least of, each looked up
     * once more for its cover. With no such songs kept (a playlist from before, or one whose spares are used up), its own new
     * songs' artists' are looked up. [out] are songs that must not come back, or are spares already.
     */
    suspend fun spares(version: Version, out: List<Pick>, avoid: List<String> = emptyList()): List<Pick> {
        val not = (version.picks + out).mapTo(HashSet()) { it.key }
        val leftOut = LeftOut(avoid)
        val pool = version.pool.ifEmpty { candidates.of(version.picks.filter { it.isNew }.map { it.artist }.distinct().take(SPARE_ARTISTS)) }
            .filter { key(it) !in not && it.artist !in leftOut }.distinctBy(::key)
        if (pool.isEmpty()) return emptyList()
        val has = version.picks.groupingBy { it.artist.lowercase() }.eachCount()
        // One song an artist first, the artists it has least of before the others.
        val turns = pool.groupBy { it.artist.lowercase() }.entries.sortedBy { has[it.key] ?: 0 }.map { it.value }
        val wanted = (0 until (turns.maxOf { it.size })).flatMap { i -> turns.mapNotNull { it.getOrNull(i) } }.take(SPARES_TRIED)
        val checks = Checks(emptyMap())
        return coroutineScope { wanted.map { song -> async { checks.of(song).pick } }.awaitAll() }
            .filterNotNull().filter { it.isNew }.take(SPARES)
            .map { it.copy(why = if ((has[it.artist.lowercase()] ?: 0) > 0) "Another by ${it.artist}." else "${it.artist} was on the list for this playlist too.") }
    }

    /** The library ids of [picks], in order; a new song gets a stream-only row. A song that cannot be saved is left out. */
    suspend fun persist(picks: List<Pick>): List<Pair<Pick, Long>> = picks.mapNotNull { pick ->
        val id = pick.trackId ?: try {
            save(pick)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
        id?.let { pick to it }
    }

    /** [picks] as playable tracks, in order (saved first, as [persist] does). */
    suspend fun tracks(picks: List<Pick>): List<Track> = load(persist(picks).map { it.second })

    /**
     * Saves [picks] as a playlist named [name], with a cover made of its first covers; its id. With [existing], that
     * playlist's songs and cover are replaced, so a change to a saved playlist stays one playlist.
     */
    suspend fun keep(name: String, picks: List<Pick>, existing: Long? = null): Long =
        savePlaylist(existing, name, persist(picks).map { it.second }, cover(picks))

    private fun request(profile: String, brief: Brief) =
        PlaylistRequest(profile = profile, ask = brief.ask, count = brief.count, balance = brief.balance, around = brief.around, lean = brief.lean, avoid = brief.avoid)

    private fun wire(pick: Pick) = WireSong(pick.title, pick.artist, fromLibrary = !pick.isNew, trackId = pick.trackId)

    companion object {
        /** This many picks already owned or not real, and the Worker is asked for others. */
        internal const val TOP_UP_AT = 3

        private const val LOOKUPS_AT_ONCE = 5
        private const val TOP_SONGS_READ = 14
        private const val SONGS_AN_ARTIST = 9
        private const val MAX_CANDIDATES = 400

        /** Fewer songs than this to choose from, and the playlist is not held to them. */
        internal const val ENOUGH_CANDIDATES = 40

        /** Or the playlist came back this many songs short. */
        internal const val SHORT_BY = 3
        private const val CHECKS_AT_ONCE = 4
        private const val DEFAULT_NAME = "Made for you"

        /** Songs kept to swap in, out of so many looked at. */
        internal const val SPARES = 10
        private const val SPARES_TRIED = 14
        private const val SPARE_ARTISTS = 8

        /** A playlist saved from here has a source id starting with this; Home finds them by it. */
        const val SOURCE_PREFIX = "opus_"

        /** [track], put into a playlist by hand, as a song of it: the listener's own. */
        fun byHand(track: Track): Pick = Pick(track.title, track.artist, "", isNew = false, trackId = track.id, art = track.cover())

        /** Whether [pick] is the library's [track]. */
        fun isSame(pick: Pick, track: Track): Boolean = pick.trackId == track.id || sameWords(pick.title, pick.artist, track)

        /**
         * [text] with the playlist's own number of songs, where the answer named the one it wrote ([said]): a song that is
         * not real, or is there twice, falls out after the words are written, and then [got] are in the playlist.
         */
        internal fun recounted(text: String, said: Int, got: Int): String =
            if (said == got) text else text.replace(Regex("(?<![\\d.,])$said(?=[ -](?:songs?|tracks?)\\b)"), "$got")

        /** The saved playlist's cover: its first few different covers, as the mosaic reads them. */
        internal fun cover(picks: List<Pick>): String? =
            picks.mapNotNull { it.art?.takeIf(String::isNotBlank) }.distinct().take(4).joinToString("|").ifEmpty { null }

        /**
         * The listener's own copy among [rows], if any; else a row an earlier new song left. A copy in their cloud storage
         * is none of these: the Worker is told which songs they already have, and never of that one.
         */
        internal fun owned(all: List<TrackEntity>): PickLibrary.Owned? {
            val rows = all.filter { it.source != MusicSource.CLOUD }
            fun mine(t: TrackEntity) = t.isDownloaded || t.playCount > 0 || t.stashLikedAt != null || t.spotifySavedAt != null ||
                t.ytMusicSavedAt != null || t.lastFmLovedAt != null
            val row = rows.sortedByDescending { it.isDownloaded }.firstOrNull(::mine) ?: rows.firstOrNull { it.isDownloaded || it.isStreamable } ?: return null
            return PickLibrary.Owned(row.id, mine(row), row.albumArtPath?.takeIf(String::isNotBlank) ?: row.albumArtUrl?.takeIf(String::isNotBlank))
        }
    }
}
