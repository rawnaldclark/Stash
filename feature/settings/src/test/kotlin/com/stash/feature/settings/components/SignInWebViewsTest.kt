package com.stash.feature.settings.components

import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.WebView
import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.DpRect
import androidx.compose.ui.unit.dp
import com.google.common.truth.Truth.assertThat
import com.stash.core.ui.components.LocalChromeBlurHolds
import com.stash.feature.settings.addons.TidalCheckScreen
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * The in-app sign-in pages (YouTube Music, Spotify, Discord, the Tidal check), with their real WebView: a page
 * loading never moves or resizes the page (the loading bar used to push it down and pull it back up on every page
 * of Google's redirect chain), the YouTube session is handed over once however many pages see it, and leaving a
 * sign-in stops its WebView.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w411dp-h891dp")
class SignInWebViewsTest {

    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()

    private val holds = mutableIntStateOf(0)

    private fun show(content: @Composable () -> Unit) = rule.setContent {
        CompositionLocalProvider(LocalChromeBlurHolds provides holds) {
            MaterialTheme { content() }
        }
    }

    private fun webView(): WebView = rule.runOnIdle {
        fun View.find(): WebView? = when (this) {
            is WebView -> this
            is ViewGroup -> (0 until childCount).firstNotNullOfOrNull { getChildAt(it).find() }
            else -> null
        }
        checkNotNull(rule.activity.window.decorView.find()) { "no WebView on screen" }
    }

    /**
     * The page's place and size on screen: the bounds of its WebView's node. (Robolectric's WebView itself is never
     * sized, so its own width and height read 0.)
     */
    private fun frame(): DpRect = rule.onNodeWithTag(SIGN_IN_PAGE_TAG).getUnclippedBoundsInRoot()

    private fun WebView.pageStarted(url: String) {
        rule.runOnIdle { shadowOf(this).webViewClient.onPageStarted(this, url, null) }
        rule.waitForIdle()
    }

    private fun WebView.pageFinished(url: String) {
        rule.runOnIdle { shadowOf(this).webViewClient.onPageFinished(this, url) }
        rule.waitForIdle()
    }

    /** A redirect chain like Google's: finish, start, finish, ... over [hosts]. */
    private fun WebView.assertChainKeepsPagePut(hosts: List<String>) {
        val start = frame()
        assertThat(start.bottom - start.top).isGreaterThan(100.dp)
        rule.onNodeWithTag(SIGN_IN_LOADING_TAG).assertExists()
        hosts.forEach { host ->
            pageFinished("https://$host/")
            assertThat(frame()).isEqualTo(start)
            pageStarted("https://$host/next")
            assertThat(frame()).isEqualTo(start)
            rule.onNodeWithTag(SIGN_IN_LOADING_TAG).assertExists()
        }
        pageFinished("https://${hosts.last()}/done")
        rule.mainClock.advanceTimeBy(SIGN_IN_LOADING_SETTLE_MS + 100)
        rule.waitForIdle()
        rule.onNodeWithTag(SIGN_IN_LOADING_TAG).assertDoesNotExist()
        assertThat(frame()).isEqualTo(start)
    }

    private val googleChain = listOf("m.youtube.com", "accounts.google.com", "accounts.youtube.com", "m.youtube.com")

    @Test
    fun `YouTube - the page keeps its place and size through Google's redirect chain`() {
        show { YouTubeLoginWebView(onCookieExtracted = {}, onDismiss = {}, onManualFallback = {}) }
        webView().assertChainKeepsPagePut(googleChain)
    }

    @Test
    fun `YouTube - the session is handed over once, however many pages see it`() {
        val handed = mutableListOf<String>()
        show { YouTubeLoginWebView(onCookieExtracted = { handed += it }, onDismiss = {}, onManualFallback = {}) }
        val wv = webView()
        wv.pageStarted("https://accounts.google.com/signin")
        assertThat(handed).isEmpty()

        // Signed in: Google's session cookies are in the jar (test values, not real ones).
        rule.runOnIdle {
            CookieManager.getInstance().setCookie("https://music.youtube.com", "SAPISID=test-sapisid")
            CookieManager.getInstance().setCookie("https://music.youtube.com", "LOGIN_INFO=test-login")
        }
        // The rest of the chain: every start and finish sees the cookies.
        listOf("accounts.youtube.com", "m.youtube.com", "m.youtube.com").forEach { host ->
            wv.pageStarted("https://$host/")
            wv.pageFinished("https://$host/")
        }
        assertThat(handed).hasSize(1)
        assertThat(handed.single()).contains("LOGIN_INFO=")
    }

    @Test
    fun `YouTube - leaving the sign-in stops its page and lets go of the blur hold`() {
        val handed = mutableListOf<String>()
        var shown by mutableStateOf(true)
        show {
            if (shown) YouTubeLoginWebView(onCookieExtracted = { handed += it }, onDismiss = {}, onManualFallback = {})
        }
        val wv = webView()
        assertThat(holds.intValue).isEqualTo(1)
        wv.pageFinished("https://m.youtube.com/")
        wv.pageStarted("https://accounts.google.com/")
        // Loading never lets go of the hold (the glass's blur stays off the whole time).
        assertThat(holds.intValue).isEqualTo(1)

        rule.runOnIdle { shown = false }
        rule.waitForIdle()
        assertThat(shadowOf(wv).wasDestroyCalled()).isTrue()
        assertThat(holds.intValue).isEqualTo(0)

        // A page event after that reaches a plain client: nothing is handed over.
        rule.runOnIdle {
            CookieManager.getInstance().setCookie("https://music.youtube.com", "SAPISID=test-sapisid")
            CookieManager.getInstance().setCookie("https://music.youtube.com", "LOGIN_INFO=test-login")
            shadowOf(wv).webViewClient.onPageFinished(wv, "https://m.youtube.com/")
        }
        assertThat(handed).isEmpty()
    }

    @Test
    fun `Spotify - the page keeps its place and size while pages load`() {
        show { SpotifyLoginWebView(onCookieExtracted = {}, onDismiss = {}, onManualFallback = {}, hint = "A hint line") }
        webView().assertChainKeepsPagePut(listOf("accounts.spotify.com", "accounts.google.com", "accounts.spotify.com"))
    }

    @Test
    fun `Discord - the page keeps its place and size while pages load, and leaving stops it`() {
        var shown by mutableStateOf(true)
        show { if (shown) DiscordLoginWebView(onTokenExtracted = {}, onDismiss = {}, onManualFallback = {}) }
        val wv = webView()
        wv.assertChainKeepsPagePut(listOf("discord.com", "discord.com"))
        rule.runOnIdle { shown = false }
        rule.waitForIdle()
        assertThat(shadowOf(wv).wasDestroyCalled()).isTrue()
    }

    @Test
    fun `Tidal check - the page keeps its place and size while pages load`() {
        val page = "https://tidal.example/register"
        show { TidalCheckScreen(page = page, onSolved = {}, onDismiss = {}) }
        webView().assertChainKeepsPagePut(listOf("tidal.example", "tidal.example"))
    }
}
