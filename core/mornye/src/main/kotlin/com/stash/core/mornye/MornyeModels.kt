package com.stash.core.mornye

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.longOrNull

/** What a person must do before an extension can be used. [kind]: `verification`, `login`, `settings` or `none`. */
data class MornyeAccess(
    val kind: String,
    val verified: Boolean,
    /** The labels of required settings left empty. */
    val missing: List<String>,
    val ready: Boolean,
    /** It was verified, and that has run out by itself: its page has to be passed again. */
    val ranOut: Boolean = false,
)

/** An installed extension. [settings], [qualityOptions] and [globalActions] are the manifest's, for the settings form. */
data class MornyeExtension(
    val key: String,
    val name: String,
    val displayName: String,
    val version: String,
    val description: String,
    val enabled: Boolean,
    /** It can be searched and played. */
    val playable: Boolean,
    val methods: List<String>,
    /** The repository it came from; null for one installed from a file. */
    val repository: String?,
    val installedAt: Long,
    val settings: JsonElement,
    val qualityOptions: JsonElement,
    val globalActions: JsonElement,
    val access: MornyeAccess,
)

/** A song an extension found. */
data class MornyeSong(
    val id: String,
    val name: String,
    val artists: String,
    val album: String?,
    val durationMs: Long?,
    val isrc: String?,
    val trackNumber: Int?,
    val discNumber: Int?,
    val year: String?,
    val quality: String?,
    val codec: String?,
    val bitDepth: Int?,
    val sampleRate: Int?,
    val artwork: String?,
    val atmos: Boolean,
)

/** A package a repository lists. */
data class MornyeCatalogueEntry(
    val repository: String,
    val id: String,
    val version: String,
    val displayName: String,
    val description: String,
    val compatible: Boolean,
    /** The version installed, when it is. */
    val installed: String?,
    /** A newer version than the one installed. */
    val update: Boolean,
)

/** A repository of packages. */
data class MornyeRepository(
    val id: String,
    val url: String,
    val name: String?,
    val official: Boolean,
    val refreshedAt: Long?,
    /** Why it could not be read the last time. */
    val error: String?,
    val count: Int,
)

/** Everything the settings screens show, read from the engine without the network. */
data class MornyeState(
    val installed: List<MornyeExtension>,
    val catalogue: List<MornyeCatalogueEntry>,
    val repositories: List<MornyeRepository>,
)

/**
 * A song being downloaded. [playable]: bytes can be read now (it is coming in, or whole); [done]: the file is whole.
 * [failure] is set when it ended in trouble. [file] is where the finished file is (a path in the engine's work folder).
 */
data class MornyeDownload(
    val token: String,
    val key: String,
    val id: String,
    val stage: String?,
    val percent: Double?,
    val message: String?,
    val playable: Boolean,
    val finished: Boolean,
    val done: Boolean,
    val written: Long,
    val total: Long?,
    val codec: String?,
    val contentType: String?,
    val container: String?,
    val sampleRate: Int?,
    val bitDepth: Int?,
    val durationMs: Long?,
    val bitrate: Long?,
    val file: String?,
    /** The quality option the song was downloaded at. */
    val quality: String?,
    val failure: MornyeTrouble?,
)

// ---- reading the engine's JSON -------------------------------------------------------------------------------

private fun JsonObject.str(name: String): String? =
    (this[name] as? JsonPrimitive)?.takeIf { it !is JsonNull }?.contentOrNull

private fun JsonObject.long(name: String): Long? =
    (this[name] as? JsonPrimitive)?.takeIf { it !is JsonNull }?.let { it.longOrNull ?: it.doubleOrNull?.toLong() }

private fun JsonObject.int(name: String): Int? = long(name)?.toInt()

/** A field the app cannot do without: an answer that lacks it is not one it can read. */
private fun JsonObject.need(name: String): String =
    str(name)?.takeIf { it.isNotEmpty() }
        ?: throw MornyeException(MornyeTrouble.Failed("Mornye gave an answer the app cannot read"))

