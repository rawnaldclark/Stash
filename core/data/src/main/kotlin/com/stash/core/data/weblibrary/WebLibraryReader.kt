package com.stash.core.data.weblibrary

import com.stash.core.data.weblink.handoff.HandoffWire
import com.stash.core.data.weblink.handoff.WireSong
import com.stash.core.data.weblink.merge.LikeOrigins
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.decodeFromStream
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.longOrNull
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream

/** Why a file or a send can't be imported, in the words the screen shows. */
class WebLibraryReadException(message: String) : Exception(message)

/**
 * A like from the file: the song (identity worked out again here, never taken from the file) and when it was liked. [likedOn]:
 * where the file says it is liked (`liked_on`, read as sync-v1 §7.1 rule 2 reads `likedOn`); null when the file doesn't say.
 */
data class ImportedLike(val song: WireSong, val likedAt: Long, val likedOn: List<String>? = null)

/** A playlist from the file, its songs in order. [follow] marks a shared mix someone else owns. */
data class ImportedPlaylist(
    val id: String,
    val name: String,
    val items: List<WireSong>,
    val createdAt: Long,
    val updatedAt: Long,
    val follow: WebLibraryFile.Follow? = null,
)

data class ImportedPlay(val song: WireSong, val playedAt: Long)

/** What a `stash-web-library` v1 file holds, cleaned. */
data class WebLibraryContent(
    val likes: List<ImportedLike>,
    val playlists: List<ImportedPlaylist>,
    val history: List<ImportedPlay>,
    /** Who wrote it ("Stash for Android 0.9.112"), informational. */
    val generator: String? = null,
)

/**
 * Reads a `stash-web-library` v1 file (stash-player `docs/library-file-v1.md`) the way the web's `readBackup` does: the file is
 * untrusted input, so every value is rebuilt from the known fields and limits and the rest is dropped. Songs go through the
 * sync wire's song reader ([HandoffWire.readSong]: cleaned text, title and artist required, ISRC, https covers, at most 16
 * refs). `settings` and `appearance` are never read: importing never applies settings.
 */
object WebLibraryReader {
    const val MAX_BYTES = 64 * 1024 * 1024
    const val MAX_LIKES = 50_000
    const val MAX_PLAYLISTS = 2_000
    const val MAX_PLAYLIST_ITEMS = 10_000
    const val MAX_NAME = 100
    const val MAX_SHARED_BY = 40

    const val NOT_A_BACKUP = "That file isn't a Stash backup."
    const val TOO_BIG = "That file is too big to be a Stash backup."
    const val NEWER = "That backup comes from a newer Stash. Update Stash and try again."

    /**
     * How much JSON structure a document may have before it is parsed into a tree (review B1): a parsed value costs tens of bytes
     * of heap, so 16 MiB of `[],` would need gigabytes. A real library has about 5 containers and 10 values per song.
     */
    data class Shape(val maxDepth: Int, val maxContainers: Int, val maxValues: Int)

    /** A file the listener picked (up to 64 MiB): about 200,000 songs. */
    val FILE_SHAPE = Shape(maxDepth = 32, maxContainers = 1_000_000, maxValues = 2_500_000)

    /** A send (inflated at most 16 MiB, sync-v1 §5.5: at most 1,000,000 arrays and objects): about 60,000 songs. */
    val SEND_SHAPE = Shape(maxDepth = 32, maxContainers = 1_000_000, maxValues = 3_000_000)

    /**
     * Counts [text]'s containers (`{`, `[`), values (roughly: commas and containers) and nesting outside strings, refusing it
     * as [TOO_BIG] past [shape]. One pass over the characters, no allocation.
     *
     * The root's [IGNORED] sections (`listens`, a phone's whole history for the web's Your record) are not counted: this
     * reader never parses them (see [read]), so a decade of plays there costs nothing here. Their nesting is still checked.
     */
    fun checkShape(text: String, shape: Shape) = scanShape(text.length, shape) { text[it] }

    /**
     * [checkShape] over UTF-8 [bytes] (the first [length]), without decoding them: every character the scan looks at is ASCII,
     * and a multi-byte UTF-8 sequence is made only of bytes from 0x80 up, so none of it is ever taken for one.
     */
    fun checkShape(bytes: ByteArray, length: Int, shape: Shape) = scanShape(length, shape) { (bytes[it].toInt() and 0xff).toChar() }

