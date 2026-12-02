package com.stash.feature.settings.addons

import android.webkit.WebView
import androidx.test.platform.app.InstrumentationRegistry
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Test

/** The verify page keeps its own profile for every WebView of the process, the second page and a rotated one too. */
class MornyeVerifyProfileAndroidTest {
    @Test fun twoSuccessiveWebViewsBothUseTheIsolatedProfile() {
        assumeTrue(WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE))
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val names = mutableListOf<String>()
        repeat(2) {
            instrumentation.runOnMainSync {
                val webView = WebView(instrumentation.targetContext)
                MornyeVerifyProfile.attach(webView)
                names += WebViewCompat.getProfile(webView).name
                webView.destroy()
                MornyeVerifyProfile.wipe(instrumentation.targetContext)
            }
        }
        assertEquals(listOf("mornye-verify", "mornye-verify"), names)
    }
}
