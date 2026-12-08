package com.stash.core.data.madeforyou

import com.stash.core.data.db.dao.PlaylistDao
import com.stash.core.data.db.dao.TrackDao
import com.stash.core.data.db.entity.TrackEntity
import com.stash.core.data.lastfm.LastFmApiClient
import com.stash.core.data.lastfm.LastFmApiException
import com.stash.core.data.library.findSameSongByWords
import com.stash.core.data.mapper.toDomain
import com.stash.core.data.repository.MusicRepository
import com.stash.core.model.MusicSource
import com.stash.core.model.Track
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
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
data class Version(val name: String, val did: String, val picks: List<Pick>, val allowance: Allowance?, val note: String = "")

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

/**
 * "Made for you": asks the playlists Worker for a playlist from the listener's summary, then sorts what came back
 * against this phone. A song the answer calls new that is in the library becomes one of theirs; a new song no
 * catalog knows is dropped. When enough picks fall out that way, the Worker is asked once more to put others in
 * their place.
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
) {
    @Inject constructor(client: MadeForYouClient, trackDao: TrackDao, playlistDao: PlaylistDao, lastFm: LastFmApiClient, music: MusicRepository) : this(
        client = client,
        library = PickLibrary { title, artist -> owned(trackDao.findSameSongByWords(title, artist, youtubeId = null, spotifyUri = null)) },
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
    )

    suspend fun allowance(): Answer<Allowance> = client.allowance()

    /** A first playlist for [brief]. */
    suspend fun make(profile: String, brief: Brief): Answer<Version> =
        ask(profile, brief, request(profile, brief), known = emptyMap(), removed = emptyList())

    /**
     * [current] after [change]. [removed] is every song the listener took out by hand so far; it never comes back.
     * A song the change leaves alone keeps its line and cover.
     */
    suspend fun change(profile: String, brief: Brief, current: Version, change: String, removed: List<Pick>): Answer<Version> =
        ask(
            profile, brief,
            request(profile, brief).copy(prior = current.picks.map(::wire), change = change, removed = removed.map(::wire)),
            known = current.picks.associateBy { it.key }, removed = removed,
        )

    private suspend fun ask(profile: String, brief: Brief, request: PlaylistRequest, known: Map<String, Pick>, removed: List<Pick>): Answer<Version> {
        val first = when (val a = client.playlist(request)) {
            is Answer.Ok -> a.value
            else -> @Suppress("UNCHECKED_CAST") return a as Answer<Version>
        }
        val gone = removed.mapTo(HashSet()) { it.key }
        var sorted = sort(first.songs, known, gone)
        var answer = first
        // A change may ask for another length, so after one the answer's own length is what was asked for.
        val wanted = if (request.change.isBlank()) brief.count else first.songs.size.coerceIn(Brief.MIN_COUNT, Brief.MAX_COUNT)
        // Enough fell out (already theirs, or not real) that the playlist is not what was asked for: one top-up.
        if (sorted.missing.size + sorted.owned.size >= TOP_UP_AT || sorted.picks.size < wanted - SHORT_BY) {
            val again = client.playlist(
                request(profile, brief).copy(
                    count = wanted, prior = sorted.picks.map(::wire), removed = removed.map(::wire),
                    owned = sorted.owned, missing = sorted.missing,
                ),
            )
            if (again is Answer.Ok) {
                val seen = sorted.picks.associateBy { it.key } + known
                val second = sort(again.value.songs, seen, gone + sorted.missing.map { "${it.title.lowercase()}|${it.artist.lowercase()}" })
                if (second.picks.size >= sorted.picks.size) {
                    sorted = second
                    // The first answer's words describe what was asked; the top-up's only say it filled in.
                    answer = first.copy(allowance = again.value.allowance ?: first.allowance)
                }
            }
        }
        if (sorted.picks.isEmpty()) return Answer.Failed
        return Answer.Ok(Version(answer.name.ifBlank { DEFAULT_NAME }, answer.did, sorted.picks.take(wanted + 5), answer.allowance, answer.note))
    }

    internal data class Sorted(val picks: List<Pick>, val owned: List<WireSong>, val missing: List<WireSong>)

    /**
     * [songs] against the phone. [known] are picks already checked (kept as they are, line and cover included);
     * [gone] are keys that must not appear.
     */
    internal suspend fun sort(songs: List<WireSong>, known: Map<String, Pick>, gone: Set<String>): Sorted = coroutineScope {
        val gate = Semaphore(CHECKS_AT_ONCE)
        val owned = java.util.Collections.synchronizedList(ArrayList<WireSong>())
        val missing = java.util.Collections.synchronizedList(ArrayList<WireSong>())
        val picks = songs.distinctBy { "${it.title.lowercase()}|${it.artist.lowercase()}" }.map { song ->
            async {
                val key = "${song.title.lowercase()}|${song.artist.lowercase()}"
                if (key in gone) return@async null
                known[key]?.let { return@async it }
                val row = library.find(song.title, song.artist)
                when {
                    row != null && row.mine -> {
                        if (!song.fromLibrary) owned += WireSong(song.title, song.artist)
                        Pick(song.title, song.artist, song.why, isNew = false, trackId = row.trackId, art = row.art)
                    }
                    row != null -> Pick(song.title, song.artist, song.why, isNew = true, trackId = row.trackId, art = row.art)
                    else -> when (val found = gate.withPermit { catalog.look(song.title, song.artist) }) {
                        is PickCatalog.Found.Yes -> Pick(song.title, song.artist, song.why, isNew = true, art = found.art)
                        PickCatalog.Found.Unknown -> Pick(song.title, song.artist, song.why, isNew = true)
                        PickCatalog.Found.No -> { missing += WireSong(song.title, song.artist); null }
                    }
                }
            }
        }.awaitAll().filterNotNull()
        Sorted(picks, owned.toList(), missing.toList())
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

    private fun wire(pick: Pick) = WireSong(pick.title, pick.artist, fromLibrary = !pick.isNew)

    companion object {
        /** This many picks already owned or not real, and the Worker is asked for others. */
        internal const val TOP_UP_AT = 3

        /** Or the playlist came back this many songs short. */
        internal const val SHORT_BY = 3
        private const val CHECKS_AT_ONCE = 4
        private const val DEFAULT_NAME = "Made for you"

        /** A playlist saved from here has a source id starting with this; Home finds them by it. */
        const val SOURCE_PREFIX = "opus_"

        /** The saved playlist's cover: its first few different covers, as the mosaic reads them. */
        internal fun cover(picks: List<Pick>): String? =
            picks.mapNotNull { it.art?.takeIf(String::isNotBlank) }.distinct().take(4).joinToString("|").ifEmpty { null }

        /** The listener's own copy among [rows], if any; else a row an earlier new song left. */
        internal fun owned(rows: List<TrackEntity>): PickLibrary.Owned? {
            fun mine(t: TrackEntity) = t.isDownloaded || t.playCount > 0 || t.stashLikedAt != null || t.spotifySavedAt != null ||
                t.ytMusicSavedAt != null || t.lastFmLovedAt != null
            val row = rows.sortedByDescending { it.isDownloaded }.firstOrNull(::mine) ?: rows.firstOrNull { it.isDownloaded || it.isStreamable } ?: return null
            return PickLibrary.Owned(row.id, mine(row), row.albumArtPath?.takeIf(String::isNotBlank) ?: row.albumArtUrl?.takeIf(String::isNotBlank))
        }
    }
}
