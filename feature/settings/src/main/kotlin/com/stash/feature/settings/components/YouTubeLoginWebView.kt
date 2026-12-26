package com.stash.feature.settings.components

import android.graphics.Bitmap
import android.util.Log
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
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
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.viewinterop.AndroidView
import com.stash.core.ui.components.HoldChromeBlurOff
import com.stash.feature.settings.R

/**
 * Full-screen YouTube Music login via WebView.
 *
 * Mirrors [SpotifyLoginWebView] but targets Google's sign-in. Loads
 * `https://m.youtube.com/` so the user can tap the in-page Sign-In button —
 * this path bypasses the stricter `accounts.google.com/ServiceLogin`
 * fingerprint check that Google uses to block "insecure" embedded browsers.
 *
 * After successful login, Google sets the standard browser session cookies
 * on `.youtube.com`/`.google.com`. We need **two** to consider login complete:
 *  - `SAPISID` (or `__Secure-3PAPISID`) — drives the InnerTube SAPISIDHASH
 *    auth header.
 *  - `LOGIN_INFO` — yt-dlp's "cookies still valid" gate. Without it the
 *    audio-download path warns and fails closed.
 *
 * Once both appear in the cookie jar we hand the full cookie string to
 * [onCookieExtracted], which feeds it into
 * [com.stash.core.auth.TokenManager.connectYouTubeWithCookie] for
 * validation + persistence — the same downstream path the manual paste
 * flow uses today.
 *
 * @param onCookieExtracted Called once with the full `name=value; ...`
 *   cookie string after successful login.
 * @param onDismiss Called when the user taps Cancel or backs out.
 * @param onManualFallback Called when the user taps "Paste cookie" — the
 *   legacy manual-paste dialog opens for users who'd rather extract cookies
 *   themselves.
 */
private const val TAG = "YouTubeLogin"

/**
 * Stock Chrome-Android UA. The default WebView UA contains `wv` which
 * Google's anti-embedded-browser detection flags as "This browser or app
 * may not be secure." Spoofing to a real Chrome-Android string is the
 * difference between a working login and a hard block.
 */
private const val MOBILE_USER_AGENT =
    "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 " +
        "(KHTML, like Gecko) Chrome/126.0.0.0 Mobile Safari/537.36"

/**
 * Mobile YouTube entry point. Tapping the in-page Sign-In button from here
 * triggers Google's mobile-web sign-in flow, which empirically clears the
 * embedded-browser block more often than landing directly on
 * `accounts.google.com/ServiceLogin`.
 */
private const val LOGIN_URL = "https://m.youtube.com/"

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun YouTubeLoginWebView(
    onCookieExtracted: (String) -> Unit,
    onDismiss: () -> Unit,
    onManualFallback: () -> Unit,
    modifier: Modifier = Modifier,
) {
    // Its WebView must not be drawn again by the glass's blur (see HoldChromeBlurOff).
    HoldChromeBlurOff()
    var isLoading by remember { mutableStateOf(true) }
    var cookieFound by remember { mutableStateOf(false) }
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
            title = { Text(stringResource(R.string.settings_youtube_signin_title)) },
            navigationIcon = {
                TextButton(onClick = onDismiss) {
                    Text(stringResource(R.string.settings_cancel))
                }
            },
            actions = {
                TextButton(onClick = onManualFallback) {
                    Text(
                        stringResource(R.string.settings_youtube_paste_cookie_action),
                        style = MaterialTheme.typography.labelMedium,
                    )
                }
            },
            colors = TopAppBarDefaults.topAppBarColors(
                containerColor = MaterialTheme.colorScheme.surface,
            ),
        )

        if (cookieFound) {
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
                    // Fresh session every launch — stale Google cookies cause
                    // the page to bounce to the consent screen or show a
                    // half-signed-in state that's hard to recover from. Only
                    // Google's and YouTube's: this used to removeAllCookies(),
                    // wiping every web session the app holds — Spotify's, the
                    // squid captcha's, and Google's `_GRECAPTCHA` reputation that
                    // SpotifyLoginWebView keeps on purpose (#231).
                    clearYouTubeWebSession()
                    CookieManager.getInstance().setAcceptCookie(true)

                    WebView(context).apply {
                        layoutParams = ViewGroup.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.MATCH_PARENT,
                        )

                        // Per-WebView third-party cookie acceptance is
                        // separate from the global setAcceptCookie above —
                        // Google's sign-in redirects across google.com /
                        // youtube.com / accounts.google.com domains and the
                        // session cookie won't stick without this.
                        CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)

                        settings.apply {
                            javaScriptEnabled = true
                            domStorageEnabled = true
                            databaseEnabled = true
                            userAgentString = MOBILE_USER_AGENT
                            useWideViewPort = true
                            loadWithOverviewMode = true
                            cacheMode = WebSettings.LOAD_NO_CACHE
                            // Mixed content stays at the default (never allowed):
                            // Google's sign-in is https end to end, and a password
                            // page has no business loading http resources.
                        }

                        // Hands the session over once. Every page event after the sign-in
                        // (the start and the finish of each page of Google's redirect chain
                        // back to YouTube) found the cookies too and handed them over again:
                        // each time the "Connect YouTube Music" dialog was opened again and
                        // the cookie saved again, so the dialog flashed open and shut.
                        val capture: (String, String?) -> Unit = { cookies, url ->
                            if (!cookieFound) {
                                cookieFound = true
                                Log.i(TAG, "YouTube cookies handed over from ${hostOf(url)} (len=${cookies.length})")
                                onCookieExtracted(cookies)
                            } else {
                                Log.d(TAG, "YouTube cookies seen again @ ${hostOf(url)}: already handed over")
                            }
                        }

                        webViewClient = object : WebViewClient() {
                            override fun onPageStarted(
                                view: WebView?,
                                url: String?,
                                favicon: Bitmap?,
                            ) {
                                isLoading = true
                                // Host only: the full URL carries sign-in query
                                // parameters, and logcat goes into the logs users
                                // attach to public bug reports.
                                Log.d(TAG, "onPageStarted: ${hostOf(url)}")
                                sessionCookies(url)?.let { capture(it, url) }
                            }

                            override fun onPageFinished(view: WebView?, url: String?) {
                                isLoading = false
                                Log.d(TAG, "onPageFinished: ${hostOf(url)}")
                                sessionCookies(url)?.let { capture(it, url) }
                            }

                            override fun shouldOverrideUrlLoading(
                                view: WebView?,
                                request: WebResourceRequest?,
                            ): Boolean {
                                // Stay inside the WebView for the whole
                                // sign-in chain (google.com ↔ youtube.com
                                // redirects). External-app intents would
                                // break the cookie capture.
                                return false
                            }
                        }

                        if (context.packageManager.hasSystemFeature(android.content.pm.PackageManager.FEATURE_LEANBACK)) {
                            isFocusable = true
                            isFocusableInTouchMode = true
                            post { requestFocus(android.view.View.FOCUS_DOWN) }
                        }
                        loadUrl(LOGIN_URL)
                    }.also { webViewRef = it }
                },
                modifier = Modifier.fillMaxSize().testTag(SIGN_IN_PAGE_TAG),
                // Leaving the sign-in (Cancel, Back, the session handed over, the screen closed)
                // ends its page, as Spotify's does. Without this the WebView kept loading after
                // the sign-in was gone and its client kept calling back into the app. Its client
                // is swapped for a plain one first, so nothing reaches [capture] once released.
                onRelease = { webView ->
                    Log.d(TAG, "sign-in closed: its page is stopped")
                    webView.stopLoading()
                    webView.webViewClient = WebViewClient()
                    webView.destroy()
                    if (webViewRef === webView) webViewRef = null
                },
            )
            // Over the page, not above it: the page never moves or resizes with it.
            SignInLoadingBar(isLoading)
        }
    }
}

