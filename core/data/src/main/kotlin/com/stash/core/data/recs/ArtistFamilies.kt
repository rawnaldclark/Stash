package com.stash.core.data.recs

import com.stash.core.data.db.dao.ArtistFamilyDao
import com.stash.core.data.db.entity.ArtistFamilyEntity
import com.stash.core.data.musicbrainz.MusicBrainzClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.CoroutineContext
import javax.inject.Inject
import javax.inject.Singleton

/**
 * One artist's family: the artist, its other names, its bands and their members' other projects.
 *
 * Measured on 12-04: Last.fm's closest "similar artists" are often the seed's own family (MF DOOM's top 4 are
 * Viktor Vaughn, King Geedorah, Madvillain and DANGERDOOM), so a station or Discover that treats them as new
 * artists fills its start with the seed under other names. [contains] is what lets them count as the seed.
 */
class ArtistFamily internal constructor(
    /** [ArtistKey.of] of the artist this family is for. */
    val key: String,
    private val keys: Set<String>,
    /** Whether MusicBrainz knew the artist; false means the name rules alone decide. */
    val fromMusicBrainz: Boolean,
) {
    /** Whether [name] is this artist, one of its family, or a credit that includes either ("X feat. Y"). */
    operator fun contains(name: String): Boolean = ArtistKey.creditKeys(name).any { it in keys }

    companion object {
        /** The family the name rules alone can tell: the artist's own spellings and the names in its credit. */
        fun byName(name: String): ArtistFamily =
            ArtistFamily(ArtistKey.of(name), ArtistKey.creditKeys(name).toSet(), fromMusicBrainz = false)
    }
}

/**
 * Looks families up on MusicBrainz and keeps them for [FOUND_TTL_MS] in `artist_family`.
 *
 * A lookup costs 2 calls for most artists and up to [MAX_PEOPLE] more for a band (one per member, to reach the
 * members' other projects), at MusicBrainz's one call a second. So nothing that must answer at once waits for
 * it: a station starts on [ArtistFamily.byName] and asks [of] for its later batches.
 */
