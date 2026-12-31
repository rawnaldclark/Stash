package com.stash.feature.nowplaying.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.testTag
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.stash.core.ui.components.tvFocusRingAround
import com.stash.feature.nowplaying.R

/** Up to this many pages the indicator is a row of dots; past it, a slim track with the page's place on it. */
private const val MAX_DOTS = 10

/** The page indicator, for tests: it says nothing to TalkBack. */
internal const val PAGE_INDICATOR_TAG = "pageIndicator"

/** How far below the art's edge the Discogs credit sits: in the gap above the title. */
internal val CreditDrop = 14.dp

/**
 * The back of the album held in the hand: its cover and then the pages inside (booklet, gatefold
 * panels, inner sleeve), turned with a sideways swipe in the art's own place; two fingers lift a
 * page off the art to the whole screen ([LiftablePage], drawn by each page). A tap still turns
 * the cover back over, and double-tapping a side still seeks: those are the art's
 * ([SwipeableArt]), which takes the song swipe away while the back is up.
 *
 * Where the reader is shows just under the art, in the gap above the title (at least 16dp:
 * `GapArtMin`), never over a scan; beside it, the credit a page from Discogs asks for.
 *
 * @param pageCount The back cover plus the pages inside (1: the back alone).
 * @param credit Page [index]'s Discogs page when its image comes from Discogs, else null.
 * @param initialPage The page it opens on.
 * @param page Draws page [index]: 0 is the back cover.
 */
@Composable
internal fun AlbumPackage(
    pageCount: Int,
    modifier: Modifier = Modifier,
    credit: (index: Int) -> String? = { null },
    initialPage: Int = 0,
    page: @Composable (index: Int) -> Unit,
) {
    val pagerState = rememberPagerState(initialPage = initialPage.coerceIn(0, (pageCount - 1).coerceAtLeast(0))) { pageCount }
    // Turned over on a page the cycle was showing: the back opens on it.
    androidx.compose.runtime.LaunchedEffect(initialPage) {
        pagerState.scrollToPage(initialPage.coerceIn(0, (pageCount - 1).coerceAtLeast(0)))
    }
    Box(modifier = modifier.fillMaxSize()) {
        HorizontalPager(
            state = pagerState,
            pageSpacing = 24.dp,
            // The neighbouring pages load before they are swiped to.
            beyondViewportPageCount = 1,
            modifier = Modifier.fillMaxSize(),
        ) { index ->
            page(index)
        }
        // A page half swiped in shows its picture too, so its credit is up from the first of it.
        val discogs by remember(pagerState, credit, pageCount) {
            derivedStateOf {
                val current = pagerState.currentPage
                val offset = pagerState.currentPageOffsetFraction
                val beside = if (offset > 0f) current + 1 else if (offset < 0f) current - 1 else current
                credit(current) ?: beside.takeIf { it in 0 until pageCount }?.let(credit)
            }
        }
        UnderArt(
            indicator = { if (pageCount > 1) PageIndicator(count = pageCount, current = pagerState.currentPage) },
            credit = { discogs?.let { DiscogsCredit(it) } },
            modifier = Modifier.align(Alignment.BottomCenter),
        )
    }
}

/**
 * What hangs from the art's bottom edge into the gap above the title: the page [indicator] in the middle, or at the start
 * while a [credit] takes the end. Where the two don't fit beside each other (large text, a small cover, many pages) the
 * credit stays, since Discogs' terms ask for it, and the indicator gives way.
 */
@Composable
private fun UnderArt(indicator: @Composable () -> Unit, credit: @Composable () -> Unit, modifier: Modifier = Modifier) {
    Layout(contents = listOf(indicator, credit), modifier = modifier.fillMaxWidth()) { (indicators, credits), constraints ->
        val loose = constraints.copy(minWidth = 0, minHeight = 0)
        val width = constraints.maxWidth
        val dots = indicators.firstOrNull()?.measure(loose)
        val line = credits.firstOrNull()?.measure(loose)
        val inset = 4.dp.roundToPx()
        val both = dots != null && line != null && inset + dots.width + 8.dp.roundToPx() + line.width <= width
        layout(width, 0) {
            if (dots != null && (line == null || both)) {
                dots.placeRelative(if (both) inset else (width - dots.width) / 2, 10.dp.roundToPx() - dots.height)
            }
            line?.placeRelative(if (both) width - line.width else (width - line.width) / 2, CreditDrop.roundToPx() - line.height)
        }
    }
}

/**
 * "Data provided by Discogs", linked to the Discogs [page] the images come from: the attribution
 * Discogs' API terms ask for wherever its images are shown. Quiet, in the Now Playing ink.
 *
 * It grows with the phone's text size up to [maxSize]: the gap under the art doesn't grow, and at the largest text size
 * the line broke in two over the picture and the page dots (2026-12-30).
 */
@Composable
internal fun DiscogsCredit(page: String, modifier: Modifier = Modifier, maxSize: Dp = 13.dp) {
    val uriHandler = LocalUriHandler.current
    val size = with(LocalDensity.current) { 10.sp.toDp().coerceAtMost(maxSize) }
    Text(
        text = stringResource(R.string.np_discogs_credit),
        style = with(LocalDensity.current) {
            MaterialTheme.typography.labelSmall.copy(fontSize = size.toSp(), lineHeight = (size * 1.2f).toSp())
        },
        color = npInk().copy(alpha = 0.6f),
        textDecoration = TextDecoration.Underline,
        modifier = modifier
            .tvFocusRingAround()
            .clickable { runCatching { uriHandler.openUri(page) } }
            .padding(horizontal = 4.dp, vertical = 2.dp),
    )
}

/**
 * Where the reader is among [count] pages: dots up to [MAX_DOTS], else a slim track with the
 * page's place on it. In the Now Playing ink, quiet. Hidden from TalkBack: each page says its own
 * number.
 */
@Composable
private fun PageIndicator(count: Int, current: Int, modifier: Modifier = Modifier) {
    val ink = npInk()
    if (count <= MAX_DOTS) {
        Row(
            modifier = modifier.clearAndSetSemantics { testTag = PAGE_INDICATOR_TAG },
            horizontalArrangement = Arrangement.spacedBy(7.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            repeat(count) { i ->
                Box(
                    modifier = Modifier
                        .size(6.dp)
                        .background(ink.copy(alpha = if (i == current) 0.9f else 0.3f), CircleShape),
                )
            }
        }
    } else {
        val track = 72.dp
        val thumb = (track / count).coerceAtLeast(8.dp)
        Box(
            modifier = modifier
                .clearAndSetSemantics { testTag = PAGE_INDICATOR_TAG }
                .width(track)
                .height(4.dp)
                .background(ink.copy(alpha = 0.25f), RoundedCornerShape(50)),
        ) {
            Box(
                modifier = Modifier
                    .offset(x = (track - thumb) * (current.toFloat() / (count - 1)))
                    .width(thumb)
                    .height(4.dp)
                    .background(ink.copy(alpha = 0.9f), RoundedCornerShape(50)),
            )
        }
    }
}
