package com.stash.feature.settings.components

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.util.Log
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebStorage
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.layout.Arrangement
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.viewinterop.AndroidView
import com.stash.core.ui.components.HoldChromeBlurOff
import com.stash.core.ui.components.buttons.TextButton
import com.stash.feature.settings.R

/**
 * Full-screen Discord login via WebView. Same shape as [SpotifyLoginWebView],
 * but Discord's own account token lives in `localStorage`, not a cookie — so
 * extraction is via `evaluateJavascript` on `onPageFinished`, once the WebView
 * has redirected past login to `discord.com/app` (or `/channels/@me`).
 *
 * We also patch `localStorage.removeItem` on `onPageStarted` (before any of
 * Discord's own JS runs) so a client-side token rotation can't clear it out
 * from under us between the redirect landing and our read.
 */
private const val TAG = "DiscordLogin"
private const val LOGIN_URL = "https://discord.com/login"

/**
 * Reads the ACTIVE account's token straight out of Discord's own in-memory
 * TokenManager module (via its webpack module graph), rather than
 * `localStorage.getItem('token')`. That flat key is what echo-discord's
 * original technique (and most old token-grabber scripts) relied on, but it
 * stops reliably reflecting the signed-in session once Discord's account
 * switcher is in play — multiple accounts can be logged into the same
 * browser/WebView session, and the flat key isn't guaranteed to track
 * whichever one is currently active. Walking the module graph for whatever
 * exposes `getToken()` sidesteps that entirely: it asks the client the same
 * question its own UI is asking. This is a private API surface (Discord's
 * bundler internals), so it's still fragile to a future webpack/bundling
 * change — just less fragile than the key it replaces.
 */
private const val TOKEN_EXTRACT_JS = """
    (function() {
        // localStorage's 'token' entry is stored as a JSON-stringified string
        // (i.e. the stored value itself already has literal quote characters
        // baked in, e.g. `"abc.def"`), and evaluateJavascript wraps whatever we
        // return in ANOTHER layer of encoding for the trip back to Kotlin.
        // Strip the inner JSON-string quoting here, in JS, before that second
        // layer is applied — otherwise the Kotlin side only strips the outer
        // layer and the token comes back corrupted with literal backslash-quote
        // characters still attached.
        function unwrap(v) {
            if (typeof v !== 'string') return v;
            try { return JSON.parse(v); } catch (e) { return v; }
        }
        try {
            var direct = window.localStorage.getItem('token');
            if (direct && direct !== 'null') return unwrap(direct);
        } catch (e) {}
        try {
            var found;
            window.webpackChunkdiscord_app.push([[Symbol()], {}, function(o) {
                try {
                    Object.values(o.c).some(function(e) {
                        if (e.exports && e.exports.setToken) {
                            found = e.exports.getToken();
                            return true;
                        }
                        return false;
                    });
                } catch (e) {}
            }]);
            return found ? unwrap(found) : null;
        } catch (e) {
            return null;
        }
    })();
"""

/**
 * A blank page that runs AT the discord.com origin (loaded with that base URL),
 * empties its `localStorage` — where Discord keeps the account token — and then
 * moves on to the login page. Without it, the token of an earlier session
 * (including one the user disconnected) was still there, and
 * [TOKEN_EXTRACT_JS] handed it straight back the moment `/channels/@me`
 * loaded, so Connect silently re-used the old account. `location.replace`
 * keeps this page out of the back history.
 */
private const val FRESH_SESSION_HTML =
    "<html><body><script>" +
        "try { window.localStorage.clear(); } catch (e) {}" +
        "location.replace('$LOGIN_URL');" +
        "</script></body></html>"

/**
 * Removes the Discord session from the shared WebView profile on Disconnect:
 * discord.com's cookies, and its origin storage as far as
 * [WebStorage.deleteOrigin] reaches. The token in `localStorage` is
 * additionally wiped by [FRESH_SESSION_HTML] whenever the sign-in opens.
 * Best-effort: a device without a working WebView throws here.
 */
internal fun clearDiscordWebSession() {
    runCatching {
        CookieManager.getInstance().apply {
            WebSessionCookies.names(getCookie(DISCORD_ORIGIN)).forEach { name ->
                WebSessionCookies.expiryHeaders(name, ".discord.com").forEach { setCookie(DISCORD_ORIGIN, it) }
            }
            flush()
        }
        WebStorage.getInstance().deleteOrigin(DISCORD_ORIGIN)
    }.onFailure { Log.w(TAG, "clearing the Discord web session failed", it) }
}

private const val DISCORD_ORIGIN = "https://discord.com"

