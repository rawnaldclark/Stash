package com.stash.core.data.listenbrainz

import com.stash.core.data.weblink.handoff.WireSong
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull

/**
 * What a ListenBrainz playlist is, as far as Stash tells them apart (issue #1113).
 *
 * ListenBrainz makes playlists *for* each listener from their listens (troi-bot's "created for" playlists): Weekly Jams
 * (songs they already love), Weekly Exploration (songs new to them), Daily Jams (only for those who follow troi-bot), and
 * a yearly round-up. Which one a playlist is comes from its `source_patch`, the name of the troi patch that made it, and
 * from its title only when that is missing.
 */
enum class ListenBrainzPlaylistKind(val sourcePatch: String, val titlePrefix: String) {
    WEEKLY_JAMS("weekly-jams", "Weekly Jams"),
    WEEKLY_EXPLORATION("weekly-exploration", "Weekly Exploration"),
    DAILY_JAMS("daily-jams", "Daily Jams"),

    /** A round-up ("Top Discoveries of 2025") or any patch Stash doesn't know: listed only by its title. */
    OTHER("", ""),
}

/** One playlist in a listener's "created for you" list: what it is, without its songs. */
data class ListenBrainzPlaylistSummary(
    val mbid: String,
    val title: String,
    val kind: ListenBrainzPlaylistKind,
    /** When ListenBrainz made it, as written (ISO 8601), or null. Newest first is the order the API lists them in. */
    val date: String?,
) {
    /** The playlist's page, which Stash's own "paste a link" opens ([com.stash.core.data.link.MusicLinks]). */
    val url: String get() = ListenBrainzPlaylists.playlistUrl(mbid)
}

/** A playlist with its songs, as [com.stash.core.data.link.LinkImporter] brings it in. */
data class ListenBrainzPlaylist(
    val mbid: String,
    val title: String,
    val creator: String?,
    val kind: ListenBrainzPlaylistKind,
    val songs: List<WireSong>,
)

/**
 * Reads ListenBrainz playlists, which come as JSPF (the JSON form of XSPF), with MusicBrainz's extensions:
 *
 * ```
 * { "playlist": {
 *     "title": "Weekly Jams for rob, week of 2026-12-14 Mon",
 *     "creator": "troi-bot",
 *     "identifier": "https://listenbrainz.org/playlist/<mbid>",
 *     "date": "2026-12-14T00:00:00+00:00",
 *     "extension": { "https://musicbrainz.org/doc/jspf#playlist": {
 *         "created_for": "rob",
 *         "additional_metadata": { "algorithm_metadata": { "source_patch": "weekly-jams" } } } },
 *     "track": [ { "title": …, "creator": …, "album": …, "duration": <ms>,
 *                  "identifier": ["https://musicbrainz.org/recording/<mbid>"] } ] } }
 * ```
 *
 * The "created for" list (`/1/user/<name>/playlists/createdfor`) is the same playlists without their tracks, under
 * `"playlists": [ { "playlist": { … } } ]`. Pure: no network, so it can be tested off-device. Anything malformed is
 * left out, never thrown: a playlist missing a field reads as less, not as an error.
 */
object ListenBrainzPlaylists {
    const val PLAYLIST_EXTENSION = "https://musicbrainz.org/doc/jspf#playlist"
    const val TRACK_EXTENSION = "https://musicbrainz.org/doc/jspf#track"

    /** The most songs one playlist brings in. Troi's playlists are 50; a listener's own can be far longer. */
    const val MAX_SONGS = 2_000

    private val json = Json { ignoreUnknownKeys = true }
    private val MBID = Regex("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}")

    fun playlistUrl(mbid: String) = "https://listenbrainz.org/playlist/${mbid.lowercase()}/"

    /** The last MBID in [identifier] (`https://listenbrainz.org/playlist/<mbid>`, `…/recording/<mbid>`), lower case. */
    fun mbidIn(identifier: String?): String? = identifier?.let { MBID.findAll(it).lastOrNull()?.value?.lowercase() }

    /** The "created for" list's playlists, in the order given (newest first). */
    fun parseCreatedFor(body: String): List<ListenBrainzPlaylistSummary> {
        val root = parse(body) as? JsonObject ?: return emptyList()
        val list = root["playlists"] as? JsonArray ?: return emptyList()
        return list.mapNotNull { entry ->
            val playlist = (entry as? JsonObject)?.get("playlist") as? JsonObject ?: return@mapNotNull null
            val mbid = mbidIn(playlist.string("identifier")) ?: return@mapNotNull null
            val title = playlist.string("title")?.trim().orEmpty()
            ListenBrainzPlaylistSummary(mbid, title, kindOf(playlist), playlist.string("date"))
        }
    }

