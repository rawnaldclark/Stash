package com.stash.core.ui.components

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.BottomSheetDefaults
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.SheetState
import androidx.compose.material3.SheetValue
import androidx.compose.material3.contentColorFor
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.unit.Velocity
import android.os.Build
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ModalBottomSheetProperties
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.window.DialogWindowProvider
import androidx.activity.compose.BackHandler
import androidx.compose.runtime.rememberCoroutineScope
import kotlinx.coroutines.launch

/**
 * A ModalBottomSheet's window properties with its status and navigation bars following the sheet's
 * own [containerColor]: light bars (dark icons, a light navigation bar scrim) on a light sheet, dark
 * ones on a dark sheet. For a sheet on the app's elevatedSurface, which isn't one of the scheme's
 * sheet surfaces.
 *
 * Material3 (1.4) sets the sheet window's bars from the sheet's contentColor, and for a container
 * outside the scheme that is [androidx.compose.material3.contentColorFor]'s pick. The dark themes'
 * elevatedSurface is their surfaceVariant, so the pick is onSurfaceVariant: a grey (#A0A0B8) under
 * Material's 0.5 luminance cut, so "dark", so light bars on a dark sheet. With 3-button navigation
 * that drew a white strip under Now Playing's sheets, where Library's Sort & filter (the default
 * container, whose content colour is onSurface) has a black one; and dark status icons.
 */
@OptIn(ExperimentalMaterial3Api::class)
fun sheetBarsFollow(containerColor: Color): ModalBottomSheetProperties {
    val light = lightBarsOn(containerColor)
    return ModalBottomSheetProperties(isAppearanceLightStatusBars = light, isAppearanceLightNavigationBars = light)
}

/** A sheet of [containerColor] takes light bars: it is light, by Material's own cut (luminance over 0.5). */
internal fun lightBarsOn(containerColor: Color): Boolean = containerColor.luminance() > 0.5f

/**
 * Call first inside a ModalBottomSheet's content: the sheet's own colour under the navigation bar, with no system scrim
 * over it.
 *
 * With 3-button navigation Android lays a translucent scrim over a see-through navigation bar so its buttons stay
 * readable: near-white with light bars, dark with dark ones. Under a light sheet that was a white strip below a lavender
 * sheet (#814, the update sheet in the light theme; the dark one came out a shade off too). [sheetBarsFollow] already
 * picks buttons that read on the sheet's colour, so the scrim isn't needed. Gesture navigation draws no scrim either way.
 */
@Composable
fun SheetNavigationBarUnscrimmed() {
    val view = LocalView.current
    DisposableEffect(view) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val window = generateSequence(view.parent) { it.parent }.filterIsInstance<DialogWindowProvider>().firstOrNull()?.window
            window?.isNavigationBarContrastEnforced = false
        }
        onDispose { }
    }
}

