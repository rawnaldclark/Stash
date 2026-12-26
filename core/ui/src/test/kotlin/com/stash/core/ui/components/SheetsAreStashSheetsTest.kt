package com.stash.core.ui.components

import com.google.common.truth.Truth.assertThat
import java.io.File
import org.junit.Test

/**
 * Every bottom sheet in the app is [StashModalBottomSheet]: Material's own, used directly, jumps between two places on a
 * phone where its content is a little shorter than the screen (#1034).
 */
class SheetsAreStashSheetsTest {
    @Test fun `no screen uses Material's ModalBottomSheet directly`() {
        val root = generateSequence(File("").absoluteFile) { it.parentFile }.first { File(it, "settings.gradle.kts").exists() }
        val direct = Regex("""(?<![A-Za-z])ModalBottomSheet\(""")
        val offenders = root.walkTopDown()
            .onEnter { it.name != "build" && it.name != ".gradle" && it.name != ".worktrees" && it.name != "node_modules" }
            .filter { it.extension == "kt" && it.path.replace('\\', '/').contains("/src/main/") && it.name != "SheetBars.kt" }
            .filter { file -> file.useLines { lines -> lines.any { !it.trimStart().startsWith("//") && !it.trimStart().startsWith("*") && direct.containsMatchIn(it) } } }
            .map { it.relativeTo(root).path }
            .toList()
        assertThat(offenders).isEmpty()
    }
}