    /** One playlist with its songs (`/1/playlist/<mbid>`), or null when [body] is not one. */
    fun parsePlaylist(body: String): ListenBrainzPlaylist? {
        val root = parse(body) as? JsonObject ?: return null
        val playlist = root["playlist"] as? JsonObject ?: return null
        val mbid = mbidIn(playlist.string("identifier")) ?: return null
        val tracks = playlist["track"] as? JsonArray ?: JsonArray(emptyList())
        return ListenBrainzPlaylist(
            mbid = mbid,
            title = playlist.string("title")?.trim()?.takeIf { it.isNotEmpty() } ?: "ListenBrainz playlist",
            creator = playlist.string("creator")?.trim()?.takeIf { it.isNotEmpty() },
            kind = kindOf(playlist),
            songs = tracks.asSequence().mapNotNull { (it as? JsonObject)?.let(::songOf) }.take(MAX_SONGS).toList(),
        )
    }

    /**
     * The newest playlist of each kind in [playlists] (listed newest first), Weekly Jams then Weekly Exploration then Daily
     * Jams: what the ListenBrainz card offers. A round-up or an unknown kind is never one of them.
     */
    fun latestOfEachKind(playlists: List<ListenBrainzPlaylistSummary>): List<ListenBrainzPlaylistSummary> =
        listOf(ListenBrainzPlaylistKind.WEEKLY_JAMS, ListenBrainzPlaylistKind.WEEKLY_EXPLORATION, ListenBrainzPlaylistKind.DAILY_JAMS)
            .mapNotNull { kind -> playlists.filter { it.kind == kind }.maxByOrNull { it.date.orEmpty() } }

    /** Which playlist [playlist] is: by its `source_patch`, else by its title. */
    internal fun kindOf(playlist: JsonObject): ListenBrainzPlaylistKind {
        val patch = sourcePatchOf(playlist)?.lowercase()
        if (patch != null) {
            ListenBrainzPlaylistKind.entries.firstOrNull { it.sourcePatch.isNotEmpty() && it.sourcePatch == patch }?.let { return it }
            // A patch Stash doesn't know is not to be guessed from its title.
            return ListenBrainzPlaylistKind.OTHER
        }
        val title = playlist.string("title").orEmpty().trim()
        return ListenBrainzPlaylistKind.entries.firstOrNull {
            it.titlePrefix.isNotEmpty() && title.startsWith(it.titlePrefix, ignoreCase = true)
        } ?: ListenBrainzPlaylistKind.OTHER
    }

    private fun sourcePatchOf(playlist: JsonObject): String? {
        val extension = (playlist["extension"] as? JsonObject)?.get(PLAYLIST_EXTENSION) as? JsonObject ?: return null
        val additional = extension["additional_metadata"] as? JsonObject ?: return null
        val algorithm = additional["algorithm_metadata"] as? JsonObject
        return (algorithm?.string("source_patch") ?: additional.string("source_patch"))?.trim()?.takeIf { it.isNotEmpty() }
    }

    private fun songOf(track: JsonObject): WireSong? {
        val title = track.string("title")?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val artist = track.string("creator")?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val extension = (track["extension"] as? JsonObject)?.get(TRACK_EXTENSION) as? JsonObject
        val release = (extension?.get("additional_metadata") as? JsonObject)?.string("caa_release_mbid")?.let(::mbidIn)
        return WireSong(
            title = title,
            artist = artist,
            album = track.string("album")?.trim()?.takeIf { it.isNotEmpty() },
            // JSPF's duration is milliseconds.
            durationMs = (track["duration"] as? JsonPrimitive)?.longOrNull?.takeIf { it > 0 },
            // The Cover Art Archive's front cover of the release ListenBrainz matched the song to, when it named one.
            artwork = listOfNotNull(release?.let { "https://coverartarchive.org/release/$it/front-250" }),
        )
    }

    private fun parse(body: String): JsonElement? = runCatching { json.parseToJsonElement(body) }.getOrNull()

    /** A string field; an identifier may be one string or a list of them (JSPF allows both), and the first is taken. */
    private fun JsonObject.string(key: String): String? = when (val v = this[key]) {
        is JsonPrimitive -> if (v.isString) v.contentOrNull else null
        is JsonArray -> (v.firstOrNull() as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
        else -> null
    }
}
