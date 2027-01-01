package com.stash.core.data.backcover

import com.stash.core.data.db.dao.AlbumBackCoverDao
import com.stash.core.data.db.entity.AlbumBackCoverEntity
import com.stash.core.data.musicbrainz.MusicBrainzClient
import com.stash.core.model.weblink.SongKey
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

/**
 * An album's art beyond its front, as image URLs: its [back] cover (null when it has none) and the
 * pages [inside] it (booklet, gatefold panels, inner sleeve), in reading order.
 *
 * Both come from the Cover Art Archive (scans, 1200px) when it has them, else from Discogs (photos
 * and scans by its users, 600px at most): [backFromDiscogs] and [insideFromDiscogs] say which.
 * Discogs' API terms ask for "Data provided by Discogs", linked to [discogsPage] (the release the
 * images come from), next to its images; null when none are shown.
 */
data class AlbumCoverArt(
    val back: String?,
    val inside: List<String>,
    val backFromDiscogs: Boolean = false,
    val insideFromDiscogs: Boolean = false,
    val discogsPage: String? = null,
)

/** The back covers Now Playing flips to and the pages inside them, one set per album. */
interface AlbumBackCovers {
    /** The album's art as stored: null until it is first looked up. */
    fun observe(album: BackCoverAlbum): Flow<AlbumCoverArt?>

    /**
     * Looks the album up unless its answer is stored, and returns it: null when the lookup failed.
     * The back is stored the moment it is found ([observe] sees it), before the walk ends.
     */
    suspend fun resolve(album: BackCoverAlbum): AlbumCoverArt?

    /** No art: the default of a ViewModel under test. */
    object None : AlbumBackCovers {
        override fun observe(album: BackCoverAlbum): Flow<AlbumCoverArt?> = flowOf(null)
        override suspend fun resolve(album: BackCoverAlbum): AlbumCoverArt? = null
    }
}

/**
 * Finds an album's back cover and inside pages on the Cover Art Archive, and on Discogs for what the
 * archive lacks, and keeps the answer in `album_back_covers`.
 *
 * The lookup (measured 2026-10-24: a back cover for 24 of 25 popular albums, and for the main
 * edition or the first vinyl of every Beatles album tried):
 * 1. The album's release group: from the song's ISRC when it has one (one search, and sure of the
 *    recording), else a title search by artist ([releaseGroupFromSearch]), the plain title first;
 *    an album none of these finds, by the song on it ([releaseGroupFromSongSearch]), then by its
 *    title's words alone.
 * 2. The release group's cover, which names the album's main edition, and that edition's listing
 *    (set aside when MusicBrainz says it holds a front alone): its back is the likeliest to match
 *    the front on screen. When it has both a back and inside pages, the lookup ends here, at three
 *    or four calls. A group with no art at all goes to step 4.
 * 3. Else its other releases, vinyl first ([rankReleasesForBack]), [PARALLEL_CHECKS] at a time, up
 *    to [MAX_RELEASES_CHECKED], read in rank order until it has both: the first back and the first
 *    inside pages ([insidePages]), which may come from different releases.
 * 4. When the archive has no back, or nothing inside, or MusicBrainz doesn't know the album:
 *    Discogs ([discogsArt]), reached through the release group's link to its Discogs master (30 of
 *    30 popular albums had one, 2026-10-24), else by its own search ([searched]). Its
 *    most-collected vinyl (else CD) release gives what the archive lacked: the back by
 *    [discogsBackIndex] (right for 83% of releases measured), the inside by [discogsInside].
 *
 * The back is stored as soon as it is found, with the inside "not looked for yet", so the flip is
 * ready while the walk goes on; a walk cut short (a skip to another album) finishes the next time
 * the album plays. A full answer from the archive is kept; a partial one (no back, or nothing
 * inside) is looked up again after [MISS_TTL_MS], since scans are uploaded all the time. What came
 * from Discogs is forgotten after [DISCOGS_TTL_MS] (its API terms: no Discogs data shown that is more
 * than six hours old), the album then looked up again when it next plays. A failure (offline, MusicBrainz or
 * the archive down, a listing that may hold the missing back failing with no back from Discogs
 * either, a reply that can't be read) stores nothing new and holds the album back for
 * [FAILURE_BACKOFF_MS], so a flaky network doesn't repeat the walk on every song. Concurrent calls
 * for one album (the mini player's and Now Playing's ViewModels) run it once.
 *
 * Discogs failing alone costs only what Discogs would have added: what the archive gave is stored
 * and shown, and the next try goes on from there ([Unfinished]), without asking MusicBrainz and the
 * archive all over. Discogs turning Stash away ([DiscogsRefused]: since 2026-12-01 it answers only
 * calls with a key) is no failure of the album's: Discogs is left alone for
 * [DISCOGS_REFUSED_MS], as if Discogs art were off, and the archive's answers stand meanwhile. The
 * first answer after that has the albums looked up without it asked again as they play.
 */
