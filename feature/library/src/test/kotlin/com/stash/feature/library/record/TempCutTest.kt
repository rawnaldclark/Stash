package com.stash.feature.library.record

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.dp
import com.stash.core.data.madeforyou.Allowance
import com.stash.core.data.madeforyou.ListeningSummary
import com.stash.core.data.madeforyou.Opening
import com.stash.core.data.madeforyou.Pick
import com.stash.core.data.madeforyou.Version
import com.stash.core.data.mix.MixRecipeForm
import com.stash.feature.library.madeforyou.BotActions
import com.stash.feature.library.madeforyou.BotPage
import com.stash.feature.library.madeforyou.MadeForYouUiState
import com.stash.feature.library.madeforyou.Pacer
import com.stash.feature.library.madeforyou.Stage
import com.stash.feature.library.mixbuilder.GenreTile
import com.stash.feature.library.mixbuilder.LibraryFit
import com.stash.feature.library.mixbuilder.MadeMix
import com.stash.feature.library.mixbuilder.MadeSong
import com.stash.feature.library.mixbuilder.MixBuilderActions
import com.stash.feature.library.mixbuilder.MixBuilderPage
import com.stash.feature.library.mixbuilder.MixBuilderUiState
import com.stash.feature.library.mixbuilder.MixStep
import io.mockk.mockk
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w393dp-h1800dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class TempCutTest {
    @get:Rule val rule = createComposeRule()

    private val none = ListeningSummary.Tile(0, emptyList())
    private val read = ListeningSummary.Read(text = "x", songs = 100, liked = 100, plays = 1_000, since = "June", forgotten = none, onRepeat = none, skipped = none, artistsLately = emptyList())
    private val made = Version("Low Lamps", "", listOf(Pick("Halah", "Mazzy Star", "", isNew = false, trackId = 1), Pick("Lullaby", "Low", "", isNew = true), Pick("Alison", "Slowdive", "", isNew = true)), null)
    private val playlist = MadeForYouUiState(stage = Stage.Result, read = read, allowance = Allowance(3, 5, 0, true), free = true, versions = listOf(made), saved = true)
    private val ask = MadeForYouUiState(stage = Stage.Ask, read = read, allowance = Allowance(3, 5, 0, true), free = true, openings = listOf(Opening("What I play after midnight", null, emptyList()), Opening("Liked songs I've never played", null, emptyList())))
    private val start = MixBuilderUiState(form = MixRecipeForm(discoveryRatio = .5f, genreTags = setOf("dream pop")), tiles = listOf("dream pop" to 186, "trip-hop" to 94, "soul" to 1121, "psychedelic rock" to 0).map { (t, n) -> GenreTile(t, n, emptyList()) }, fit = LibraryFit(186, emptyList()))
    private val songs = listOf("Halah", "Words", "Alison").mapIndexed { i, t -> MadeSong(i.toLong(), t, "Low", null, isNew = i == 2) }

    private fun run(scale: Float) {
        val bot = mockk<BotActions>(relaxed = true)
        val mix = mockk<MixBuilderActions>(relaxed = true)
        var bots by mutableStateOf<MadeForYouUiState?>(playlist)
        var mixes by mutableStateOf(start)
        var wide by mutableStateOf(393)
        rule.show(scale) {
            Box(Modifier.width(wide.dp)) {
                key(bots != null, wide) { bots?.let { BotPage(it, bot, remember { Pacer(true) }, {}, {}) } ?: MixBuilderPage(mixes, mix, {}, {}, {}, {}) }
            }
        }
        fun look(name: String) {
            rule.pass()
            val all = rule.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsActions.GetTextLayoutResult), useUnmergedTree = true).fetchSemanticsNodes().mapNotNull { n ->
                val into = mutableListOf<TextLayoutResult>()
                n.config.getOrNull(SemanticsActions.GetTextLayoutResult)?.action?.invoke(into)
                into.firstOrNull()
            }
            val cut = rule.cutOff()
            println("CUTLOOK $name x$scale w$wide ${all.size} texts" + all.filter { it.layoutInput.text.text in cut }.joinToString("") { "\nCUTLOOK    '${it.layoutInput.text.text}' lines=${it.lineCount}/${it.layoutInput.maxLines} wOver=${it.didOverflowWidth} hOver=${it.didOverflowHeight} size=${it.size} para=${it.multiParagraph.width}x${it.multiParagraph.height} exceed=${it.multiParagraph.didExceedMaxLines} c=${it.layoutInput.constraints} ends=${(0 until it.lineCount).map { l -> it.getLineEnd(l) }}" })
        }
        for (w in listOf(393, 360)) {
            wide = w
            bots = playlist; look("result")
            bots = playlist.copy(off = true); look("off")
            bots = ask; look("ask")
            bots = null
            for (s in MixStep.entries) { mixes = start.copy(step = s); look("$s") }
            mixes = start.copy(made = MadeMix(recipeId = 1, name = "Dream pop Mix", moods = emptyList(), length = 40, playlistId = 9, songs = songs, done = true)); look("made")
        }
    }

    @Test fun one() = run(1f)
    @Test fun some() = run(1.3f)
    @Test fun most() = run(2f)
}