@SuppressLint("SetJavaScriptEnabled")
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DiscordLoginWebView(
    onTokenExtracted: (String) -> Unit,
    onDismiss: () -> Unit,
    onManualFallback: () -> Unit,
    modifier: Modifier = Modifier,
) {
    // Its WebView must not be drawn again by the glass's blur (see HoldChromeBlurOff).
    HoldChromeBlurOff()
    var isLoading by remember { mutableStateOf(true) }
    var tokenFound by remember { mutableStateOf(false) }
    var webViewRef by remember { mutableStateOf<WebView?>(null) }

    // System Back steps back through the sign-in pages, then closes the
    // sign-in. Without this, Back popped the whole Accounts screen while the
    // ViewModel's "show sign-in" flag stayed set, so the next visit to
    // Accounts & Sync reopened this sign-in instead of the accounts page.
    BackHandler {
        val wv = webViewRef
        if (wv != null && wv.canGoBack()) wv.goBack() else onDismiss()
    }

    Column(modifier = modifier.fillMaxSize()) {
        TopAppBar(
            title = { Text(stringResource(R.string.settings_discord_signin_title)) },
            navigationIcon = {
                TextButton(onClick = onDismiss) { Text(stringResource(R.string.settings_cancel)) }
            },
            actions = {
                TextButton(onClick = onManualFallback) {
                    Text(stringResource(R.string.settings_discord_paste_token_action), style = MaterialTheme.typography.labelMedium)
                }
            },
            colors = TopAppBarDefaults.topAppBarColors(
                containerColor = MaterialTheme.colorScheme.surface,
            ),
        )

        if (tokenFound) {
            Text(
                text = stringResource(R.string.settings_login_successful_connecting),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
            )
        }

        Box(modifier = Modifier.weight(1f)) {
            AndroidView(
                factory = { context ->
                    CookieManager.getInstance().apply {
                        setAcceptCookie(true)
                        flush()
                    }

                    WebView(context).apply {
                        layoutParams = ViewGroup.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.MATCH_PARENT,
                        )
                        settings.apply {
                            javaScriptEnabled = true
                            domStorageEnabled = true
                            useWideViewPort = true
                            loadWithOverviewMode = true
                            setSupportZoom(true)
                            builtInZoomControls = true
                            displayZoomControls = false
                            cacheMode = WebSettings.LOAD_NO_CACHE
                        }

                        fun tryExtractToken(view: WebView?, url: String?, source: String) {
                            if (url == null || !(url.startsWith("https://discord.com/app") ||
                                    url.startsWith("https://discord.com/channels"))
                            ) return
                            view?.evaluateJavascript(TOKEN_EXTRACT_JS) { result ->
                                if (tokenFound) return@evaluateJavascript // already handled by the other callback
                                // evaluateJavascript wraps string results in quotes and
                                // "null" (as text) when the expression evaluates to null.
                                val token = result?.trim('"').orEmpty()
                                if (token.length > 40 && token != "null") {
                                    Log.i(TAG, "Discord token extracted via $source (length=${token.length})")
                                    tokenFound = true
                                    onTokenExtracted(token)
                                } else {
                                    Log.w(TAG, "Token extraction via $source returned nothing usable on $url")
                                }
                            }
                        }

                        webViewClient = object : WebViewClient() {
                            override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                                isLoading = true
                                // Guard the token from being cleared by Discord's own
                                // client-side logic before we get a chance to read it.
                                view?.evaluateJavascript(
                                    """
                                    (function(){
                                        if (window.__stashPatchedLocal) return;
                                        window.__stashPatchedLocal = true;
                                        var _remove = window.localStorage.removeItem.bind(window.localStorage);
                                        window.localStorage.removeItem = function(k) {
                                            if (k === 'token') return true;
                                            return _remove(k);
                                        };
                                    })();
                                    """.trimIndent(),
                                    null,
                                )
                            }

                            override fun onPageFinished(view: WebView?, url: String?) {
                                isLoading = false
                                tryExtractToken(view, url, "onPageFinished")
                            }

                            // Discord's web client is a React SPA: post-login it moves from
                            // /login to /channels/@me via history.pushState(), NOT a real
                            // navigation — onPageFinished never fires again for that, which is
                            // why extraction was silently never running. doUpdateVisitedHistory
                            // DOES fire for pushState-driven route changes, so this is the actual
                            // signal for "the SPA just routed somewhere new."
                            override fun doUpdateVisitedHistory(view: WebView?, url: String?, isReload: Boolean) {
                                tryExtractToken(view, url, "doUpdateVisitedHistory")
                            }

                            override fun shouldOverrideUrlLoading(
                                view: WebView?,
                                request: WebResourceRequest?,
                            ): Boolean = false
                        }

                        takeRemoteFocusOnTv()
                        // Start from an empty discord.com localStorage, then the login page.
                        loadDataWithBaseURL(
                            "$DISCORD_ORIGIN/",
                            FRESH_SESSION_HTML,
                            "text/html",
                            "utf-8",
                            null,
                        )
                    }.also { webViewRef = it }
                },
                modifier = Modifier.fillMaxSize().testTag(SIGN_IN_PAGE_TAG),
                // Leaving the sign-in ends its page, as Spotify's does: without this Discord's web
                // client kept running in the background after the sign-in was gone, its client
                // calling back into the app. Swapped for a plain client first, then destroyed.
                onRelease = { webView ->
                    webView.stopLoading()
                    webView.webViewClient = WebViewClient()
                    webView.destroy()
                    if (webViewRef === webView) webViewRef = null
                },
            )
            // Over the page, not above it: the page never moves or resizes with it.
            SignInLoadingBar(isLoading)
        }

        HorizontalDivider()
        Surface(color = MaterialTheme.colorScheme.surface) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 8.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = stringResource(R.string.settings_signin_blocked_question),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.weight(1f),
                )
                TextButton(onClick = onManualFallback) {
                    Text(stringResource(R.string.settings_discord_paste_token_instead))
                }
            }
        }
    }
}