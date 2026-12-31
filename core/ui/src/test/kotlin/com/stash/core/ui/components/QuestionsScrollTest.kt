package com.stash.core.ui.components

import com.google.common.truth.Truth.assertThat
import java.io.File
import org.junit.Test

/**
 * Every question with a red button (it deletes, removes or ends something) is a [StashAlertDialog]. Material's own cuts a
 * text that is taller than the phone, so at the largest text size people couldn't read what the button does.
 */
class QuestionsScrollTest {
    private val root = generateSequence(File("").absoluteFile) { it.parentFile }.first { File(it, "settings.gradle.kts").exists() }

    /** Material's dialog, called: not [StashAlertDialog], an import, or a word in a comment. */
    private val plain = Regex("""(?<![A-Za-z])AlertDialog\(""")

    /** The call's own arguments, from its opening bracket at [open] to the one that closes it. */
    private fun String.call(open: Int): String {
        var depth = 0
        for (i in open until length) {
            if (this[i] == '(') depth++
            if (this[i] == ')' && --depth == 0) return substring(open, i + 1)
        }
        return substring(open)
    }

    private fun isRed(call: String): Boolean = "colorScheme.error" in call.substringAfter("confirmButton", missingDelimiterValue = "")

    @Test fun `no question with a red button is Material's own dialog`() {
        val offenders = root.walkTopDown()
            .onEnter { it.name != "build" && it.name != ".gradle" && it.name != ".worktrees" && it.name != "node_modules" }
            .filter { it.extension == "kt" && it.path.replace('\\', '/').contains("/src/main/") && it.name != "StashAlertDialog.kt" }
            .flatMap { file ->
                val text = file.readLines().filterNot { it.trimStart().startsWith("//") || it.trimStart().startsWith("*") }.joinToString("\n")
                plain.findAll(text).filter { isRed(text.call(it.range.last)) }.map { file.relativeTo(root).path }
            }
            .toList()
        assertThat(offenders).isEmpty()
    }

    @Test fun `a red button is seen, another isn't`() {
        val red = """AlertDialog(title = { Text("Delete it?") }, confirmButton = { Text("Delete", color = MaterialTheme.colorScheme.error) })"""
        val plainOne = """AlertDialog(text = { Text("No space", color = MaterialTheme.colorScheme.error) }, confirmButton = { Text("OK") }) // colorScheme.error"""
        assertThat(isRed(red.call(red.indexOf('(')))).isTrue()
        assertThat(isRed(plainOne.call(plainOne.indexOf('(')))).isFalse()
    }
}
