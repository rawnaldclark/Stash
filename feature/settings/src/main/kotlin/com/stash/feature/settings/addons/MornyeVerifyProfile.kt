package com.stash.feature.settings.addons

import android.webkit.WebView
import androidx.webkit.ProfileStore
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature

/**
 * A WebView profile of its own for a Mornye extension's page, so the page's cookies and storage live apart from the
 * app's other WebViews (Spotify, YouTube) and are thrown away with it. Only phones whose WebView has multi-profile
 * support get one; on the others the page uses the default profile, and nothing is wiped there (its cookie jar holds the
 * app's other sign-ins).
 */
internal object MornyeVerifyProfile {
    private const val NAME = "mornye-verify"

    private val supported: Boolean
        get() = WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)

    /**
     * Gives [webView] the page's own profile; call it before the WebView does anything else. A profile left over from
     * an earlier page (one that could not be deleted then) is deleted first, so every page starts empty. Returns whether
     * the page is isolated; false means the default profile is in use.
     */
    fun attach(webView: WebView): Boolean {
        if (!supported) return false
        return try {
            val store = ProfileStore.getInstance()
            if (NAME in store.allProfileNames) store.deleteProfile(NAME)
            store.getOrCreateProfile(NAME)
            WebViewCompat.setProfile(webView, NAME)
            true
        } catch (e: IllegalStateException) {
            // Still in use, or the WebView already started: the default profile, with nothing wiped.
            false
        }
    }

    /**
     * Deletes the page's profile, with its cookies and storage. Call it after the WebView is destroyed: a profile that a
     * WebView still uses cannot be deleted, and then it is deleted on the next open instead.
     */
    fun delete() {
        if (!supported) return
        try {
            ProfileStore.getInstance().deleteProfile(NAME)
        } catch (e: IllegalStateException) {
            // Still in use: [attach] deletes it before the next page.
        }
    }
}