/**
 * Material's ModalBottomSheet, kept clear of the status bar.
 *
 * Material pads a sheet's content for the status bar only while the sheet overlaps it, by how much it overlaps. That makes
 * the sheet's height depend on where it sits, and a sheet whose content is a little shorter than the screen (by less than the
 * status bar) has no height it can rest at: dragged up it jumps between two places (#1034, a realme GT 6T; any phone at the
 * wrong font or display size). Here the room for the status bar is outside the sheet, always, so its height is its content's.
 * Every sheet in the app is this one ([SheetsAreStashSheetsTest]).
 *
 * Flicking on at the end of its list doesn't close it ([ListEndFling]).
 *
 * [tvScrolls]: a TV's screen is lower than a phone's (540 dp), and what a menu can't show there, a remote can't reach. True
 * for a sheet with no scrolling of its own; one that has some would be measured without end inside this.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun StashModalBottomSheet(
    onDismissRequest: () -> Unit,
    modifier: Modifier = Modifier,
    sheetState: SheetState = rememberModalBottomSheetState(
        skipPartiallyExpanded = isTv(),
    ),
    shape: Shape = BottomSheetDefaults.ExpandedShape,
    containerColor: Color = BottomSheetDefaults.ContainerColor,
    contentColor: Color = contentColorFor(containerColor),
    dragHandle: @Composable (() -> Unit)? = { BottomSheetDefaults.DragHandle() },
    properties: ModalBottomSheetProperties = ModalBottomSheetProperties(),
    tvScrolls: Boolean = false,
    content: @Composable ColumnScope.() -> Unit,
) {
    val isTv = isTv()
    // When a caller supplies a partially-expanded state, open it fully once on TV.
    // Do not re-expand on Back: callers still own dismissal and the SheetState.
    var openedFully by remember(sheetState) { mutableStateOf(false) }
    LaunchedEffect(isTv, sheetState.currentValue) {
        if (isTv && !openedFully && sheetState.currentValue == SheetValue.PartiallyExpanded) {
            openedFully = true
            sheetState.expand()
        } else if (sheetState.currentValue == SheetValue.Expanded) {
            openedFully = true
        }
    }
    ModalBottomSheet(
        sheetMaxWidth = if (isTv) 840.dp else 640.dp,
        sheetGesturesEnabled = !isTv,
        onDismissRequest = onDismissRequest,
        modifier = modifier.windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top)).tvOkKeys(),
        sheetState = sheetState,
        shape = shape,
        containerColor = containerColor,
        contentColor = contentColor,
        dragHandle = if (isTv) null else dragHandle,
        contentWindowInsets = { WindowInsets.safeDrawing.only(WindowInsetsSides.Bottom) },
        properties = properties,
    ) {
        // Material's Back only takes a tall open sheet down to half its height, where a remote has nothing to do.
        val scope = rememberCoroutineScope()
        BackHandler(
            enabled = isTv && properties.shouldDismissOnBackPress &&
                sheetState.currentValue == SheetValue.Expanded && sheetState.hasPartiallyExpandedState,
        ) {
            scope.launch { sheetState.hide() }.invokeOnCompletion { onDismissRequest() }
        }
        Column(
            Modifier.fillMaxWidth().nestedScroll(ListEndFling)
                .then(if (isTv && tvScrolls) Modifier.verticalScroll(rememberScrollState()) else Modifier)
                // No drag handle for a remote; the room it takes above the title stays.
                .padding(top = if (isTv && dragHandle != null) 20.dp else 0.dp),
            content = content,
        )
    }
}

/**
 * Takes what is left of an upward fling once a sheet's list has reached its end, before the sheet gets it.
 *
 * Material (1.4) hands that speed to the sheet, which has nowhere higher to go: it flies above its place and springs back.
 * A second fling while it is up there closes it: with no resting place above it, the sheet picks the first one on its list,
 * which is "hidden". So flicking on at the end of Up next closed Up next (Pixel 5, Dec 30). A downward fling still goes to
 * the sheet, and so does an upward one while the sheet is below its place: that one it takes before the list does.
 */
internal object ListEndFling : NestedScrollConnection {
    override suspend fun onPostFling(consumed: Velocity, available: Velocity): Velocity =
        if (available.y < 0f) Velocity(0f, available.y) else Velocity.Zero
}

/**
 * A menu's sheet: a song's options ([TrackOptionsSheet]), a playlist's, a mix's. Open, it shows every row, the last one above
 * the navigation bar, and it scrolls where they don't all fit (landscape, a large font).
 *
 * Material's default stops halfway up the screen first when the content is taller than half of it. That left a menu's last
 * rows below the screen's edge until dragged up, and with 3-button navigation the one at the edge ("Remove download", on a
 * Pixel 5) under the buttons.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun StashMenuSheet(
    onDismissRequest: () -> Unit,
    containerColor: Color = BottomSheetDefaults.ContainerColor,
    contentColor: Color = contentColorFor(containerColor),
    properties: ModalBottomSheetProperties = ModalBottomSheetProperties(),
    content: @Composable ColumnScope.() -> Unit,
) {
    StashModalBottomSheet(
        onDismissRequest = onDismissRequest,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = containerColor,
        contentColor = contentColor,
        properties = properties,
    ) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()), content = content)
    }
}
