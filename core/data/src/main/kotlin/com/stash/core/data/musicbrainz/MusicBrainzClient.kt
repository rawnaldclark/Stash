package com.stash.core.data.musicbrainz

import com.stash.data.ytmusic.model.SocialLink
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/** Client-direct MusicBrainz access. Returns the relations-bearing artist
 *  JsonObject (from `?inc=url-rels&fmt=json`) or null on failure/no-match. */
interface MusicBrainzClient {
    /** MBID lookup; null on 404/failure (caller then tries [searchByName]). */
    suspend fun lookupUrlRels(mbid: String): JsonObject?
    /** Name search that resolves an MBID (score+type gated) then fetches its
     *  url-rels; null if no confident match. */
    suspend fun searchByName(name: String): JsonObject?

    /** Recordings with this ISRC, each with its releases (release group and media inside); null on
     *  failure, an empty `recordings` list when MusicBrainz has none. */
    suspend fun searchRecordingsByIsrc(isrc: String): JsonObject?

    /** Release groups titled [album] by [artist] (Lucene search, scored); null on failure. */
    suspend fun searchReleaseGroups(artist: String, album: String): JsonObject?

    /**
     * Releases titled [album] by [artist] (Lucene search, scored), each with its release group; null
     * on failure. For an edition titled apart from its album ("OK Computer OKNOTOK 1997 2017").
     */
    suspend fun searchReleases(artist: String, album: String): JsonObject? = null

    /**
     * Release groups by [artist] with any of [album]'s words in their title (Lucene search, scored),
     * for a title spelled with other marks there ("The Singles 86-98" is "The Singles 86>98", which a
     * phrase search doesn't find); null on failure.
     */
    suspend fun searchReleaseGroupsByWords(artist: String, album: String): JsonObject? = null

    /**
     * Recordings of [song] on a release titled [album], whoever they are credited to (Lucene search,
     * scored), each with its releases: for an album by many acts, which no search by one of them
     * finds; null on failure.
     */
    suspend fun searchRecordingsOnAlbum(song: String, album: String): JsonObject? = null

    /** A release group's official releases with their media (formats); null on failure. */
    suspend fun browseReleases(releaseGroupId: String): JsonObject?

    /** A release group with its URL relationships (its Discogs master among them); null on failure. */
    suspend fun releaseGroupUrlRels(releaseGroupId: String): JsonObject?

    /** A release with its URL relationships (its Discogs release among them); null on failure. */
    suspend fun releaseUrlRels(releaseId: String): JsonObject?

    /** Artists named like [name] (Lucene search, scored, up to 5); null on failure. For artist families. */
    suspend fun searchArtists(name: String): JsonObject? = null

    /** An artist with its relationships to other artists (members, bands, performance names); null on failure. */
    suspend fun artistRels(mbid: String): JsonObject? = null

    /** A recording search with a Lucene [query] the caller has already escaped; null on failure. */
    suspend fun searchRecordings(query: String, limit: Int = 100): JsonObject? = null
}

private val HOST_KIND = linkedMapOf(
    "instagram.com" to "instagram", "twitter.com" to "x", "x.com" to "x",
    "tiktok.com" to "tiktok", "facebook.com" to "facebook",
    "youtube.com" to "youtube", "soundcloud.com" to "soundcloud", "bandcamp.com" to "bandcamp",
)
private val LUCENE = Regex("""([+\-!(){}\[\]^"~*?:\\/]|&&|\|\|)""")

fun escapeLucene(name: String): String = name.replace(LUCENE) { "\\" + it.value }

/** Map an artist `relations` payload to ordered, de-duped social links.
 *  Host-based for platforms; `official homepage` type -> website. Skips ended. */
fun mapSocials(rels: JsonObject): List<SocialLink> {
    val out = LinkedHashMap<String, SocialLink>() // key = kind -> one link per platform, first wins
    val relations = rels["relations"]?.jsonArray ?: return emptyList()
    for (el in relations) {
        val rel = el.jsonObject
        if (rel["ended"]?.jsonPrimitive?.content == "true") continue
        val url = rel["url"]?.jsonObject?.get("resource")?.jsonPrimitive?.content ?: continue
        val type = rel["type"]?.jsonPrimitive?.content
        val kind = when {
            type == "official homepage" -> "website"
            else -> HOST_KIND.entries.firstOrNull { host(url).endsWith(it.key) }?.value
        } ?: continue
        // Dedupe by kind: an artist listing both twitter.com and x.com must not
        // yield two identical "x" icons. First relation for a kind wins.
        out.putIfAbsent(kind, SocialLink(kind, url))
    }
    return out.values.toList()
}

private fun host(url: String): String =
    url.substringAfter("://", url).substringBefore('/').removePrefix("www.").lowercase()