@Singleton
class AlbumBackCoverRepository @Inject constructor(
    private val dao: AlbumBackCoverDao,
    private val musicBrainz: MusicBrainzClient,
    private val coverArt: CoverArtArchiveClient,
    private val discogs: DiscogsClient,
    private val sources: BackCoverSources = BackCoverSources.All,
) : AlbumBackCovers {

    /** Test seam: the clock partial answers and failures are aged on. */
    internal var now: () -> Long = System::currentTimeMillis

    private val keyLocks = ConcurrentHashMap<String, Mutex>()
    private val failedAt = ConcurrentHashMap<String, Long>()

    /** The release groups of albums whose walk hasn't ended, by album: up to five of its searches. */
    private val groups = ConcurrentHashMap<String, String>()

    /** Lookups that only Discogs kept from ending, by album: the next try goes on from them. */
    private val unfinished = ConcurrentHashMap<String, Unfinished>()

    override fun observe(album: BackCoverAlbum): Flow<AlbumCoverArt?> = flow {
        // Never a stale Discogs image on screen: forgotten before the row is read. With Discogs art
        // turned off, what came from Discogs goes from the screen at once.
        forgetStaleDiscogs()
        emitAll(combine(dao.observe(album.key), sources.discogs) { row, discogsOn -> row?.toArt()?.shown(discogsOn) })
    }.distinctUntilChanged()

    private suspend fun forgetStaleDiscogs() = dao.forgetDiscogsBefore(now() - DISCOGS_TTL_MS)

    override suspend fun resolve(album: BackCoverAlbum): AlbumCoverArt? {
        val key = album.key
        forgetStaleDiscogs()
        val discogsOn = sources.discogs.first()
        val askAgainBefore = maxOf(MATCHING_CHANGED_AT, sources.discogsOnSince())
        stored(key, askAgainBefore)?.let { return it.toArt().shown(discogsOn) }
        val lock = keyLocks.computeIfAbsent(key) { Mutex() }
        try {
            return lock.withLock {
                // Another caller may have finished the walk while this one waited.
                stored(key, askAgainBefore)?.let { return@withLock it.toArt().shown(discogsOn) }
                val failed = failedAt[key]
                if (failed != null && now() - failed < FAILURE_BACKOFF_MS) return@withLock null
                val startedNs = System.nanoTime()
                // Turned away a while ago, Discogs isn't asked: nor is MusicBrainz for its link.
                val askDiscogs = discogsOn && now() - sources.discogsRefusedAt() >= DISCOGS_REFUSED_MS
                val found = try {
                    val left = unfinished[key]
                    if (left != null) {
                        withDiscogs(left, askDiscogs)
                    } else {
                        lookUp(album, askDiscogs) { back ->
                            dao.upsert(AlbumBackCoverEntity(key, back.url, back.releaseMbid, now(), insideUrls = null))
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: DiscogsFailed) {
                    // Discogs alone: what the archive gave is kept and shown, in a row that doesn't
                    // stand (its inside not looked for yet, or attempted at the epoch).
                    android.util.Log.w(LOG_TAG, "${album.artist} - ${album.title}: Discogs failed, the archive's part kept")
                    val left = e.left
                    unfinished[key] = left
                    failedAt[key] = now()
                    if (left.back != null || left.inside != null) {
                        dao.upsert(
                            AlbumBackCoverEntity(
                                albumKey = key,
                                imageUrl = left.back?.url,
                                releaseMbid = left.back?.releaseMbid,
                                attemptedAt = 0,
                                insideUrls = left.inside?.joinToString("\n"),
                            ),
                        )
                    }
                    return@withLock null
                } catch (e: Exception) {
                    // LookupFailed, or anything a malformed reply set off: never the app's crash.
                    android.util.Log.w(LOG_TAG, "${album.artist} - ${album.title}: lookup failed (${e.javaClass.simpleName})")
                    failedAt[key] = now()
                    return@withLock null
                }
                failedAt.remove(key)
                unfinished.remove(key)
                groups.remove(key)
                android.util.Log.i(
                    LOG_TAG,
                    "${album.artist} - ${album.title}: back=${found.back != null}${if (found.backFromDiscogs) " (Discogs)" else ""}, " +
                        "inside=${found.inside.size}${if (found.insideFromDiscogs) " (Discogs)" else ""} " +
                        "in ${(System.nanoTime() - startedNs) / 1_000_000} ms",
                )
                val row = AlbumBackCoverEntity(
                    albumKey = key,
                    imageUrl = found.back?.url,
                    releaseMbid = found.back?.releaseMbid,
                    attemptedAt = now(),
                    insideUrls = found.inside.joinToString("\n"),
                    backFromDiscogs = found.backFromDiscogs,
                    insideFromDiscogs = found.insideFromDiscogs,
                    discogsPage = found.discogsPage,
                )
                dao.upsert(row)
                row.toArt()
            }
        } finally {
            if (!lock.isLocked) keyLocks.remove(key, lock)
        }
    }

    /**
     * The stored answer when it still stands: a full one from the archive (a back and inside
     * pages), or any other younger than [MISS_TTL_MS] (one with Discogs in it is cleared at
     * [DISCOGS_TTL_MS]: [forgetStaleDiscogs]). Not one whose inside was never looked for, nor a
     * partial one from before [askAgainBefore]: before the lookup last learned to find more
     * ([MATCHING_CHANGED_AT]), or before Discogs art was turned back on.
     */
    private suspend fun stored(key: String, askAgainBefore: Long): AlbumBackCoverEntity? =
        dao.get(key)?.takeIf { row ->
            val inside = row.insideUrls ?: return@takeIf false
            val full = row.imageUrl != null && inside.isNotEmpty() && !row.backFromDiscogs && !row.insideFromDiscogs
            full || (row.attemptedAt >= askAgainBefore && now() - row.attemptedAt < MISS_TTL_MS)
        }

    /** This answer with what came from Discogs left out when [discogsOn] is false (Discogs art off). */
    private fun AlbumCoverArt.shown(discogsOn: Boolean): AlbumCoverArt =
        if (discogsOn || (!backFromDiscogs && !insideFromDiscogs)) {
            this
        } else {
            AlbumCoverArt(
                back = back.takeUnless { backFromDiscogs },
                inside = if (insideFromDiscogs) emptyList() else inside,
            )
        }

    private fun AlbumBackCoverEntity.toArt() = AlbumCoverArt(
        back = imageUrl,
        inside = insideUrls?.split('\n')?.filter { it.isNotBlank() }.orEmpty(),
        backFromDiscogs = backFromDiscogs && imageUrl != null,
        insideFromDiscogs = insideFromDiscogs,
        discogsPage = discogsPage,
    )

    /** A back: its URL, and the MusicBrainz release it was scanned from (null for Discogs'). */
    private data class Found(val url: String, val releaseMbid: String?)

    private class Walk(
        val back: Found?,
        val inside: List<String>,
        val backFromDiscogs: Boolean = false,
        val insideFromDiscogs: Boolean = false,
        val discogsPage: String? = null,
    )

    /** What a Discogs release adds: a likely back, the rest of its images, and its page. */
    private class DiscogsArt(val back: String?, val inside: List<String>, val page: String?)

    /** Where the album is on Discogs: its [master], else a lone [release]; neither when nothing links to it. */
    private class DiscogsLink(val master: Long?, val release: Long?)

    /**
     * A lookup of [album] with the archive's part done: the release [group] (null: MusicBrainz has none), the [back] and [inside] the archive
     * gave (null: none found), the Discogs releases MusicBrainz links the group's releases to
     * ([linkedReleases]; null: not listed yet), and the [link] once it is known. What Discogs adds is
     * all that is left to ask for.
     */
    private class Unfinished(
        val album: BackCoverAlbum,
        val group: String?,
        val back: Found?,
        val inside: List<String>?,
        val linkedReleases: List<Long>?,
        val link: DiscogsLink? = null,
    ) {
        fun linkedTo(link: DiscogsLink) = Unfinished(album, group, back, inside, linkedReleases, link)
    }

    /** A call failed: nothing can be concluded about the album. */
    private class LookupFailed : Exception()

    /** Discogs, or MusicBrainz's link to it, failed; the archive's part is in [left]. */
    private class DiscogsFailed(val left: Unfinished) : Exception()

    private fun lookupFailed(step: String): LookupFailed {
        android.util.Log.w(LOG_TAG, "$step failed")
        return LookupFailed()
    }

    /**
     * The album's back and inside pages, empty when it has neither. [onBack] gets the back the
     * moment it is found, while the walk goes on for the inside. Throws [LookupFailed], or
     * [DiscogsFailed] with the archive's part when only Discogs kept it from ending.
     */
    private suspend fun lookUp(album: BackCoverAlbum, askDiscogs: Boolean, onBack: suspend (Found) -> Unit): Walk {
        // A walk a skip or a bad moment cut short goes on from its album the next time.
        val group = groups[album.key] ?: releaseGroupOf(album)?.also { groups[album.key] = it }
        // Not on MusicBrainz: Discogs may have it all the same.
            ?: return withDiscogs(Unfinished(album, group = null, back = null, inside = null, linkedReleases = null), askDiscogs)
        return coroutineScope { walkGroup(album, group, askDiscogs, onBack) }
    }

    private suspend fun CoroutineScope.walkGroup(
        album: BackCoverAlbum,
        group: String,
        askDiscogs: Boolean,
        onBack: suspend (Found) -> Unit,
    ): Walk {
        // The group's releases are listed while the archive is asked for its main edition (the
        // archive is the slow one, seconds through archive.org).
        val browse = async { musicBrainz.browseReleases(group) }
        // The group's listing only names the main edition. archive.org fails it now and then (half
        // the calls for Four Tops' Reach Out, 2026-10-25, retries and all): then the releases are
        // checked without it.
        val cover = coverArt.releaseGroup(group)
        if (cover == null) android.util.Log.w(LOG_TAG, "archive release group $group failed: checking its releases")
        // No art at all on the archive: Discogs alone.
        if (cover != null && cover.images.isEmpty() && cover.releaseMbid == null) {
            return withDiscogs(Unfinished(album, group, null, null, browse.await()?.let(::discogsReleaseIds)), askDiscogs)
        }

        var back: Found? = null
        var inside: List<String>? = null
        var answered = false
        // Releases whose listing failed: any of them may hold the back the answers lacked.
        val failed = mutableListOf<String>()
        suspend fun read(id: String, listing: CaaListing?) {
            if (listing == null) {
                failed += id
                return
            }
            answered = true
            var foundBack = false
            if (back == null) {
                backCoverImage(listing)?.let {
                    back = Found(it.url, id)
                    foundBack = true
                }
            }
            if (inside == null) {
                insidePages(listing).takeIf { it.isNotEmpty() }?.let { pages ->
                    inside = pages.take(MAX_INSIDE_PAGES).map { it.url }
                }
            }
            // A back that ends the walk is stored once, with the inside, at its end.
            if (foundBack && inside == null) back?.let { onBack(it) }
        }
        fun done() = back != null && inside != null

        // The main edition alone first: when it has both, its releases needn't be read. Its listing
        // is asked for while the releases are listed, and set aside unread when they say it holds a
        // front alone: good kid, m.A.A.d city's is a digital release with nothing but its front
        // (2026-10-31), an answer that says nothing of the album. When the releases can't be
        // listed, it is read all the same: it may answer it all.
        val main = cover?.releaseMbid
        val mainListing = main?.let { async { coverArt.release(it) } }
        val releases = browse.await()
        // Releases MusicBrainz says hold no more than a front aren't asked about: on Reach Out,
        // seven of its eight official releases are skipped this way (2026-10-25).
        val bare = releases?.let { releasesWithoutMoreArt(it) }.orEmpty()
        val mainRead = main?.takeIf { it !in bare }
        if (mainRead != null && mainListing != null) read(mainRead, mainListing.await()) else mainListing?.cancel()
        if (done()) return Walk(back, inside.orEmpty())

        if (releases == null) throw lookupFailed("MusicBrainz releases of $group")
        val candidates = rankReleasesForBack(releases).filter { it != main && it !in bare }.take(MAX_RELEASES_CHECKED)
        for (batch in candidates.chunked(PARALLEL_CHECKS)) {
            coroutineScope {
                val pending = batch.map { id -> id to async { coverArt.release(id) } }
                // In rank order, so a better-ranked release wins over a faster reply; once both are
                // in hand, the slower listings still out are cancelled.
                for ((id, listing) in pending) {
                    read(id, listing.await())
                    if (done()) break
                }
                pending.forEach { it.second.cancel() }
            }
            if (done()) break
        }
        // The archive failing is no answer: when no listing could be read, or no back was found
        // while a listing that failed may hold one (MusicBrainz doesn't say that release has none).
        // archive.org failed most reads for good kid, m.A.A.d city on 2026-10-31, and the miss kept
        // then hid its back for 30 days. A back from Discogs still stands in; without one, nothing
        // is stored and the album is asked again after the backoff.
        val noBack = releasesWithoutBack(releases)
        val archiveFailed = (!answered && (mainRead != null || candidates.isNotEmpty())) ||
            (back == null && failed.any { it !in noBack })
        val walk = try {
            withDiscogs(Unfinished(album, group, back, inside, discogsReleaseIds(releases)), askDiscogs)
        } catch (e: DiscogsFailed) {
            // With listings missing too, the archive's part isn't done: the whole walk again.
            if (archiveFailed && back == null) throw lookupFailed("archive listings of $group, and Discogs")
            throw e
        }
        if (archiveFailed && walk.back == null) throw lookupFailed("archive listings of $group")
        return walk
    }

    /**
     * What the archive gave ([start]), with Discogs' standing in for what's missing, unless
     * [askDiscogs] is false (Discogs art turned off, or Discogs turning Stash away: the archive's
     * alone, Discogs not asked). Throws [DiscogsFailed] when MusicBrainz's link or Discogs fails,
     * with everything found so far: the next try goes on from there after the backoff.
     */
    private suspend fun withDiscogs(start: Unfinished, askDiscogs: Boolean): Walk {
        val back = start.back
        val inside = start.inside
        val archives = Walk(back, inside.orEmpty())
        if ((back != null && inside != null) || !askDiscogs) return archives
        var left = start
        val found = try {
            val link = start.link ?: discogsLink(start).also { left = start.linkedTo(it) }
            discogsArt(link)
        } catch (e: CancellationException) {
            throw e
        } catch (e: DiscogsRefused) {
            android.util.Log.w(LOG_TAG, "Discogs turned Stash away: the archive alone for a while")
            sources.discogsRefused(now())
            return archives
        } catch (e: Exception) {
            // LookupFailed, or anything a malformed reply set off.
            throw DiscogsFailed(left)
        }
        val discogsBack = found?.back?.takeIf { back == null }
        val discogsInside = found?.inside?.takeIf { inside == null && it.isNotEmpty() }
        return Walk(
            back = back ?: discogsBack?.let { Found(it, releaseMbid = null) },
            inside = inside ?: discogsInside.orEmpty(),
            backFromDiscogs = discogsBack != null,
            insideFromDiscogs = discogsInside != null,
            discogsPage = found?.page?.takeIf { discogsBack != null || discogsInside != null },
        )
    }

    /**
     * Where MusicBrainz says the album is on Discogs: the master the release group links to, else
     * the first Discogs release one of the group's releases links to ([discogsReleaseIds]; the
     * releases are listed here when the walk couldn't). Two MusicBrainz calls at most. Where it
     * says nothing (23 of 34 albums that got this far, 2027-01-01), Discogs is searched. Throws
     * [LookupFailed] and [DiscogsRefused].
     */
    private suspend fun discogsLink(start: Unfinished): DiscogsLink {
        val group = start.group ?: return searched(start.album)
        val rels = musicBrainz.releaseGroupUrlRels(group) ?: throw lookupFailed("MusicBrainz links of $group")
        discogsMasterId(rels)?.let { return DiscogsLink(master = it, release = null) }
        val linked = start.linkedReleases
            ?: discogsReleaseIds(musicBrainz.browseReleases(group) ?: throw lookupFailed("MusicBrainz releases of $group"))
        return linked.firstOrNull()?.let { DiscogsLink(master = null, release = it) } ?: searched(start.album)
    }

    /** Where Discogs' own search finds [album] ([discogsHit]). */
    private suspend fun searched(album: BackCoverAlbum): DiscogsLink {
        val hit = discogsHit(answered(discogs.search(album.artist, plainAlbumTitle(album.title))), album.artist, album.title)
        val master = hit?.let { if (it.isMaster) it.id else it.masterId }
        return DiscogsLink(master = master, release = hit?.id?.takeIf { master == null })
    }

    /**
     * The album on Discogs: its master's most-collected vinyl, else CD ([mostCollected]), and from
     * its images the back ([discogsBackIndex]) and the rest ([discogsInside]). A lone release's
     * master is asked the same way, else that release is read itself. Null when nothing links to
     * Discogs or the master has no physical release. Two to four Discogs calls, plus two thumbnails
     * when the back is in doubt ([needsSeamCheck]). Throws [LookupFailed] and [DiscogsRefused].
     */
    private suspend fun discogsArt(link: DiscogsLink): DiscogsArt? {
        var linked: DiscogsRelease? = null
        val master = link.master ?: run {
            val release = answered(discogs.release(link.release ?: return null))
            linked = release
            release.masterId ?: return artOf(release)
        }
        val id = mostCollected(answered(discogs.versions(master, "Vinyl")))
            ?: mostCollected(answered(discogs.versions(master, "CD")))
            ?: return linked?.let { artOf(it) }
        val release = linked?.takeIf { it.id == id } ?: answered(discogs.release(id))
        return artOf(release)
    }

    /**
     * A Discogs [reply], or [LookupFailed] without one. The first one after Discogs had turned Stash
     * away says it answers again.
     */
    private suspend fun <T : Any> answered(reply: T?): T {
        if (reply == null) throw lookupFailed("Discogs")
        if (sources.discogsRefusedAt() != 0L) sources.discogsAnswered(now())
        return reply
    }

    /** A Discogs release's back and inside pages, and its page. Throws [LookupFailed]. */
    private suspend fun artOf(release: DiscogsRelease): DiscogsArt {
        val halvesJoin = needsSeamCheck(release) && run {
            val left = discogs.pixels(release.images[1].thumb!!) ?: throw LookupFailed()
            val right = discogs.pixels(release.images[2].thumb!!) ?: throw LookupFailed()
            seamGap(left, right) < HALVES_JOIN_BELOW
        }
        val backIndex = discogsBackIndex(release, halvesJoin)
        return DiscogsArt(
            back = backIndex?.let { release.images[it].url },
            inside = discogsInside(release, backIndex).take(MAX_INSIDE_PAGES).map { it.url },
            page = release.page,
        )
    }

    /** The album's MusicBrainz release group: by the song's ISRC first, then by title. Throws [LookupFailed]. */
    private suspend fun releaseGroupOf(album: BackCoverAlbum): String? {
        if (album.isrc != null) {
            // No answer, and the title still finds most albums: the ISRC is only surer of the recording.
            musicBrainz.searchRecordingsByIsrc(album.isrc)?.let { releaseGroupFromIsrcSearch(it, album.title) }?.let { return it }
        }
        // The plain title first, one search for most albums: a phrase search needs every word, so
        // "Abbey Road (Remastered)" finds nothing that "Abbey Road" doesn't. The full title only if
        // the plain one finds no album of that name.
        val plain = plainAlbumTitle(album.title)
        val hits = musicBrainz.searchReleaseGroups(album.artist, plain) ?: throw lookupFailed("MusicBrainz title search")
        releaseGroupFromSearch(hits, album.title, album.artist)?.let { return it }
        if (plain != album.title) {
            val fullHits = musicBrainz.searchReleaseGroups(album.artist, album.title) ?: throw LookupFailed()
            releaseGroupFromSearch(fullHits, album.title, album.artist)?.let { return it }
        }
        // An edition titled apart from its album ("OK Computer OKNOTOK 1997 2017") is no release
        // group's title, but its releases' title: one more search, for the albums found no other way.
        val releases = musicBrainz.searchReleases(album.artist, album.title) ?: throw lookupFailed("MusicBrainz release search")
        releaseGroupFromReleaseSearch(releases, album.title, album.artist)?.let { return it }
        if (album.song == null) return null
        // By many acts, and only the song's own is known: no search by that act finds the album, the song on it does
        // (every song of The Nightmare Before Christmas looked its album up by its own singer, and found none).
        val recordings = musicBrainz.searchRecordingsOnAlbum(SongKey.bareTitle(album.song), plain) ?: throw lookupFailed("MusicBrainz song search")
        releaseGroupFromSongSearch(recordings, album.title, album.songArtist ?: album.artist)?.let { return it }
        // Spelled with other marks there: "The Singles 86>98" is no phrase of "The Singles 86-98".
        val byWords = musicBrainz.searchReleaseGroupsByWords(album.artist, plain) ?: throw lookupFailed("MusicBrainz word search")
        return releaseGroupFromSearch(byWords, album.title, album.artist)
    }

    companion object {
        /** A partial answer (no back, or nothing inside) is looked up again after this long: 30 days. */
        const val MISS_TTL_MS = 30L * 24 * 60 * 60 * 1000

        /**
         * When the lookup last learned to find more (2027-01-01: soundtracks and other albums by many
         * acts, titles spelled with other marks; 2026-10-31: misses it stored when archive.org
         * failed every listing past a main edition with a front alone; 2026-10-25: titles with an
         * edition or a span of years at the end, editions titled apart from their album, the
         * releases' Discogs links): a partial answer stored before it is looked up again, not held
         * for [MISS_TTL_MS]. Moved forward whenever the matching finds albums it used to miss.
         */
        const val MATCHING_CHANGED_AT = 1_798_800_996_210L

        /** What came from Discogs is kept this long at most: 6 hours, its API terms' limit. */
        const val DISCOGS_TTL_MS = 6L * 60 * 60 * 1000

        /** After a failed lookup, the album waits this long before another: 2 minutes. */
        const val FAILURE_BACKOFF_MS = 2L * 60 * 1000

        /** Turned away by Discogs, Stash leaves it alone this long before it asks once more: 6 hours. */
        const val DISCOGS_REFUSED_MS = 6L * 60 * 60 * 1000

        /** Releases whose listings are fetched at once. */
        const val PARALLEL_CHECKS = 4

        /** Releases checked at most (an album like Rumours has over a hundred). */
        const val MAX_RELEASES_CHECKED = 12

        /** Inside pages kept at most: a box set's booklet can run past a hundred. */
        const val MAX_INSIDE_PAGES = 40

        private const val LOG_TAG = "BackCover"
    }
}
