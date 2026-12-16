package com.stash.feature.settings

import com.google.common.truth.Truth.assertThat
import com.stash.feature.settings.components.SettingsKey
import com.stash.feature.settings.components.revealScrollOffset
import java.io.File
import org.junit.Test

/**
 * A search result must land ON its setting: every entry in the real index names a [SettingsKey], and some page of the
 * app marks a row with that key (`settingsTarget` or a scaffold's `pageKey`). A setting added to search without a row
 * that carries its key fails here.
 */
class SettingsSearchTargetsTest {

    private val index = settingsSearchIndex { id -> "string $id" }

    private fun sources(): List<File> {
        val roots = listOf(File("src/main/kotlin"), File("feature/settings/src/main/kotlin"))
        val root = roots.firstOrNull { it.isDirectory } ?: error("settings sources not found from ${File(".").absolutePath}")
        return root.walkTopDown().filter { it.isFile && it.extension == "kt" }.toList()
    }

    @Test fun `every search entry names the setting it lands on`() {
        val without = index.filter { it.key == null }.map { it.title }
        assertThat(without).isEmpty()
    }

    @Test fun `all songs radio search lands on the song tap toggle in playback`() {
        val result = searchSettings("all songs radio", index) { it.name }.first()
        assertThat(result.key).isEqualTo(SettingsKey.SONG_TAP_RADIO)
        assertThat(result.page).isEqualTo(SettingsPage.PLAYBACK)
    }

    @Test fun `no two entries share a key`() {
        val keys = index.mapNotNull { it.key }
        assertThat(keys.groupBy { it }.filterValues { it.size > 1 }.keys).isEmpty()
    }

    @Test fun `some page marks a row with every key the index names`() {
        val text = sources().filterNot { it.name == "SettingsFocus.kt" }.joinToString("\n") { it.readText() }
        val unmarked = index.mapNotNull { it.key }.filter { key ->
            val marked = Regex("""(settingsTarget\(\s*|pageKey\s*=\s*)SettingsKey\.${key.name}\b""")
            !marked.containsMatchIn(text)
        }
        assertThat(unmarked).isEmpty()
    }

    @Test fun `every key is something search can find`() {
        assertThat(index.mapNotNull { it.key }.toSet()).containsExactlyElementsIn(SettingsKey.entries)
    }

    @Test fun `a row is brought a quarter of the way down the viewport and never past either end`() {
        // 1000 px viewport: a row 700 px below the top, with nothing scrolled, goes to 250 px from the top.
        assertThat(revealScrollOffset(current = 0, rowTop = 700f, viewportHeight = 1000f, max = 5000)).isEqualTo(450)
        // Scrolled already, the row's top is measured in the viewport as it is now.
        assertThat(revealScrollOffset(current = 300, rowTop = 100f, viewportHeight = 1000f, max = 5000)).isEqualTo(150)
        // Near the top or the end of the page there is nowhere further to scroll.
        assertThat(revealScrollOffset(current = 0, rowTop = 50f, viewportHeight = 1000f, max = 5000)).isEqualTo(0)
        assertThat(revealScrollOffset(current = 4900, rowTop = 900f, viewportHeight = 1000f, max = 5000)).isEqualTo(5000)
    }
}
