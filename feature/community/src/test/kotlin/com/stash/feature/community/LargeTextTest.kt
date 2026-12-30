package com.stash.feature.community

import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import com.stash.core.model.community.CommunityPost
import com.stash.core.ui.theme.StashTheme
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Community at the phone's largest text: the title is whole, rows stay apart, and no name is cut in two. At mdpi, a pixel is a dp. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w392dp-h1600dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class LargeTextTest {
    @get:Rule
    val rule = createComposeRule()

    private val now = 1_000_000_000L
    private val did = mutableListOf<String>()

    private fun post(id: String, title: String, name: String, count: Int) =
        CommunityPost(id = id, kind = "playlist", title = title, name = name, count = count, createdAt = now - 7_200_000L, up = 7, down = 0)

    private val posts = listOf(
        post("AAAAAAAA", "Late night drive", "MidnightRunner", 11),
        post("BBBBBBBB", "Climb", "Sam", 12),
        post("CCCCCCCC", "Slow mornings", "MidnightRunner", 13),
        post("DDDDDDDD", "Rain", "Ines", 14),
    )

    private val actions = CommunityActions(
        openPost = { did += "open ${it.id}" }, play = {}, save = {}, vote = { _, _ -> }, wake = { did += "wake ${it.id}" }, openStation = {}, tuneIn = {}, follow = {},
    )

    private fun show(text: Float, content: @Composable () -> Unit) = rule.setContent {
        CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, text)) {
            StashTheme(darkTheme = true) { content() }
        }
    }

    private fun node(text: String): SemanticsNode = rule.onNodeWithText(text, useUnmergedTree = true).fetchSemanticsNode()
    private val SemanticsNode.top get() = positionInRoot.y
    private val SemanticsNode.bottom get() = positionInRoot.y + size.height

    private fun laidOut(text: String): TextLayoutResult {
        val got = mutableListOf<TextLayoutResult>()
        node(text).config[SemanticsActions.GetTextLayoutResult].action!!(got)
        return got.single()
    }

    /** Nothing of a one-line text is cut. (Read this way: here a plain text says it overflows wherever it has more room than it needs.) */
    private fun assertWhole(text: String) {
        val laid = laidOut(text)
        assertThat(laid.isLineEllipsized(0)).isFalse()
        assertThat(laid.size.width + 1f).isAtLeast(laid.multiParagraph.maxIntrinsicWidth)
    }

    /** Every line ends where a word does. */
    private fun assertWordsWhole(text: String) {
        val laid = laidOut(text)
        for (line in 0 until laid.lineCount - 1) {
            val end = laid.getLineEnd(line)
            assertWithMessage("line $line of \"$text\" ends after \"${text.take(end)}\"").that(text[end - 1].isWhitespace() || text[end].isWhitespace()).isTrue()
        }
    }

    @Test fun `the page's title is whole, on a line under its buttons`() {
        show(text = 2f) { PageHeader(onBack = {}, onPost = {}, onGoLive = {}, onAir = false) }
        assertWhole("Community")
        assertThat(node("Community").top).isAtLeast(node("Go live").bottom)
        assertThat(node("Community").positionInRoot.x).isWithin(1f).of(20f)
    }

    @Test fun `at the normal text the title stays beside its buttons`() {
        show(text = 1f) { PageHeader(onBack = {}, onPost = {}, onGoLive = {}, onAir = false) }
        assertWhole("Community")
        assertThat(node("Community").top).isLessThan(node("Go live").bottom)
        assertThat(node("Community").positionInRoot.x).isWithin(1f).of(56f)
    }

    @Test @Config(qualifiers = "w340dp-h1600dp-mdpi")
    fun `on Home the title is whole, over Post and See all`() {
        show(text = 2f) { FrontHomeHeader(onPost = { did += "post" }, onSeeAll = { did += "all" }) }
        assertWhole("Community")
        assertThat(node("Community").bottom).isAtMost(node("See all").top)
        rule.onNodeWithText("Post").performClick()
        rule.onNodeWithText("See all").performClick()
        assertThat(did).containsExactly("post", "all").inOrder()
    }

    @Test fun `the ones waiting stay apart`() {
        show(text = 2f) {
            FrontRow(posts.map { FrontItem.Post(it) }, now, FrontRowViewModel.UiState(), emptyMap(), tuningIn = null, actions = actions, top = StageTop.HEADER) {}
        }
        assertWordsWhole("MidnightRunner made Late night drive")
        assertThat(node("MidnightRunner made Slow mornings").top - node("Playlist · 12 songs").bottom).isAtLeast(18f)
        assertThat(node("Ines made Rain").top - node("Playlist · 13 songs").bottom).isAtLeast(18f)
    }

    @Test fun `a list's rows stay apart, their names whole, and their votes are under them`() {
        show(text = 2f) { Column { for (post in posts) PostSentenceRow(post, now, FrontRowViewModel.UiState(), null, actions) } }
        for (post in posts) assertWordsWhole("${post.name} made ${post.title}")
        val votes = rule.onAllNodesWithText("7 votes", useUnmergedTree = true).fetchSemanticsNodes()
        assertThat(votes).hasSize(posts.size)
        for (i in 1 until posts.size) {
            val words = node("${posts[i].name} made ${posts[i].title}")
            assertThat(words.top - votes[i - 1].bottom).isAtLeast(16f)
            assertThat(votes[i].positionInRoot.x).isLessThan(words.positionInRoot.x + 20f)
        }
        rule.onNodeWithText("Ines made Rain", substring = true).performClick()
        assertThat(did).containsExactly("open DDDDDDDD")
    }

    @Test fun `a word that fits keeps its size, and one that doesn't shrinks to the normal size at the least`() {
        val large = Density(1f, 2f)
        val style = SentenceStyle
        assertThat(style.fitting(widest = 200f, room = 300, density = large)).isEqualTo(style)
        val some = style.fitting(widest = 330f, room = 300, density = large)
        with(large) {
            assertThat(some.fontSize.toPx()).isWithin(0.5f).of(style.fontSize.toPx() * 300 / 330 * 0.98f)
            assertThat(style.fitting(widest = 3_000f, room = 300, density = large).fontSize.toPx()).isWithin(0.5f).of(style.fontSize.value)
        }
        assertThat(style.fitting(widest = 330f, room = 300, density = Density(1f, 1f)).fontSize.value).isWithin(0.01f).of(style.fontSize.value)
    }
}
