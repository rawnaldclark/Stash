package com.stash.core.ui.components

import com.google.common.truth.Truth.assertThat
import java.io.File
import org.junit.Test

/**
 * Every Material slider has [tvSliderNavigation]: without it a TV's remote never gets off the slider (up and down change
 * its value), and nothing below it can be reached.
 */
class SlidersLetGoOnTvTest {
    @Test fun `every slider lets a TV's remote move on`() {
        val root = generateSequence(File("").absoluteFile) { it.parentFile }.first { File(it, "settings.gradle.kts").exists() }
        val slider = Regex("""(?<![A-Za-z.])(Range)?Slider\(\s*$""")
        val files = root.walkTopDown()
            .onEnter { it.name != "build" && it.name != ".gradle" && it.name != ".worktrees" && it.name != "node_modules" }
            .filter { it.extension == "kt" && it.path.replace('\\', '/').contains("/src/main/") }
            .map { file -> Triple(file.relativeTo(root).path, file.readLines().count { slider.containsMatchIn(it) }, file.readText().split(".tvSliderNavigation(").size - 1) }
            .filter { (_, sliders, _) -> sliders > 0 }
            .toList()
        assertThat(files).isNotEmpty()
        assertThat(files.filter { (_, sliders, letGo) -> letGo < sliders }).isEmpty()
    }
}