    /** The one pass behind both [checkShape]s, over [length] characters that [at] reads. Inline, so no call per character. */
    private inline fun scanShape(length: Int, shape: Shape, at: (Int) -> Char) {
        var depth = 0
        var containers = 0
        var values = 0
        var inString = false
        var escaped = false
        // The root's keys: the last string read at depth 1 (its first few characters only), and the key before a ':'.
        val rootString = StringBuilder(MAX_KEY_SCAN)
        var capturing = false
        var rootKey: String? = null
        // Inside an ignored section: the depth that ends it, else -1.
        var skipTo = -1
        for (i in 0 until length) {
            val ch = at(i)
            if (inString) {
                when {
                    escaped -> {
                        escaped = false
                        if (capturing && rootString.length < MAX_KEY_SCAN) rootString.append(ch)
                    }
                    ch == '\\' -> escaped = true
                    ch == '"' -> {
                        inString = false
                        capturing = false
                    }
                    capturing && rootString.length < MAX_KEY_SCAN -> rootString.append(ch)
                }
                continue
            }
            when (ch) {
                '"' -> {
                    inString = true
                    if (depth == 1 && skipTo < 0) {
                        capturing = true
                        rootString.setLength(0)
                    }
                }
                ':' -> if (depth == 1) rootKey = rootString.toString()
                '{', '[' -> {
                    if (depth == 1 && skipTo < 0 && rootKey in IGNORED) skipTo = 1
                    depth++
                    if (depth > shape.maxDepth) throw WebLibraryReadException(TOO_BIG)
                    if (skipTo < 0) {
                        containers++
                        values++
                        if (containers > shape.maxContainers) throw WebLibraryReadException(TOO_BIG)
                    }
                }
                '}', ']' -> {
                    depth--
                    if (depth == skipTo) skipTo = -1
                }
                ',' -> {
                    if (depth == 1) rootKey = null
                    if (skipTo < 0 && ++values > shape.maxValues) throw WebLibraryReadException(TOO_BIG)
                }
            }
        }
    }

    /** Root sections this reader never reads, so never counts or parses: `listens` (library-file v1, "Listens"). */
    private val IGNORED = setOf("listens")

    /** Enough of a root key to tell it from those in [IGNORED]. */
    private const val MAX_KEY_SCAN = 16

    /**
     * The root's fields this reader uses, as raw JSON. Decoding into this, rather than parsing the whole document into a tree,
     * lets the parser skip every other field (`listens` above all) without building it: a big history costs no heap here.
     */
    @Serializable
    private class Root(
        val kind: JsonElement? = null,
        val v: JsonElement? = null,
        val generator: JsonElement? = null,
        val likes: JsonElement? = null,
        val playlists: JsonElement? = null,
        val history: JsonElement? = null,
    ) {
        fun toJsonObject() = JsonObject(
            buildMap {
                kind?.let { put("kind", it) }
                v?.let { put("v", it) }
                generator?.let { put("generator", it) }
                likes?.let { put("likes", it) }
                playlists?.let { put("playlists", it) }
                history?.let { put("history", it) }
            },
        )
    }

    private val PLAYLIST_ID = Regex("^[A-Za-z0-9_-]{1,64}$")
    private val SHARE_ID = Regex("^[A-Za-z0-9]{8}$")
    private val json = Json { ignoreUnknownKeys = true }