/**
 * Reads the cookie jar across both `music.youtube.com` and `youtube.com`
 * origins: the full cookie string once login is complete, that is once
 * **both** SAPISID (or its `__Secure-3PAPISID` alias) and LOGIN_INFO appear
 * (the minimum set the InnerTube + yt-dlp paths need); null before.
 *
 * Logs only lengths, never values, so the cookie content doesn't end up
 * in logcat.
 */
private fun sessionCookies(url: String?): String? {
    val cookieJar = CookieManager.getInstance()
    val cookies = cookieJar.getCookie("https://music.youtube.com")
        ?: cookieJar.getCookie("https://www.youtube.com")
        ?: return null

    val hasSapiSid = cookies.contains("SAPISID=") || cookies.contains("__Secure-3PAPISID=")
    val hasLoginInfo = cookies.contains("LOGIN_INFO=")
    if (!hasSapiSid || !hasLoginInfo) {
        Log.d(
            TAG,
            "checkCookies @ ${hostOf(url)}: jarLen=${cookies.length} " +
                "sapi=$hasSapiSid login=$hasLoginInfo (waiting)",
        )
        return null
    }
    return cookies
}

/** The host of [url], for logs: never the path or query. */
private fun hostOf(url: String?): String =
    url?.substringAfter("://")?.substringBefore('/')?.substringBefore('?').orEmpty()

/**
 * Google's and YouTube's sign-in hosts, each with the cookie domain its
 * session cookies are set on.
 */
private val GOOGLE_SESSION_HOSTS = listOf(
    "https://www.youtube.com" to ".youtube.com",
    "https://m.youtube.com" to ".youtube.com",
    "https://music.youtube.com" to ".youtube.com",
    "https://accounts.youtube.com" to ".youtube.com",
    "https://accounts.google.com" to ".google.com",
    "https://www.google.com" to ".google.com",
)

/**
 * Expires the Google / YouTube session cookies in the shared WebView cookie jar
 * and nothing else, keeping Google's `_GRECAPTCHA` reputation cookie, which
 * the Spotify sign-in depends on. Names are read from the jar, since Google's
 * set changes; both cookie forms are expired (see
 * [WebSessionCookies.expiryHeaders]). Best-effort: a device without a working
 * WebView throws from [CookieManager.getInstance].
 */
internal fun clearYouTubeWebSession() {
    runCatching {
        CookieManager.getInstance().apply {
            GOOGLE_SESSION_HOSTS.forEach { (url, domain) ->
                WebSessionCookies.names(getCookie(url))
                    .filterNot { it.startsWith("_GRECAPTCHA") }
                    .forEach { name ->
                        WebSessionCookies.expiryHeaders(name, domain).forEach { setCookie(url, it) }
                    }
            }
            flush()
        }
    }.onFailure { Log.w(TAG, "clearing the YouTube web session failed", it) }
}
