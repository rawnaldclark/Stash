package com.stash.core.addons

import com.google.common.truth.Truth.assertThat
import com.stash.core.addons.MornyeVerifyUrls.Decision
import org.junit.Test

/** What a verification page may load: http(s) pages only, on every navigation; the callback is caught, never loaded. */
class MornyeVerifyUrlsTest {
    private val never: (String) -> Boolean = { false }
    private val always: (String) -> Boolean = { true }

    @Test fun `http and https pages are allowed`() {
        assertThat(MornyeVerifyUrls.decide("https://verify.example.org/page?x=1", never)).isEqualTo(Decision.ALLOW)
        assertThat(MornyeVerifyUrls.decide("http://verify.example.org/", never)).isEqualTo(Decision.ALLOW)
        assertThat(MornyeVerifyUrls.decide("HTTPS://Verify.Example.org/", never)).isEqualTo(Decision.ALLOW)
    }

    @Test fun `intent file javascript content and custom schemes are blocked, on load and on every navigation`() {
        val refused = listOf(
            "intent://scan/#Intent;scheme=zxing;end",
            "file:///data/data/com.stash.app/databases/x",
            "javascript:alert(1)",
            "JavaScript:alert(1)",
            "content://com.stash.app.provider/x",
            "data:text/html,<script>1</script>",
            "about:blank#x",
            "blob:https://x.example/abc",
            "market://details?id=x",
            "android-app://com.other",
            "spotiflac://session-grant?code=1",
            "ftp://example.org/x",
            "",
            "not an address",
            "//example.org/x",
            "https://",
            "https:/nohost",
        )
        for (url in refused) assertThat(MornyeVerifyUrls.decide(url, never)).isEqualTo(Decision.BLOCK)
    }

    @Test fun `the extension's callback is caught before it loads, whatever its scheme`() {
        assertThat(MornyeVerifyUrls.decide("spotiflac://session-grant?code=abc", always)).isEqualTo(Decision.CALLBACK)
        assertThat(MornyeVerifyUrls.decide("https://service.example/cb?code=abc", always)).isEqualTo(Decision.CALLBACK)
        // Only the callback the engine names is caught: another custom address stays blocked.
        assertThat(MornyeVerifyUrls.decide("other://x", { it.startsWith("spotiflac://") })).isEqualTo(Decision.BLOCK)
    }

    @Test fun `a dangerous scheme is never even offered to the engine as a callback`() {
        val asked = mutableListOf<String>()
        for (url in listOf("intent://x#Intent;end", "file:///x", "javascript:1", "content://x")) {
            assertThat(MornyeVerifyUrls.decide(url) { asked += it; true }).isEqualTo(Decision.BLOCK)
        }
        assertThat(asked).isEmpty()
    }

    @Test fun `a page address must be clean to be opened`() {
        assertThat(MornyeVerifyUrls.isAllowedPage("https://verify.example.org/")).isTrue()
        assertThat(MornyeVerifyUrls.isAllowedPage(" https://verify.example.org/")).isFalse()
        assertThat(MornyeVerifyUrls.isAllowedPage("https://verify.example.org/\n")).isFalse()
        assertThat(MornyeVerifyUrls.isAllowedPage("javascript:alert(1)")).isFalse()
        assertThat(MornyeVerifyUrls.isAllowedPage("http://")).isFalse()
    }
}
