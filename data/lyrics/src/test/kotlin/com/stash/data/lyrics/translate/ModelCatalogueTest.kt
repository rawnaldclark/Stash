package com.stash.data.lyrics.translate

import com.google.common.truth.Truth.assertThat
import org.junit.Test
import java.io.File
import java.util.Locale

/** The app's own list of models, and the ways through it. */
class ModelCatalogueTest {
    private val catalogue = ModelCatalogue(File("src/main/assets/translate/models.txt").readText())

    private fun route(from: String, to: String) = catalogue.route(from, to)?.map { it.pair }

    @Test fun `every model has its files, from Mozilla's own store`() {
        val pairs = catalogue.sources.filter { it != "en" }.map { "$it-en" } + catalogue.targets.filter { it != "en" }.map { "en-$it" }
        assertThat(pairs.size).isGreaterThan(100)
        for (pair in pairs) {
            val names = catalogue.model(pair)!!.files.map { it.name }.toSet()
            assertThat(names).containsAtLeast("model", "lexicalShortlist")
            assertThat("vocab" in names || names.containsAll(listOf("srcVocab", "trgVocab"))).isTrue()
            for (file in catalogue.model(pair)!!.files) {
                assertThat(file.url).startsWith("https://storage.googleapis.com/moz-fx-translations-data")
                assertThat(file.url).endsWith(".gz")
                assertThat(file.sha256).hasLength(64)
                assertThat(file.bytes).isGreaterThan(0)
            }
            assertThat(catalogue.model(pair)!!.downloadBytes).isIn(com.google.common.collect.Range.closed(10_000_000L, 45_000_000L))
        }
    }

    @Test fun `a way goes by English`() {
        assertThat(route("es", "en")).containsExactly("es-en")
        assertThat(route("en", "ja")).containsExactly("en-ja")
        assertThat(route("ko", "pl")).containsExactly("ko-en", "en-pl").inOrder()
        assertThat(route("sr", "en")).containsExactly("hbs-en")
        // Mozilla has English to Azerbaijani and not the other way.
        assertThat(route("az", "en")).isNull()
    }

    @Test fun `what someone reads already needs no way`() {
        assertThat(route("en", "en")).isNull()
        assertThat(sameLanguage("hbs", "hr")).isTrue()
        assertThat(sameLanguage("zh_hant", "zh")).isTrue()
        assertThat(sameLanguage("es", "pt")).isFalse()
    }

    @Test fun `the phone's language is found under the models' name for it`() {
        fun of(tag: String) = modelLanguage(Locale.forLanguageTag(tag), catalogue.targets)
        assertThat(of("en-US")).isEqualTo("en")
        assertThat(of("pt-BR")).isEqualTo("pt")
        assertThat(of("zh-TW")).isEqualTo("zh_hant")
        assertThat(of("zh-CN")).isEqualTo("zh")
        assertThat(of("he-IL")).isEqualTo("he")
        assertThat(of("id-ID")).isEqualTo("id")
        assertThat(of("nn-NO")).isEqualTo("nb")
        assertThat(of("fil-PH")).isEqualTo("tl")
        assertThat(of("sw-KE")).isNull()
    }
}
