package com.stash.feature.settings.components

import android.view.View
import android.webkit.WebView
import com.stash.core.ui.components.isTv

/** On a TV a sign-in page takes the remote's focus as it opens, or the arrows would stay on the buttons above it. */
internal fun WebView.takeRemoteFocusOnTv() {
    if (!context.isTv()) return
    isFocusable = true
    isFocusableInTouchMode = true
    post { requestFocus(View.FOCUS_DOWN) }
}
