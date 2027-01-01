package com.stash.feature.settings.addons

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.view.ViewGroup
import android.webkit.ConsoleMessage
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebChromeClient
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.stash.core.addons.MornyeVerifyUrls
import com.stash.core.ui.components.HoldChromeBlurOff
import com.stash.core.ui.components.buttons.TextButton
import com.stash.feature.settings.R
import com.stash.feature.settings.components.SIGN_IN_PAGE_TAG
import com.stash.feature.settings.components.SignInLoadingBar

/**
 * A Mornye extension's verification (or sign-in) page in a WebView, the way Stash's Tidal check is shown
 * ([TidalCheckScreen]). The page's address comes from the extension, so it is not trusted:
 * - only https pages are loaded, at the start and on EVERY navigation (a redirect, a link, a script): plain `http:`,
 *   `intent:`, `file:`, `javascript:`, `content:` and custom schemes are refused ([MornyeVerifyUrls.decide]); only the
 *   main frame asks the engine whether an address is the callback, a frame inside the page gets only the scheme check;
 * - the extension's callback is caught before it loads and handed to [onCaught]: it is never opened, and its scheme is
 *   never handed to the system;
 * - no file or content access, no second window, no bridge between the page's script and the app (script is on because
 *   verification pages need it);
 * - where the WebView supports profiles, the page has a profile of its own ([MornyeVerifyProfile]) that is emptied when the
 *   page is done (not on a rotation), so its cookies and storage are kept apart and thrown away. Otherwise it uses the default profile, shared
 *   with the app's other sign-ins (Spotify, YouTube), so NOTHING here wipes cookies: no `removeAllCookies`, no clearing of
 *   any origin. What the extension itself keeps is the engine's, not this page's;
 * - the page's console messages are swallowed, and no address is logged.
 */
@SuppressLint("SetJavaScriptEnabled")
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun MornyeVerifyScreen(
    page: String,
    /**
     * Whether the engine says this address is the extension's callback (decided on the page's thread, at once); null when
     * it gave no answer in time, which loads nothing as a callback and is not remembered, so the next look asks again.
     */
    isCallback: (String) -> Boolean?,
    onCaught: (String) -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    /**
     * True while the page shows, false when it goes: the app hides its mini player and tab bar meanwhile, so the page's
     * challenge (low on the page, and most of it in landscape) is never under them.
     */
    onFullScreen: (Boolean) -> Unit = {},
) {
    // Its WebView must not be drawn again by the glass's blur (see HoldChromeBlurOff).
    HoldChromeBlurOff()
    val fullScreen by rememberUpdatedState(onFullScreen)
    DisposableEffect(Unit) {
        fullScreen(true)
        onDispose { fullScreen(false) }
    }
    var loading by remember { mutableStateOf(true) }
    var failed by remember { mutableStateOf(false) }
    var caught by remember { mutableStateOf(false) }

    BackHandler(onBack = onDismiss)

    Column(modifier = modifier.fillMaxSize()) {
        TopAppBar(
            title = { Text(stringResource(R.string.settings_addons_verify_screen_title)) },
            navigationIcon = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.settings_cancel)) } },
            colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.surface),
        )
        if (failed) {
            Text(
                text = stringResource(R.string.settings_addons_verify_unreachable),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.error,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
            )
        }
        Box(modifier = Modifier.weight(1f)) {
            AndroidView(
                factory = { context ->
                    WebView(context).apply {
                        // Its own profile first, before the WebView does anything else.
                        MornyeVerifyProfile.attach(this)
                        layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
                        settings.apply {
                            javaScriptEnabled = true
                            domStorageEnabled = true
                            cacheMode = WebSettings.LOAD_NO_CACHE
                            allowFileAccess = false
                            allowContentAccess = false
                            @Suppress("DEPRECATION")
                            allowFileAccessFromFileURLs = false
                            @Suppress("DEPRECATION")
                            allowUniversalAccessFromFileURLs = false
                            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
                            setSupportMultipleWindows(false)
                            javaScriptCanOpenWindowsAutomatically = false
                        }
                        // The page's console output is consumed: it reaches no log.
                        webChromeClient = object : WebChromeClient() {
                            override fun onConsoleMessage(consoleMessage: ConsoleMessage?): Boolean = true
                        }
                        webViewClient = object : WebViewClient() {
                            /** The last main-frame address decided and the answer, so one navigation asks the engine once. */
                            private var lastUrl: String? = null
                            private var lastRefused = false

                            /** True when the navigation is not to be loaded; a callback is handed over once. */
                            private fun refuses(url: String): Boolean {
                                // Once the callback is caught, nothing else loads before the page is torn down.
                                if (caught) return true
                                if (url == lastUrl) return lastRefused
                                var unanswered = false
                                val decision = MornyeVerifyUrls.decide(url) { asked ->
                                    val answer = isCallback(asked)
                                    if (answer == null) unanswered = true
                                    answer == true
                                }
                                val refused = when (decision) {
                                    MornyeVerifyUrls.Decision.ALLOW -> false
                                    MornyeVerifyUrls.Decision.BLOCK -> true
                                    MornyeVerifyUrls.Decision.CALLBACK -> {
                                        caught = true
                                        onCaught(url)
                                        true
                                    }
                                }
                                // An address the engine gave no answer for is asked again when the page starts loading it.
                                lastUrl = if (unanswered) null else url
                                lastRefused = refused
                                return refused
                            }

                            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                                val url = request?.url?.toString() ?: return true
                                // A frame inside the page: the scheme check only, never a callback, the engine is not asked.
                                if (!request.isForMainFrame) return !MornyeVerifyUrls.isSubframeAllowed(url)
                                return refuses(url)
                            }

                            override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                                // The same rule for a load that skipped shouldOverrideUrlLoading (a form post, history.back):
                                // it is stopped here, after its request was already sent. A navigation just decided is not asked again.
                                if (url != null && refuses(url)) {
                                    view?.stopLoading()
                                    return
                                }
                                loading = true
                            }

                            override fun onPageFinished(view: WebView?, url: String?) {
                                loading = false
                            }

                            override fun onReceivedError(view: WebView?, request: WebResourceRequest?, error: WebResourceError?) {
                                if (request?.isForMainFrame == true) failed = true
                            }

                            override fun onReceivedHttpError(view: WebView?, request: WebResourceRequest?, errorResponse: WebResourceResponse?) {
                                if (request?.isForMainFrame == true && isErrorStatus(errorResponse?.statusCode)) failed = true
                            }
                        }
                        // The first address is held to the same rule: the flow only hands over an https page, and so is this.
                        if (page != MornyeVerifyUrls.BLANK && MornyeVerifyUrls.isAllowedPage(page)) loadUrl(page) else failed = true
                    }
                },
                modifier = Modifier.fillMaxSize().testTag(SIGN_IN_PAGE_TAG),
                // Destroyed once, here; only then is the page's profile emptied (not on a rotation).
                onRelease = { view ->
                    val context = view.context
                    view.stopLoading()
                    view.destroy()
                    MornyeVerifyProfile.wipe(context)
                },
            )
            // Over the page, not above it: the page never moves or resizes with it.
            SignInLoadingBar(loading && !failed)
        }
    }
}
