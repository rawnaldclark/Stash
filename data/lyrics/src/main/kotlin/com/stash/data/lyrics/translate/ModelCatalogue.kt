package com.stash.data.lyrics.translate

import java.util.Locale

/** One of the files a translation model is made of. [bytes] is its size on the phone, [downloadBytes] what fetching it costs. */
internal data class ModelFile(val name: String, val downloadBytes: Long, val bytes: Long, val sha256: String, val url: String)

/** One direction Mozilla has a model for, as "es-en". English is always one of the two. */
internal data class TranslationModel(val pair: String, val files: List<ModelFile>) {
    val downloadBytes: Long get() = files.sumOf { it.downloadBytes }
    val bytes: Long get() = files.sumOf { it.bytes }
}

/**
 * The models Stash knows (assets/translate/models.txt, made by tools/lyrics-translation/models.py): Mozilla's released
 * ones, with where each file is, its size and its hash. Nothing is asked of a server to know what there is.
 */
internal class ModelCatalogue(table: String) {
    private val models: Map<String, TranslationModel>

    init {
        val rows = table.lineSequence().filter { it.isNotBlank() && !it.startsWith("#") }.toList()
        val base = rows.first()
        models = rows.drop(1).map { it.split('\t') }.groupBy({ it[0] }) { cells ->
            val (_, name, packed, bytes, sha256) = cells
            ModelFile(name, packed.toLong(), bytes.toLong(), sha256, base + cells[5])
        }.mapValues { (pair, files) -> TranslationModel(pair, files) }
    }

    /** The languages lyrics can be translated into. "no" and "nb" are one language here, under "nb". */
    val targets: List<String> = (models.keys.filter { it.startsWith("en-") }.map { it.removePrefix("en-") } + ENGLISH - "no").sorted()

    /** The languages lyrics can be translated from. */
    val sources: List<String> = (models.keys.filter { it.endsWith("-en") }.map { it.removeSuffix("-en") } + ENGLISH - "no").sorted()

    fun model(pair: String): TranslationModel? = models[pair]

    /** The models from one language to another, in order: one where English is either of them, else two, by way of English. */
    fun route(from: String, to: String): List<TranslationModel>? {
        // Serbian in its own letters is read by the model for Croatian, Bosnian and Serbian.
        val source = if (from == "sr") SERBO_CROATIAN else from
        val steps = when {
            sameLanguage(from, to) -> return null
            source == ENGLISH -> listOf(models["en-$to"])
            to == ENGLISH -> listOf(models["$source-en"])
            else -> listOf(models["$source-en"], models["en-$to"])
        }
        return steps.filterNotNull().takeIf { it.size == steps.size }
    }
}

internal const val ENGLISH = "en"

/** Croatian, Bosnian, and Serbian in Latin letters: one language to the models that read it. */
internal const val SERBO_CROATIAN = "hbs"

private val SERBO_CROATIANS = setOf(SERBO_CROATIAN, "hr", "bs", "sr")
private val CHINESE = setOf("zh", "zh_hant")

/** Whether lyrics in [from] need no translating for someone who reads [to]. */
internal fun sameLanguage(from: String, to: String): Boolean =
    from == to || (from in SERBO_CROATIANS && to in SERBO_CROATIANS) || (from in CHINESE && to in CHINESE)

/** The language of [locale] as the models name it, or null where there is no model for it. */
internal fun modelLanguage(locale: Locale, targets: Collection<String>): String? = when (val language = locale.language) {
    "zh" -> if (locale.script == "Hant" || (locale.script.isEmpty() && locale.country in setOf("TW", "HK", "MO"))) "zh_hant" else "zh"
    "no", "nn" -> "nb"
    "iw" -> "he"
    "in" -> "id"
    "fil" -> "tl"
    else -> language
}.takeIf { it in targets }

/** What to call a model's language in [locale], as "Spanish" or "Spanisch". */
fun translationLanguageName(code: String, locale: Locale = Locale.getDefault()): String = when (code) {
    SERBO_CROATIAN -> Locale.forLanguageTag("sh")
    "zh" -> Locale.forLanguageTag("zh-Hans")
    "zh_hant" -> Locale.forLanguageTag("zh-Hant")
    "tl" -> Locale.forLanguageTag("fil")
    else -> Locale.forLanguageTag(code)
}.getDisplayName(locale).replaceFirstChar { it.titlecase(locale) }