@Singleton
class ArtistFamilies @Inject constructor(
    private val musicBrainz: MusicBrainzClient,
    private val dao: ArtistFamilyDao,
) {
    /** Test seam: the clock. */
    internal var now: () -> Long = System::currentTimeMillis

    private val memory = ConcurrentHashMap<String, ArtistFamily>()
    private val json = Json { ignoreUnknownKeys = true }

    /** The family of [name], from memory, the table, or MusicBrainz; the name rules alone when none can say. */
    suspend fun of(name: String): ArtistFamily {
        val key = ArtistKey.of(name)
        memory[key]?.let { return it }
        val stored = dao.get(key)
        if (stored != null && !isStale(stored)) return remember(name, stored)
        val looked = try {
            lookUp(name)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        }
        if (looked == null) {
            // MusicBrainz didn't answer: keep an old row if there is one, and try again next time.
            return stored?.let { remember(name, it) } ?: ArtistFamily.byName(name)
        }
        dao.upsert(looked)
        return remember(name, looked)
    }

    /** Test seam: where lookups started by [within] run. */
    internal var lookupContext: CoroutineContext = Dispatchers.IO

    /** Lookups that outlive whoever asked; [within] waits on them only a moment. */
    private val scope by lazy { CoroutineScope(SupervisorJob() + lookupContext) }
    private val inFlight = ConcurrentHashMap<String, Deferred<ArtistFamily>>()

    /**
     * [of], waiting at most [waitMs]. Past that, what is [known] now, while the lookup carries on and is stored: a
     * station's later batches and its next start get it. One lookup per artist at a time, however many ask.
     */
    suspend fun within(name: String, waitMs: Long): ArtistFamily {
        val key = ArtistKey.of(name)
        memory[key]?.let { return it }
        val job = inFlight.computeIfAbsent(key) {
            scope.async(start = CoroutineStart.LAZY) { of(name) }.also { d -> d.invokeOnCompletion { inFlight.remove(key, d) } }
        }
        job.start()
        return withTimeoutOrNull(waitMs) { job.await() } ?: known(name)
    }

    /** The family [of] would give, without waiting on MusicBrainz: memory or the table, else the name rules. */
    suspend fun known(name: String): ArtistFamily {
        val key = ArtistKey.of(name)
        memory[key]?.let { return it }
        return dao.get(key)?.let { remember(name, it) } ?: ArtistFamily.byName(name)
    }

    private fun isStale(row: ArtistFamilyEntity): Boolean =
        now() - row.fetchedAt > if (row.found) FOUND_TTL_MS else NOT_FOUND_TTL_MS

    private fun remember(name: String, row: ArtistFamilyEntity): ArtistFamily {
        val members = runCatching { json.decodeFromString(KEYS, row.membersJson) }.getOrDefault(emptyList())
        val family = ArtistFamily(row.artistKey, (members + ArtistKey.creditKeys(name)).toSet(), row.found)
        memory[row.artistKey] = family
        return family
    }

    /**
     * The row for [name]: found or not found. Null only when MusicBrainz failed to answer, which must not be
     * stored as "not found".
     */
    private suspend fun lookUp(name: String): ArtistFamilyEntity? {
        val key = ArtistKey.of(name)
        val search = musicBrainz.searchArtists(name) ?: return null
        val mbid = pickArtist(search, key)
            ?: return ArtistFamilyEntity(key, json.encodeToString(KEYS, listOf(key)), found = false, fetchedAt = now())
        val seed = musicBrainz.artistRels(mbid) ?: return null
        val names = linkedSetOf(name)
        seed["name"]?.jsonPrimitive?.content?.let { names += it }
        val related = relatedArtists(seed)
        val people = buildList {
            if (seed["type"]?.jsonPrimitive?.content == PERSON) add(mbid)
            related.filter { it.type == PERSON }.forEach { add(it.id) }
        }.distinct().take(MAX_PEOPLE)
        related.forEach { names += it.name }
        for (person in people) {
            if (person == mbid) continue // the seed's own relations are already in
            val rels = musicBrainz.artistRels(person) ?: continue // one member missing is not a failed lookup
            relatedArtists(rels).forEach { names += it.name }
        }
        val keys = names.flatMap { ArtistKey.creditKeys(it) }.distinct()
        return ArtistFamilyEntity(key, json.encodeToString(KEYS, keys), found = true, fetchedAt = now())
    }

    private data class Related(val id: String, val name: String, val type: String?)

    private fun relatedArtists(artist: JsonObject): List<Related> =
        artist["relations"]?.jsonArray.orEmpty().mapNotNull { el ->
            val rel = el.jsonObject
            if (rel["type"]?.jsonPrimitive?.content !in FAMILY_RELATIONS) return@mapNotNull null
            val other = rel["artist"]?.jsonObject ?: return@mapNotNull null
            val id = other["id"]?.jsonPrimitive?.content ?: return@mapNotNull null
            val n = other["name"]?.jsonPrimitive?.content ?: return@mapNotNull null
            Related(id, n, other["type"]?.jsonPrimitive?.content)
        }

    companion object {
        const val FOUND_TTL_MS = 90L * 24 * 60 * 60 * 1000
        const val NOT_FOUND_TTL_MS = 30L * 24 * 60 * 60 * 1000

        /** A band's members to follow to their other projects; a band's whole history isn't needed. */
        const val MAX_PEOPLE = 12

        private const val PERSON = "Person"
        private val KEYS = ListSerializer(String.serializer())

        /**
         * MusicBrainz relation types that make two artists one family. Left out on purpose: "supporting
         * musician", "vocal supporting musician" and "tribute", which link session players and cover bands, not
         * the same people making music under another name.
         */
        val FAMILY_RELATIONS = setOf("member of band", "is person", "collaboration", "subgroup", "artist rename")

        /**
         * The MBID for [key] in a search answer: an exact name match scored 90 or more, else a confident (95+)
         * person or group. Null when neither, which is "not on MusicBrainz", not a failure.
         */
        internal fun pickArtist(search: JsonObject, key: String): String? {
            val artists = search["artists"]?.jsonArray.orEmpty().map { it.jsonObject }
            fun score(a: JsonObject) = runCatching { a["score"]?.jsonPrimitive?.int }.getOrNull() ?: 0
            fun named(a: JsonObject) = a["name"]?.jsonPrimitive?.content.orEmpty()
            artists.firstOrNull { score(it) >= 90 && ArtistKey.of(named(it)) == key }?.let {
                return it["id"]?.jsonPrimitive?.content
            }
            val top = artists.firstOrNull() ?: return null
            val type = top["type"]?.jsonPrimitive?.content
            return if (score(top) >= 95 && type in setOf(PERSON, "Group")) top["id"]?.jsonPrimitive?.content else null
        }
    }
}
