package com.stash.feature.settings.components

import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.mapLatest

/**
 * How long the bar stays after a page finishes, for the next page of the chain to start. A sign-in is a chain of
 * pages: Google's runs through several redirects (sign-in, SetSID, back to YouTube), each a start and a finish
 * a few hundred milliseconds apart.
 */
internal const val SIGN_IN_LOADING_SETTLE_MS = 500L

/** The bar's test tag. */
internal const val SIGN_IN_LOADING_TAG = "sign_in_loading"

/** The test tag of a sign-in page's WebView (its AndroidView). */
internal const val SIGN_IN_PAGE_TAG = "sign_in_page"

/**
 * Whether the loading bar shows, from whether a page is loading: on at once when one starts, off only once loading
 * has stayed finished for [settleMillis]. A start inside that time keeps it on, so a redirect chain shows one bar.
 */
@OptIn(ExperimentalCoroutinesApi::class)
internal fun Flow<Boolean>.settledLoading(settleMillis: Long = SIGN_IN_LOADING_SETTLE_MS): Flow<Boolean> =
    mapLatest { loading ->
        if (!loading) delay(settleMillis)
        loading
    }.distinctUntilChanged()

/**
 * The sign-in pages' loading bar, drawn OVER the top edge of the page (the WebView's box), right under the top bar.
 * It used to sit in the column above the page: each page start put it in and each finish took it out, so the
 * WebView was moved and resized by the bar's height twice per page, many times over through Google's redirects.
 * Here the page keeps its size and place, and the bar ([settledLoading]) stays on through a chain.
 */
@Composable
internal fun BoxScope.SignInLoadingBar(loading: Boolean) {
    val latest by rememberUpdatedState(loading)
    val shown by remember { snapshotFlow { latest }.settledLoading() }.collectAsState(initial = loading)
    if (shown) {
        LinearProgressIndicator(
            modifier = Modifier
                .align(Alignment.TopCenter)
                .fillMaxWidth()
                .testTag(SIGN_IN_LOADING_TAG),
            color = MaterialTheme.colorScheme.primary,
        )
    }
}
