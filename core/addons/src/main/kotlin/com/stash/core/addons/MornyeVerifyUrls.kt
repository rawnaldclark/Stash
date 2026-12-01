package com.stash.core.addons

import java.net.URI

/**
 * What a Mornye extension's verification (or sign-in) page may load. The page's address comes from the extension, so it
 * is not trusted: only `https` pages with a host (and exactly `about:blank`, which is never a callback) are ever loaded, at the
 * start and on every navigation after it (a redirect, a link, a script). Plain `http:`, `intent:`, `file:`, `javascript:`,
 * `content:`, `data:`, any other `about:` and any custom scheme are refused; the extension's own callback (an address the engine says it is, see [decide]) is caught before it
 * is loaded and handed to the engine, never opened.
 */
object MornyeVerifyUrls {
    /** What a navigation should do. */
    enum class Decision {
        /** Load it. */
        ALLOW,

        /** Do not load it, and do nothing else. */
        BLOCK,

        /** It is the extension's callback: hand it to the engine; do not load it. */
        CALLBACK,
    }

    /** The empty page a WebView starts on: it loads, and is never a callback. */
    const val BLANK = "about:blank"

    private val loadable = setOf("https")

    /** Schemes that are never a callback and never loaded: they reach other apps, files or the page's own script. */
    private val dangerous = setOf("intent", "file", "javascript", "content", "data", "about", "blob", "android-app", "market")

    /** The scheme of [url], lower case, or null when it is not an address at all. */
    internal fun schemeOf(url: String): String? = try {
        URI(url.trim()).scheme?.lowercase()
    } catch (e: java.net.URISyntaxException) {
        // An address Java cannot read may still be read by the browser: judged by its look.
        url.trim().substringBefore(':', "").takeIf { it.isNotEmpty() && it.all { c -> c.isLetterOrDigit() || c in "+-." } }?.lowercase()
    }

    /** Whether [url] is a page that may be opened: https with a host (or exactly `about:blank`), no leading space or control character. */
    fun isAllowedPage(url: String): Boolean {
        if (url == BLANK) return true
        if (url.isEmpty() || url != url.trim() || url.any { it.isISOControl() }) return false
        val uri = try {
            URI(url)
        } catch (e: java.net.URISyntaxException) {
            return false
        }
        return uri.scheme?.lowercase() in loadable && !uri.host.isNullOrBlank()
    }

    /** Whether a frame inside the page (never the page itself) may load [url]: http or https, and never a callback. */
    fun isSubframeAllowed(url: String): Boolean = schemeOf(url) in setOf("http", "https")

    /**
     * What to do with a navigation to [url]. A dangerous scheme (or an address that is not one) is blocked without asking
     * the engine; otherwise [isCallback] (the engine's answer, true for the extension's callback) decides: a callback is
     * caught, any other https page loads, any other scheme (plain http too) is blocked; `about:blank` loads and is never asked.
     */
    fun decide(url: String, isCallback: (String) -> Boolean): Decision {
        if (url == BLANK) return Decision.ALLOW
        val scheme = schemeOf(url) ?: return Decision.BLOCK
        if (scheme in dangerous) return Decision.BLOCK
        if (isCallback(url)) return Decision.CALLBACK
        return if (isAllowedPage(url)) Decision.ALLOW else Decision.BLOCK
    }
}
