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
 * Stash asks for ([Tier]), so a play asks for the option that fits what it needs (Mornye plan §4.2) and an extension with
 * no option in the range is refused before anything is downloaded.
 *
 * An option is read by its words (id, label, kind): lossless and FLAC are `lossless`, with hi-res or 24-bit `hires`; a
 * lossy option is `high` at 256 kbps or more (or when it says high, best, max, and no rate), else `low`. Spatial ones
 * (Atmos, Dolby) are left out: Stash plays stereo.
 */
internal object MornyeQuality {
    private val digits = Regex("[0-9]+")

    /** One option's tier, or null for one that is not a stereo quality (or is not an option at all). */
    fun tierOf(option: JsonElement): Tier? {
        val o = option as? JsonObject ?: return null
        fun text(name: String) = (o[name] as? JsonPrimitive)?.contentOrNull.orEmpty()
        val words = "${text("id")} ${text("label")} ${text("kind")}".lowercase()
        if (listOf("atmos", "spatial", "dolby", "eac3").any { it in words }) return null
        val lossless = text("kind").equals("lossless", ignoreCase = true) || "lossless" in words || "flac" in words || "alac" in words
        if (lossless) {
            val hires = listOf("hi_res", "hi-res", "hires", "hi res", "24").any { it in words }
            return if (hires) Tier.HIRES else Tier.LOSSLESS
        }
        // A number is a bitrate only where the words say they speak of one ("AAC_320", "128 kbps"), not "27" or "24-bit".
        val speaksOfRate = listOf("kbps", "kbit", "aac", "mp3", "opus", "ogg", "vorbis", "bitrate").any { it in words }
        val rate = if (speaksOfRate) digits.findAll(words).map { it.value }.firstOrNull { it.length in 2..3 }?.toIntOrNull() else null
        return when {
            rate != null && rate >= 12 -> if (rate >= 256) Tier.HIGH else Tier.LOW
            listOf("low", "saver", "small", "lowest").any { it in words } -> Tier.LOW
            else -> Tier.HIGH
        }
    }

    private fun options(qualityOptions: JsonElement): List<JsonObject> =
        (qualityOptions as? JsonArray).orEmpty().filterIsInstance<JsonObject>()

    /** The tiers an extension's options come in, lowest first; a lone `high` when it names none (a lossy extension). */
    fun tiersOf(qualityOptions: JsonElement): List<Tier> =
        options(qualityOptions).mapNotNull(::tierOf).distinct().sorted().ifEmpty { listOf(Tier.HIGH) }

    /**
     * The option to ask for to answer [request]: the highest option whose tier is within its range, by its id; null when
     * the extension names no option we can read (it then picks its own) or none fits (the caller refuses first).
     */
    fun pick(qualityOptions: JsonElement, request: StreamRequest): String? {
        val within = options(qualityOptions)
            .mapNotNull { o -> tierOf(o)?.takeIf { it in request.minTier..request.tier }?.let { it to o } }
        val best = within.maxByOrNull { it.first.ordinal } ?: return null
        return (best.second["id"] as? JsonPrimitive)?.contentOrNull
    }

    /** Whether the options can answer [request] at all (or there are none to judge by). */
    fun answers(qualityOptions: JsonElement, request: StreamRequest): Boolean =
        options(qualityOptions).mapNotNull(::tierOf).let { tiers -> tiers.isEmpty() || tiers.any { it in request.minTier..request.tier } }
}
