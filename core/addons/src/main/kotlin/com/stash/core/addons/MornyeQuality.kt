package com.stash.core.addons

import com.stash.addons.contract.StreamRequest
import com.stash.addons.contract.Tier
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/**
 * An extension's quality options (`qualityOptions` of its manifest: `{id, label, kind, description}`), read as the tiers
 * Stash asks for ([Tier]), so a play asks for the option that fits what it needs (Mornye plan §4.2).
 *
 * An option is read by its words (id, label, kind): lossless, FLAC, ALAC, CD and hi-res are lossless, with hi-res or 24-bit
 * `hires`; a lossy option is `high` at 256 kbps or more (or when it says high, best, max, and no rate), else `low`. Spatial
 * ones (Atmos, Dolby) are left out: Stash plays stereo.
 */
internal object MornyeQuality {
    private val digits = Regex("[0-9]+")
    private val number = Regex("[0-9]+(?:[.][0-9]+)?")
    private val separators = Regex("[^a-z0-9]+")

    private fun wordsOf(o: JsonObject): String {
        fun text(name: String) = (o[name] as? JsonPrimitive)?.contentOrNull.orEmpty()
        return "${text("id")} ${text("label")} ${text("kind")}".lowercase()
    }

    /** One option's tier, or null for one that is not a stereo quality (or is not an option at all). */
    fun tierOf(option: JsonElement): Tier? {
        val o = option as? JsonObject ?: return null
        val words = wordsOf(o)
        if (listOf("atmos", "spatial", "dolby", "eac3").any { it in words }) return null
        val tokens = words.split(separators).filter { it.isNotEmpty() }
        val hiRes = "hires" in tokens || ("hi" in tokens && "res" in tokens)
        val kind = (o["kind"] as? JsonPrimitive)?.contentOrNull.orEmpty()
        val lossless = kind.equals("lossless", ignoreCase = true) || "lossless" in words || "flac" in words || "alac" in words ||
            hiRes || "cd" in tokens
        if (lossless) return if (hiRes || "24" in tokens) Tier.HIRES else Tier.LOSSLESS
        // A number is a bitrate only where the words say they speak of one ("AAC_320", "128 kbps"), not "27" or "24-bit".
        val speaksOfRate = listOf("kbps", "kbit", "aac", "mp3", "opus", "ogg", "vorbis", "bitrate").any { it in words }
        val rate = if (speaksOfRate) digits.findAll(words).map { it.value }.firstOrNull { it.length in 2..3 }?.toIntOrNull() else null
        return when {
            rate != null && rate >= 12 -> if (rate >= 256) Tier.HIGH else Tier.LOW
            listOf("low", "saver", "small", "lowest").any { it in words } -> Tier.LOW
            else -> Tier.HIGH
        }
    }

    /**
     * How good an option is WITHIN its tier, to tell two of one tier apart: a lossy option by its bitrate, a lossless one
     * by bit depth, then sample rate (kHz). Higher is better; an option that states neither scores as the plainest one.
     */
    internal fun scoreOf(option: JsonObject): Double {
        val words = wordsOf(option)
        val numbers = number.findAll(words).map { it.value.toDouble() }.toList()
        return when (tierOf(option)) {
            Tier.LOSSLESS, Tier.HIRES -> {
                val depth = numbers.firstOrNull { it == 16.0 || it == 24.0 || it == 32.0 } ?: 16.0
                val khz = numbers.firstOrNull { it in 44.0..400.0 && it != depth }?.let { if (it > 1000) it / 1000 else it } ?: 44.1
                depth * 1000 + khz
            }
            else -> digits.findAll(words).map { it.value }.firstOrNull { it.length in 2..3 }?.toDoubleOrNull() ?: 0.0
        }
    }

    /** Whether the option says it is ALAC (an MP4 file), by its words. */
    internal fun isAlac(option: JsonObject): Boolean = "alac" in wordsOf(option)

    private fun options(qualityOptions: JsonElement): List<JsonObject> =
        (qualityOptions as? JsonArray).orEmpty().filterIsInstance<JsonObject>()

    /** The tiers an extension's options come in, lowest first; a lone `high` when it names none (a lossy extension). */
    fun tiersOf(qualityOptions: JsonElement): List<Tier> =
        options(qualityOptions).mapNotNull(::tierOf).distinct().sorted().ifEmpty { listOf(Tier.HIGH) }

    /**
     * The option to ask for to answer [request]: the highest tier within its range, and within that tier the best option
     * ([scoreOf]: the highest bitrate, or bit depth and rate), by its id; the list's order breaks only a true tie. Null
     * when the extension names no option we can read (it then picks its own) or none fits (the caller refuses first).
     * [forKeeping]: the song is downloaded for the library, so a FLAC option goes before an ALAC one.
     */
    fun pick(qualityOptions: JsonElement, request: StreamRequest, forKeeping: Boolean = false): String? {
        val within = options(qualityOptions)
            .mapNotNull { o -> tierOf(o)?.takeIf { it in request.minTier..request.tier }?.let { it to o } }
            // A song kept is a FLAC (the library names the file by it): a FLAC option is taken as it comes, and ALAC (made into
            // a FLAC with nothing lost, once it is here) only from an extension that has no other lossless one (Apple Music).
            .let { all -> if (forKeeping) all.filterNot { (_, o) -> isAlac(o) }.ifEmpty { all } else all }
        val best = within.maxWithOrNull(compareBy<Pair<Tier, JsonObject>>({ it.first.ordinal }, { scoreOf(it.second) })) ?: return null
        return (best.second["id"] as? JsonPrimitive)?.contentOrNull
    }
}
