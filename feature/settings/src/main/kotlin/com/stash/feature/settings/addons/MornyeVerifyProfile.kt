package com.stash.feature.settings.addons

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.webkit.WebView
import androidx.webkit.ProfileStore
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature

/**
 * A WebView profile of its own for a Mornye extension's page, so the page's cookies and storage live apart from the
 * app's other WebViews (Spotify, YouTube). One profile serves the whole process: WebView cannot unload a profile until
 * the process ends, so it is emptied ([wipe]) when a page is done, not deleted. A profile left on disk by an earlier run
 * is deleted the first time it is used. Only phones whose WebView has multi-profile support get one; on the others the
 * page uses the default profile, and nothing is wiped there (its cookie jar holds the app's other sign-ins).
 */
internal object MornyeVerifyProfile {
    private const val NAME = "mornye-verify"

    private val supported: Boolean
        get() = WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)

    /**
     * Gives [webView] the page's own profile; call it before the WebView does anything else. A profile left on disk by an
     * earlier run is deleted first; one already loaded in this process cannot be (the delete throws) and is reused, so a
     * second page, or the same page after a rotation, keeps using the isolated profile. Returns whether the page is
     * isolated; false means the default profile is in use.
     */
    fun attach(webView: WebView): Boolean {
        if (!supported) return false
        try {
            val store = ProfileStore.getInstance()
            if (NAME in store.allProfileNames) store.deleteProfile(NAME)
        } catch (e: IllegalStateException) {
            // Already loaded in this process: reused as it is.
        }
        return try {
            WebViewCompat.setProfile(webView, NAME)
            true
        } catch (e: IllegalStateException) {
            // The WebView already started: the default profile, with nothing wiped.
            false
        }
    }

    /**
     * Empties the page's profile (its cookies and storage), after the WebView is destroyed. Only the profile's own
     * managers are used, never the app-wide ones, which belong to the default profile. Skipped while [context]'s activity
     * is only changing configuration (a rotation, dark mode): the page comes straight back and must keep its sign-in.
     */
    fun wipe(context: Context) {
        if (!supported || activityOf(context)?.isChangingConfigurations == true) return
        try {
            ProfileStore.getInstance().getProfile(NAME)?.let { profile ->
                profile.cookieManager.removeAllCookies(null)
                profile.webStorage.deleteAllData()
            }
        } catch (e: IllegalStateException) {
            // The profile is gone or not usable: nothing to empty.
        }
    }

    private fun activityOf(context: Context): Activity? {
        var c: Context? = context
        while (c is ContextWrapper) {
            if (c is Activity) return c
            c = c.baseContext
        }
        return null
    }
}
