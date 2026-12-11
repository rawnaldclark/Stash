package com.stash.data.download.matching

import android.util.Log
import com.stash.core.common.TrackCanonical
import com.stash.core.common.YouTubeSongTitle
import com.stash.core.common.strictCanonical
import com.stash.data.download.ytdlp.YtDlpSearchResult
import com.stash.data.ytmusic.YTMusicApiClient
import com.stash.data.ytmusic.model.SearchResultSection
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.withTimeoutOrNull
import javax.inject.Inject

/** The song a search is for, when only its versions should be listed ([ManualMatchSearcher.search]). */
data class VersionsOf(val artist: String, val title: String)

/**
 * "Find it yourself"'s search (#19) for a screen outside Failed Matches: Now Playing's "Find a better match" lists
 * the versions it finds. The same two searches, the same rows in the same order ([manualSearchMatches]); what only
 * Failed Matches needs (leaving out videos other songs already own, since a pick there relinks the library row)
 * stays in Failed Matches.
 */
class ManualMatchSearcher @Inject constructor(
    private val ytMusicApi: YTMusicApiClient,
    private val searchExecutor: HybridSearchExecutor,
    private val matchScorer: MatchScorer,
) {

    /** What the search box starts with for a song: its artist and title, as you'd type them into Search. */
    fun queryFor(artist: String, title: String): String = manualSearchQuery(artist, title)

    /**
     * Searches for [words] on behalf of song [trackId]. Emits the whole search so far: searching, then YouTube
     * Music's rows as soon as they're in, then the same rows with the lengths YouTube Music gave for them, then every
     * row once all of YouTube has answered (its rows only ever go below, so nothing on screen moves). A row with no
     * length takes the one all of YouTube gives the same video, else YouTube Music's own ([YTMusicApiClient.getSong]);
     * still none, and it shows none. Never throws but for cancellation.
     *
     * @param versionsOf the song whose versions are wanted: a row that is another song (the artist's other songs a
     *   search for "artist title" turns up) is left out ([onlyVersionsOf]). Null for the words the listener typed, whose
     *   rows all show.
     */
    fun search(trackId: Long, words: String, versionsOf: VersionsOf? = null): Flow<ManualSearch> = flow {
        val query = words.trim()
        if (query.isEmpty()) {
            emit(ManualSearch(trackId = trackId, query = words))
            return@flow
        }
        fun List<ManualMatch>.kept() = if (versionsOf == null) this else onlyVersionsOf(versionsOf, matchScorer)

        emit(ManualSearch(trackId = trackId, query = words, searchingMusic = true, searchingYouTube = true))
        coroutineScope {
            val youTube = async { allOfYouTube(query) }
            val music = youTubeMusic(query)
            val musicRows = manualSearchMatches(music.orEmpty(), emptyList(), excludeVideoId = null).kept()
            emit(ManualSearch(trackId = trackId, query = words, results = musicRows, searchingYouTube = true))
            val lengths = lengthsOf(musicRows)
            if (lengths.isNotEmpty()) {
                emit(
                    ManualSearch(
                        trackId = trackId,
                        query = words,
                        results = musicRows.withLengths(lengths),
                        searchingYouTube = true,
                    ),
                )
            }
            val videos = youTube.await()
            emit(
                ManualSearch(
                    trackId = trackId,
                    query = words,
                    results = manualSearchMatches(music.orEmpty(), videos, excludeVideoId = null).kept()
                        .withLengthsFrom(videos)
                        .withLengths(lengths),
                    failed = music == null && videos.isEmpty(),
                ),
            )
        }
    }

    private suspend fun youTubeMusic(query: String): List<SearchResultSection>? = try {
        ytMusicApi.searchAll(query).sections
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.w(TAG, "YouTube Music didn't answer for '$query': ${e.message}")
        null
    }

    /** Never throws but for cancellation: a failure inside its async would cancel the YouTube Music half with it. */
    private suspend fun allOfYouTube(query: String): List<YtDlpSearchResult> = try {
        searchExecutor.searchYtDlpDirect(query, maxResults = YOUTUBE_RESULTS)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.w(TAG, "YouTube search failed for '$query': ${e.message}")
        emptyList()
    }

    /**
     * The lengths YouTube Music gives, by video id, for those of [rows] that came without one: its flat search rows
     * (the layout most listeners get) carry none. One look-up per row, all at once, each given
     * [LENGTH_LOOKUP_MS]; a row it couldn't get stays without.
     */
    private suspend fun lengthsOf(rows: List<ManualMatch>): Map<String, Double> {
        val missing = rows.filter { it.candidate.durationSeconds <= 0.0 }
            .map { it.candidate.videoId }
            .distinct()
            .take(MAX_LENGTH_LOOKUPS)
        if (missing.isEmpty()) return emptyMap()
        return coroutineScope {
            missing.map { id -> async { id to withTimeoutOrNull(LENGTH_LOOKUP_MS) { lengthOf(id) } } }.awaitAll()
        }.mapNotNull { (id, seconds) -> seconds?.let { id to it } }.toMap()
    }

    private suspend fun lengthOf(videoId: String): Double? = try {
        ytMusicApi.getSong(videoId)?.durationMs?.takeIf { it > 0L }?.let { it / 1_000.0 }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.w(TAG, "No length for $videoId: ${e.message}")
        null
    }

    private companion object {
        const val TAG = "ManualMatchSearcher"

        /** As many as Failed Matches' finder asks all of YouTube for. */
        const val YOUTUBE_RESULTS = 10

        /** YouTube Music lists at most five rows (its top result and four songs); a little room above that. */
        const val MAX_LENGTH_LOOKUPS = 6

        /** How long one length look-up may take before its row goes on without a length. */
        const val LENGTH_LOOKUP_MS = 5_000L
    }
}

/**
 * The rows that are a version of [song]: a row's title holds the song's own title as a run of whole words, the way
 * the download matcher's title gate reads a YouTube title ([MatchScorer.titleContainsTarget]). The song's title is
 * read first as YouTube titles are ([YouTubeSongTitle]: without "Artist - ", upload noise or a version), so a library
 * row named "Radiohead - Reckoner (Official Video)" or "Reckoner - 2011 Remaster" looks for "Reckoner". So a live,
 * acoustic, remastered or covered "Reckoner", its music video and "Reckoner - From The Basement" stay, and the
 * artist's "Nude" and "Codex" go. A song whose title has no words to look for keeps every row.
 */
internal fun List<ManualMatch>.onlyVersionsOf(song: VersionsOf, matchScorer: MatchScorer): List<ManualMatch> {
    val title = YouTubeSongTitle.parse(song.title, song.artist).title.ifBlank { song.title }
    if (strictCanonical(TrackCanonical.title(title)).isEmpty()) return this
    return filter { row -> matchScorer.titleContainsTarget(title, row.candidate.title) }
}

/** These rows, each one without a length given the length [videos] has for the same video. */
internal fun List<ManualMatch>.withLengthsFrom(videos: List<YtDlpSearchResult>): List<ManualMatch> =
    withLengths(videos.filter { it.duration > 0.0 }.associate { it.id to it.duration })

/** These rows, each one without a length given the one [lengths] has for its video (seconds, by video id). */
internal fun List<ManualMatch>.withLengths(lengths: Map<String, Double>): List<ManualMatch> {
    if (lengths.isEmpty()) return this
    return map { match ->
        val length = lengths[match.candidate.videoId]
        if (match.candidate.durationSeconds > 0.0 || length == null) match
        else match.copy(candidate = match.candidate.copy(durationSeconds = length))
    }
}
