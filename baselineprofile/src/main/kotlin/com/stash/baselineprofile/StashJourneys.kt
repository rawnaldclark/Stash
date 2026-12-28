package com.stash.baselineprofile

import android.util.Log
import androidx.benchmark.macro.MacrobenchmarkScope
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.Configurator
import androidx.test.uiautomator.UiObject2
import androidx.test.uiautomator.Until

/**
 * The app the journeys drive: the `targetAppId` instrumentation argument, else the benchmark build
 * (`-Pstash.benchmark=true`, com.stash.app.benchmark).
 */
internal val targetPackage: String
    get() = InstrumentationRegistry.getArguments().getString("targetAppId") ?: "com.stash.app.benchmark"

private const val TAG = "StashJourneys"
private const val WAIT_MS = 10_000L
private const val SETTLE_MS = 1_500L

/** The tab bar's tabs, left to right. */
internal val TABS = listOf("Home", "Library", "Search", "Radio", "Sync", "Settings")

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
    repeat(4) { flingScreen(down = true) }
    repeat(4) { flingScreen(down = false) }
}

/** Every tab in turn, then Home again. */
internal fun MacrobenchmarkScope.switchTabs() {
    for (tab in TABS.drop(1) + TABS.first()) {
        openTab(tab)
        Thread.sleep(SETTLE_MS)
    }
}

/**
 * A tab, tapped by its place: the bar's tabs share its width equally. Not found by label: only the open tab's
 * label is drawn (UiAutomator doesn't see a transparent one), and the screen redraws all the time, so a found object
 * often goes stale before it is tapped.
 */
internal fun MacrobenchmarkScope.openTab(label: String) {
    val i = TABS.indexOf(label)
    device.click(device.displayWidth * (2 * i + 1) / (2 * TABS.size), tabBarY())
    device.waitForIdleQuietly()
}

/**
 * Where to tap the tab bar: the height of the open tab's label, read once (at the start, Home is open), else where the
 * bar sits on a Pixel 5 (2,120 of 2,340 px).
 */
private fun MacrobenchmarkScope.tabBarY(): Int {
    barY?.let { return it }
    val bottom = device.displayHeight * 7 / 8
    val found = runCatching {
        TABS.firstNotNullOfOrNull { label ->
            device.findObjects(By.text(label)).map { it.visibleBounds.centerY() }.firstOrNull { it > bottom }
        }
    }.getOrNull()
    Log.d(TAG, "tab bar at y=${found ?: "(not found)"}")
    return (found ?: (device.displayHeight * 906 / 1000)).also { if (found != null) barY = it }
}

private var barY: Int? = null

/** Runs one journey; a screen that changed under it (a stale object, a missing view) ends that journey, not the run. */
internal inline fun MacrobenchmarkScope.journey(name: String, block: MacrobenchmarkScope.() -> Unit) {
    runCatching { block() }.onFailure { Log.w(TAG, "journey $name cut short: $it") }
}

/**
 * Library, its Playlists, the first playlist, scrolled; then back to Library. Skipped quietly where the library has
 * no playlist to open (a fresh install), so a profile can still be recorded.
 */
internal fun MacrobenchmarkScope.openLibraryPlaylist() {
    openTab("Library")
    device.findObject(By.text("Playlists"))?.click() ?: return
    Thread.sleep(SETTLE_MS)
    val list = device.wait(Until.findObject(By.scrollable(true)), WAIT_MS) ?: return
    // The first card under the chips row: the first clickable inside the list.
    if (!clickFirstCard(list)) return
    Thread.sleep(SETTLE_MS)
    repeat(3) { flingScreen(down = true) }
    repeat(3) { flingScreen(down = false) }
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
    if (!clickFirstCard(list)) return
    Thread.sleep(SETTLE_MS)
    repeat(2) { flingScreen(down = true) }
    repeat(2) { flingScreen(down = false) }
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
    if (runCatching { mini.click() }.isFailure) return
    Thread.sleep(SETTLE_MS * 2)
    device.pressBack()
    Thread.sleep(SETTLE_MS)
}

/** The mini player: the wide clickable whose bottom sits within an eighth of the screen above the tab bar. */
private fun MacrobenchmarkScope.miniPlayer(): UiObject2? {
    val barY = tabBarY()
    return device.findObjects(By.clickable(true)).firstOrNull { o ->
        val b = o.visibleBounds
        b.bottom in (barY - device.displayHeight / 8)..barY && b.width() > device.displayWidth / 2 && b.height() in 100..400
    }
}

private fun androidx.test.uiautomator.UiDevice.waitForIdleQuietly() = waitForIdle(SETTLE_MS)

/**
 * A fling on the middle of the screen, above the mini player: [down] scrolls the content down. By coordinates, not on a
 * found list: Home's list is replaced as its content comes in, and a found object then goes stale under the fling.
 */
private fun MacrobenchmarkScope.flingScreen(down: Boolean) {
    val x = device.displayWidth / 2
    val top = device.displayHeight / 4
    val bottom = device.displayHeight * 5 / 8
    if (down) device.swipe(x, bottom, x, top, FLING_STEPS) else device.swipe(x, top, x, bottom, FLING_STEPS)
    Thread.sleep(FLING_PAUSE_MS)
}

/** Clicks the first card (a clickable taller than a chip) in [list]; false when there is none or it went stale. */
private fun clickFirstCard(list: UiObject2): Boolean = runCatching {
    val first = list.findObjects(By.clickable(true)).firstOrNull { it.visibleBounds.height() > 100 } ?: return false
    first.click()
}.isSuccess

/** About 5 ms a step: a quick swipe, which the list takes as a fling. */
private const val FLING_STEPS = 8
private const val FLING_PAUSE_MS = 500L