    /**
     * Reads [input] (closed by the caller), refusing more than [MAX_BYTES]. The file is held once, as its bytes: the shape is
     * checked on them and they are parsed as a stream, never copied into one (twice as big) string.
     */
    @OptIn(ExperimentalSerializationApi::class)
    fun read(input: InputStream, now: Long, shape: Shape = FILE_SHAPE): WebLibraryContent {
        val out = Bytes()
        val buf = ByteArray(64 * 1024)
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            if (out.size() + n > MAX_BYTES) throw WebLibraryReadException(TOO_BIG)
            out.write(buf, 0, n)
        }
        checkShape(out.buffer, out.size(), shape)
        val root = parse { json.decodeFromStream(Root.serializer(), out.inputStream()) }
        return contentOf(root, now)
    }

    fun read(text: String, now: Long, shape: Shape = FILE_SHAPE): WebLibraryContent {
        if (text.length > MAX_BYTES) throw WebLibraryReadException(TOO_BIG)
        checkShape(text, shape)
        return contentOf(parse { json.decodeFromString(Root.serializer(), text) }, now)
    }

    /** A [ByteArrayOutputStream] whose bytes are read where they are, not copied out. */
    private class Bytes : ByteArrayOutputStream(64 * 1024) {
        val buffer: ByteArray get() = buf
        fun inputStream() = ByteArrayInputStream(buf, 0, count)
    }

    /** The root, or [NOT_A_BACKUP] when it isn't JSON or isn't an object (a SerializationException is an IllegalArgumentException). */
    private inline fun parse(decode: () -> Root): JsonObject = try {
        decode().toJsonObject()
    } catch (e: IllegalArgumentException) {
        throw WebLibraryReadException(NOT_A_BACKUP)
    }

    private fun contentOf(root: JsonObject, now: Long): WebLibraryContent {
        if (root.str("kind") != WebLibraryFile.KIND) throw WebLibraryReadException(NOT_A_BACKUP)
        val v = root.integer("v")
        if (v != WebLibraryFile.VERSION.toLong()) throw WebLibraryReadException(if (v != null && v > WebLibraryFile.VERSION) NEWER else NOT_A_BACKUP)

        val likes = (root["likes"] as? JsonArray).orEmpty().take(MAX_LIKES).mapNotNull { l ->
            val o = l as? JsonObject ?: return@mapNotNull null
            val song = HandoffWire.readSong(o["item"]) ?: return@mapNotNull null
            ImportedLike(song, o.time("likedAt") ?: song.addedAt ?: now, LikeOrigins.read(o["liked_on"]))
        }

        val seen = HashSet<String>()
        val playlists = (root["playlists"] as? JsonArray).orEmpty().take(MAX_PLAYLISTS).mapNotNull { p ->
            readPlaylist(p, now)?.takeIf { seen.add(it.id) }
        }

        val history = (root["history"] as? JsonArray).orEmpty().mapNotNull { h ->
            val o = h as? JsonObject ?: return@mapNotNull null
            val song = HandoffWire.readSong(o["item"]) ?: return@mapNotNull null
            val at = o.time("playedAt") ?: return@mapNotNull null
            ImportedPlay(song, at)
        }.sortedByDescending { it.playedAt }.take(WebLibraryFile.MAX_PLAYS)

        return WebLibraryContent(likes, playlists, history, root.str("generator")?.let { HandoffWire.cleanText(it, 200) })
    }

    private fun readPlaylist(e: JsonElement, now: Long): ImportedPlaylist? {
        val o = e as? JsonObject ?: return null
        val id = o.str("id")?.takeIf(PLAYLIST_ID::matches) ?: return null
        val items = o["items"] as? JsonArray ?: return null
        val name = o.str("name")?.let { HandoffWire.cleanText(it, MAX_NAME) }?.takeIf { it.isNotEmpty() } ?: return null
        val created = o.time("createdAt") ?: now
        return ImportedPlaylist(
            id = id,
            name = name,
            items = items.take(MAX_PLAYLIST_ITEMS).mapNotNull(HandoffWire::readSong),
            createdAt = created,
            updatedAt = o.time("updatedAt") ?: created,
            follow = (o["follow"] as? JsonObject)?.let(::readFollow),
        )
    }

    private fun readFollow(o: JsonObject): WebLibraryFile.Follow? {
        val id = o.str("id")?.takeIf(SHARE_ID::matches) ?: return null
        val version = o.integer("version")?.takeIf { it in 1..Int.MAX_VALUE } ?: return null
        return WebLibraryFile.Follow(
            id = id,
            version = version.toInt(),
            sharedBy = o.str("sharedBy")?.let { HandoffWire.cleanText(it, MAX_SHARED_BY) }?.takeIf { it.isNotEmpty() },
            checkedAt = o.time("checkedAt") ?: 0,
        )
    }

    private fun JsonObject.str(k: String): String? = (this[k] as? JsonPrimitive)?.takeIf { it.isString }?.content

    /** A JSON number with no fraction (never a string), or null. */
    private fun JsonObject.integer(k: String): Long? {
        val p = (this[k] as? JsonPrimitive)?.takeUnless { it.isString } ?: return null
        p.longOrNull?.let { return it }
        val d = p.doubleOrNull ?: return null
        return if (d.isFinite() && d == Math.floor(d) && kotlin.math.abs(d) < 9.0e15) d.toLong() else null
    }

    /** An epoch-ms time as the web reads one: a finite number, > 0, < 1e14, rounded. */
    private fun JsonObject.time(k: String): Long? {
        val d = (this[k] as? JsonPrimitive)?.takeUnless { it.isString }?.doubleOrNull ?: return null
        return if (d.isFinite() && d > 0 && d < 1e14) Math.round(d) else null
    }
}