private fun JsonObject.bool(name: String): Boolean = (this[name] as? JsonPrimitive)?.booleanOrNull ?: false

private fun JsonObject.list(name: String): List<JsonElement> = (this[name] as? JsonArray) ?: emptyList()

/** Every object in the array [name]. */
internal fun JsonObject.objects(name: String): List<JsonObject> = list(name).mapNotNull { it as? JsonObject }

/** The failure an answer carries, or null when it is not one. */
internal fun JsonObject.toTrouble(): MornyeTrouble? {
    val words = str("failure") ?: return null
    return when (str("trouble")) {
        "unavailable" -> MornyeTrouble.Unavailable(words)
        "rate_limited" -> MornyeTrouble.RateLimited(long("seconds") ?: 0L, words)
        "verify" -> MornyeTrouble.Verify(str("url"), words)
        "missing" -> MornyeTrouble.Missing(words)
        else -> MornyeTrouble.Failed(words)
    }
}

internal fun JsonObject.toAccess() = MornyeAccess(
    kind = str("kind") ?: "none",
    verified = bool("verified"),
    missing = list("missing").mapNotNull { (it as? JsonPrimitive)?.contentOrNull },
    ready = bool("ready"),
    ranOut = bool("ran_out"),
)

internal fun JsonObject.toExtension() = MornyeExtension(
    key = need("key"),
    name = str("name").orEmpty(),
    displayName = str("display_name").orEmpty(),
    version = str("version").orEmpty(),
    description = str("description").orEmpty(),
    enabled = bool("enabled"),
    playable = bool("playable"),
    methods = list("methods").mapNotNull { (it as? JsonPrimitive)?.contentOrNull },
    repository = str("repository"),
    installedAt = long("installed_at") ?: 0L,
    settings = this["settings"] ?: JsonNull,
    qualityOptions = this["quality_options"] ?: JsonNull,
    globalActions = this["global_actions"] ?: JsonNull,
    access = (this["access"] as? JsonObject)?.toAccess() ?: MornyeAccess("none", false, emptyList(), false),
)

internal fun JsonObject.toSong() = MornyeSong(
    id = need("id"),
    name = str("name").orEmpty(),
    artists = str("artists").orEmpty(),
    album = str("album"),
    durationMs = long("duration_ms"),
    isrc = str("isrc"),
    trackNumber = int("track_number"),
    discNumber = int("disc_number"),
    year = str("year"),
    quality = str("quality"),
    codec = str("codec"),
    bitDepth = int("bit_depth"),
    sampleRate = int("sample_rate"),
    artwork = str("artwork"),
    atmos = bool("atmos"),
)

internal fun JsonObject.toCatalogueEntry() = MornyeCatalogueEntry(
    repository = need("repository"),
    id = need("id"),
    version = str("version").orEmpty(),
    displayName = str("display_name").orEmpty(),
    description = str("description").orEmpty(),
    compatible = bool("compatible"),
    installed = str("installed"),
    update = bool("update"),
)

internal fun JsonObject.toRepository() = MornyeRepository(
    id = need("id"),
    url = str("url").orEmpty(),
    name = str("name"),
    official = bool("official"),
    refreshedAt = long("refreshed_at"),
    error = str("error"),
    count = int("count") ?: 0,
)

internal fun JsonObject.toDownload() = MornyeDownload(
    token = need("token"),
    key = str("key").orEmpty(),
    id = str("id").orEmpty(),
    stage = str("stage"),
    percent = (this["percent"] as? JsonPrimitive)?.takeIf { it !is JsonNull }?.doubleOrNull,
    message = str("message"),
    playable = bool("playable"),
    finished = bool("finished"),
    done = bool("done"),
    written = long("written") ?: 0L,
    total = long("total"),
    codec = str("codec"),
    contentType = str("content_type"),
    container = str("container"),
    sampleRate = int("sample_rate"),
    bitDepth = int("bit_depth"),
    durationMs = long("duration_ms"),
    bitrate = long("bitrate"),
    file = str("file"),
    quality = str("quality"),
    failure = toTrouble(),
)
