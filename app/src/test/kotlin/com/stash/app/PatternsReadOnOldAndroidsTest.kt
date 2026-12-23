package com.stash.app

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * `\p{IsHan}` is Java's way to name a script. Android reads it since Android 10 only: on 8.0, 8.1 and 9 such a pattern can't be
 * compiled, and the one in KuGou's lyrics closed Stash at every start there (0.9.103 to 0.9.128). No test on this computer can
 * see that, because Java reads both spellings, so this one reads the sources. `\p{script=Han}` is read everywhere.
 */
class PatternsReadOnOldAndroidsTest {

    private val javaOnly = Regex("""\\[pP]\{(Is|java)[A-Z]""")

    @Test fun `no pattern names a script or a property in Java's own way`() {
        val root = generateSequence(File("").absoluteFile) { it.parentFile }.first { File(it, "settings.gradle.kts").exists() }
        val sources = listOf("app", "core", "data", "feature").flatMap { top ->
            File(root, top).walkTopDown()
                .onEnter { it.name != "build" && it.name != "test" && it.name != "androidTest" }
                .filter { it.extension == "kt" }
        }
        assertTrue("sources found from $root", sources.size > 500)
        val refused = sources.flatMap { file ->
            file.readLines().withIndex()
                .filter { (_, line) -> javaOnly.containsMatchIn(line) && !line.trimStart().startsWith("*") && !line.trimStart().startsWith("//") }
                .map { (at, _) -> "${file.name}:${at + 1}" }
        }
        assertEquals("""Android 8 and 9 refuse these; write \p{script=Han} instead of \p{IsHan}""", emptyList<String>(), refused)
        // The rule sees the spelling it was written for, in both kinds of string.
        assertTrue(javaOnly.containsMatchIn("[\\\\p{IsHan}\\\\p{IsHangul}]{1,6}") && javaOnly.containsMatchIn("""\p{javaLowerCase}"""))
    }
}
