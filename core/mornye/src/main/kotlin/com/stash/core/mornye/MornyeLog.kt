package com.stash.core.mornye

/**
 * What may be written to a log of the words an extension (or the engine on its behalf) wrote. An extension is someone
 * else's code: its failure text can carry a URL with a token in it, a cookie, a key. Nothing here is ever sent anywhere,
 * but logs are shared in bug reports, so the rule is the one Lokal keeps: no URLs, no grants, no cookies.
 */
object MornyeLog {
    private const val LIMIT = 160
    private val url = Regex("""(?i)\b[a-z][a-z0-9+.-]{1,20}://\S+""")
    private val longSecret = Regex("""[A-Za-z0-9_\-+/=.]{24,}""")
    private val control = Regex("""[\u0000-\u001f\u007f]+""")

    /**
     * [text] made safe to log: addresses and long token-like runs are replaced, line breaks and other control characters
     * become a space, and it is cut to a short length. Null and empty give an empty string.
     */
    fun safe(text: String?): String {
        if (text.isNullOrEmpty()) return ""
        val cleaned = text
            .replace(url, "<url>")
            .replace(longSecret, "<redacted>")
            .replace(control, " ")
            .trim()
        return if (cleaned.length <= LIMIT) cleaned else cleaned.take(LIMIT) + "..."
    }

    /** A trouble as a log line: its kind and its safe words, nothing it carries (no page address, no seconds' text). */
    fun safe(trouble: MornyeTrouble): String {
        val kind = when (trouble) {
            is MornyeTrouble.Failed -> "failed"
            is MornyeTrouble.Unavailable -> "unavailable"
            is MornyeTrouble.RateLimited -> "rate limited"
            is MornyeTrouble.Verify -> "needs verification"
            is MornyeTrouble.Missing -> "missing"
        }
        return "$kind: ${safe(trouble.message)}"
    }
}
