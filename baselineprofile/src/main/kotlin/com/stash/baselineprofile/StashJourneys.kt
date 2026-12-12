package com.stash.baselineprofile

import androidx.benchmark.macro.MacrobenchmarkScope
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.Configurator
import androidx.test.uiautomator.Direction
import androidx.test.uiautomator.UiObject2
import androidx.test.uiautomator.Until

/**
 * The app the journeys drive: the `targetAppId` instrumentation argument, else the benchmark build
 * (`-Pstash.benchmark=true`, com.stash.app.benchmark).
 */
internal val targetPackage: String
    get() = InstrumentationRegistry.getArguments().getString("targetAppId") ?: "com.stash.app.benchmark"

private const val WAIT_MS = 10_000L
private const val SETTLE_MS = 1_500L

/** The tab bar's tabs, by their label (every tab keeps its label in the semantics tree, shown or not). */
internal val TABS = listOf("Home", "Library", "Search", "Sync", "Settings")

/**
 * Cold start to Home: Home is up when its tab bar is and its list has something to scroll.
 * The app's endless ticker keeps the screen busy, so nothing here waits for "idle": UiAutomator's own wait before each
 * find and click (10 s by default) is turned off, or every step would sit out the whole of it.
 */
internal fun MacrobenchmarkScope.startToHome() {
    Configurator.getInstance().waitForIdleTimeout = 0L
    pressHome()
    startActivityAndWait()
    device.wait(Until.hasObject(By.text("Home")), WAIT_MS)
    device.wait(Until.hasObject(By.scrollable(true)), WAIT_MS)
}

/** Home's list down and back up, a fling at a time. */
internal fun MacrobenchmarkScope.scrollHome() {
    val list = device.findObject(By.scrollable(true)) ?: return
    list.setGestureMarginPercentage(0.2f)
    repeat(4) { list.fling(Direction.DOWN) }
    repeat(4) { list.fling(Direction.UP) }
}

/** Every tab in turn, then Home again. */
internal fun MacrobenchmarkScope.switchTabs() {
    for (tab in TABS.drop(1) + TABS.first()) {
        openTab(tab)
        Thread.sleep(SETTLE_MS)
    }
}

internal fun MacrobenchmarkScope.openTab(label: String) {
    tabBarItem(label)?.click()
    device.waitForIdleQuietly()
}

/**
 * Library, its Playlists, the first playlist, scrolled; then back to Library. Skipped quietly where the library has
 * no playlist to open (a fresh install), so a profile can still be recorded.
 */
internal fun MacrobenchmarkScope.openLibraryPlaylist() {
    openTab("Library")
    device.findObject(By.text("Playlists"))?.click()
    Thread.sleep(SETTLE_MS)
    val list = device.wait(Until.findObject(By.scrollable(true)), WAIT_MS) ?: return
    // The first card under the chips row: the first clickable inside the list.
    val first = list.findObjects(By.clickable(true)).firstOrNull { it.visibleBounds.height() > 100 } ?: return
    first.click()
    Thread.sleep(SETTLE_MS)
    device.wait(Until.findObject(By.scrollable(true)), WAIT_MS)?.let { tracks ->
        tracks.setGestureMarginPercentage(0.2f)
        repeat(3) { tracks.fling(Direction.DOWN) }
        repeat(3) { tracks.fling(Direction.UP) }
    }
    device.pressBack()
    Thread.sleep(SETTLE_MS)
}

/**
 * Library, its Artists, the first artist's page, scrolled; then back. The page's first composition held one frame for
 * ~180 ms on a Pixel 5 (2026-12-12), the kind of cold code a Baseline Profile compiles ahead. Skipped quietly where
 * the library has no artist.
 */
internal fun MacrobenchmarkScope.openArtistPage() {
    openTab("Library")
    device.findObject(By.text("Artists"))?.click() ?: return
    Thread.sleep(SETTLE_MS)
    val list = device.wait(Until.findObject(By.scrollable(true)), WAIT_MS) ?: return
    val first = list.findObjects(By.clickable(true)).firstOrNull { it.visibleBounds.height() > 100 } ?: return
    first.click()
    Thread.sleep(SETTLE_MS)
    device.wait(Until.findObject(By.scrollable(true)), WAIT_MS)?.let { page ->
        page.setGestureMarginPercentage(0.2f)
        repeat(2) { page.fling(Direction.DOWN) }
        repeat(2) { page.fling(Direction.UP) }
    }
    device.pressBack()
    Thread.sleep(SETTLE_MS)
}

/**
 * Now Playing from the mini player (a restored queue shows it at start), then closed again with Back. Nothing
 * plays: opening the player doesn't start the song.
 */
internal fun MacrobenchmarkScope.openNowPlaying() {
    openTab("Home")
    val mini = miniPlayer() ?: return
    mini.click()
    Thread.sleep(SETTLE_MS * 2)
    device.pressBack()
    Thread.sleep(SETTLE_MS)
}

/** A tab of the tab bar: the selectable in the bottom eighth of the screen whose merged label is [label]. */
private fun MacrobenchmarkScope.tabBarItem(label: String): UiObject2? {
    val bottom = device.displayHeight * 7 / 8
    return device.findObjects(By.text(label)).firstOrNull { it.visibleBounds.centerY() > bottom }
        ?: device.findObjects(By.desc(label)).firstOrNull { it.visibleBounds.centerY() > bottom }
}

/** The mini player: the wide clickable sitting just above the tab bar. */
private fun MacrobenchmarkScope.miniPlayer(): UiObject2? {
    val tabTop = tabBarItem("Home")?.visibleBounds?.top ?: return null
    return device.findObjects(By.clickable(true)).firstOrNull { o ->
        val b = o.visibleBounds
        b.bottom in (tabTop - 40)..(tabTop + 10) && b.width() > device.displayWidth / 2 && b.height() in 100..400
    }
}

private fun androidx.test.uiautomator.UiDevice.waitForIdleQuietly() = waitForIdle(SETTLE_MS)
