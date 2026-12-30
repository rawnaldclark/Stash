package com.stash.core.ui

import com.google.common.truth.Truth.assertThat
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Test
import org.w3c.dom.Element

/** A TV says "this TV" where a phone says "this phone": values-television/strings_tv.xml, beside each module's English texts. */
class TvTextsTest {
    private val root = generateSequence(File("").absoluteFile) { it.parentFile }.first { File(it, "settings.gradle.kts").exists() }

    private val folders = root.walkTopDown()
        .onEnter { it.name != "build" && it.name != ".gradle" && it.name != ".worktrees" && it.name != "node_modules" }
        .filter { it.name == "values-television" }
        .toList()

    /** Each text by its name; a plural's by its name and quantity. */
    private fun texts(file: File): Map<String, String> {
        val all = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(file).documentElement
        fun Element.inside(tag: String) = getElementsByTagName(tag).let { list -> (0 until list.length).map { list.item(it) as Element } }
        return all.inside("string").associate { it.getAttribute("name") to it.textContent } +
            all.inside("plurals").flatMap { p -> p.inside("item").map { "${p.getAttribute("name")}/${it.getAttribute("quantity")}" to it.textContent } }
    }

    private fun pairs() = folders.flatMap { folder ->
        val phone = texts(File(folder.parentFile, "values/strings.xml"))
        texts(File(folder, "strings_tv.xml")).map { (name, tv) -> Triple(name, phone[name], tv) }
    }

    private fun placeholders(text: String) = Regex("""%(\d+\$)?[sd]""").findAll(text).map { it.value }.sorted().toList()

    @Test fun `every TV text stands in for a phone's, with the same places to fill in`() {
        assertThat(folders).isNotEmpty()
        val wrong = pairs().filter { (_, phone, tv) -> phone == null || placeholders(phone) != placeholders(tv) }.map { it.first }
        assertThat(wrong).isEmpty()
    }

    @Test fun `no TV text calls the TV a phone`() {
        assertThat(pairs().filter { (_, _, tv) -> Regex("""\b(this|your|my) phone""", RegexOption.IGNORE_CASE).containsMatchIn(tv) }.map { it.first }).isEmpty()
    }
}
