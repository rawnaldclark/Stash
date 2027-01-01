package com.stash.core.ui.components

import com.google.common.truth.Truth.assertThat
import java.io.File
import org.junit.Test

/**
 * Every bottom sheet in the app is [StashModalBottomSheet]: Material's own, used directly, jumps between two places on a
 * phone where its content is a little shorter than the screen (#1034).
 */
class SheetsAreStashSheetsTest {
    private val root = generateSequence(File("").absoluteFile) { it.parentFile }.first { File(it, "settings.gradle.kts").exists() }

    private fun screens(): Sequence<File> = root.walkTopDown()
        .onEnter { it.name != "build" && it.name != ".gradle" && it.name != ".worktrees" && it.name != "node_modules" }
        .filter { it.extension == "kt" && it.path.replace('\\', '/').contains("/src/main/") && it.name != "SheetBars.kt" }

    @Test fun `no screen uses Material's ModalBottomSheet directly`() {
        val direct = Regex("""(?<![A-Za-z])ModalBottomSheet\(""")
        val offenders = screens()
            .filter { file -> file.useLines { lines -> lines.any { !it.trimStart().startsWith("//") && !it.trimStart().startsWith("*") && direct.containsMatchIn(it) } } }
            .map { it.relativeTo(root).path }
            .toList()
        assertThat(offenders).isEmpty()
    }

    /** A song's menu in any other sheet can open with its last rows under the navigation buttons ([StashMenuSheet]). */
    @Test fun `every song menu is in the sheet that shows all its rows`() {
        val menu = Regex("""(?<!fun )TrackOptionsSheet\(""")
        val sheet = Regex("""Stash[A-Za-z]*Sheet(?=\()""")
        val menus = screens().flatMap { file ->
            val text = file.readLines().filterNot { it.trimStart().startsWith("//") || it.trimStart().startsWith("*") }.joinToString("\n")
            menu.findAll(text).map { found ->
                file.relativeTo(root).path to sheet.findAll(text.substring(0, found.range.first)).lastOrNull()?.value
            }
        }.toList()
        assertThat(menus.size).isAtLeast(10)
        assertThat(menus.filter { it.second != "StashMenuSheet" }).isEmpty()
    }

    /** One scrolling column in another has no height to measure: the sheet would crash as it opens, and only on a TV. */
    @Test fun `a sheet that scrolls by itself doesn't ask for a TV's scrolling too`() {
        val scrolls = Regex("""verticalScroll\(|LazyColumn\(|LazyColumn \{|LazyVerticalGrid\(""")
        val offenders = screens().flatMap { file ->
            val text = file.readText()
            Regex("""tvScrolls = true""").findAll(text)
                .filter { scrolls.containsMatchIn(sheetContent(text, it.range.last)) }
                .map { file.relativeTo(root).path }
        }.toList()
        assertThat(offenders).isEmpty()
    }

    /** The lambda after the call that [from] is an argument of. */
    private fun sheetContent(text: String, from: Int): String {
        var i = from
        var open = 1
        while (open > 0) {
            i++
            if (text[i] == '(') open++ else if (text[i] == ')') open--
        }
        val start = text.indexOf('{', i)
        i = start
        do {
            if (text[i] == '{') open++ else if (text[i] == '}') open--
            i++
        } while (open > 0 && i < text.length)
        return text.substring(start, i)
    }
}
