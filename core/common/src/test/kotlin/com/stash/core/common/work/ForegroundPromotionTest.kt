package com.stash.core.common.work

import android.app.ActivityManager.RunningAppProcessInfo
import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertThrows
import org.junit.Test

/** #1109: a job off screen never starts WorkManager's foreground service; once in, it keeps its notification up to date. */
class ForegroundPromotionTest {

    private val shown = mutableListOf<String>()
    private val record: suspend (String) -> Unit = { shown += it }

    @Test
    fun `off screen a job that is not in the foreground stays a plain job`() = runTest {
        val promotion = ForegroundPromotion(mayPromote = { false })

        assertThat(promotion.show("starting", record)).isFalse()
        assertThat(promotion.show("1 of 3", record)).isFalse()

        assertThat(shown).isEmpty()
        assertThat(promotion.promoted).isFalse()
    }

    @Test
    fun `on screen the job goes in the foreground`() = runTest {
        val promotion = ForegroundPromotion(mayPromote = { true })

        assertThat(promotion.show("starting", record)).isTrue()

        assertThat(shown).containsExactly("starting")
        assertThat(promotion.promoted).isTrue()
    }

    @Test
    fun `once in the foreground, updates go on after the app leaves the screen`() = runTest {
        var onScreen = true
        val promotion = ForegroundPromotion(mayPromote = { onScreen })
        promotion.show("starting", record)

        onScreen = false
        assertThat(promotion.show("2 of 3", record)).isTrue()

        assertThat(shown).containsExactly("starting", "2 of 3").inOrder()
    }

    @Test
    fun `a job that starts off screen goes in the foreground when the app comes back`() = runTest {
        var onScreen = false
        val promotion = ForegroundPromotion(mayPromote = { onScreen })
        promotion.show("starting", record)

        onScreen = true
        assertThat(promotion.show("1 of 3", record)).isTrue()

        assertThat(shown).containsExactly("1 of 3")
    }

    @Test
    fun `a refused promotion is no error and leaves the job out of the foreground`() = runTest {
        val promotion = ForegroundPromotion(mayPromote = { true })

        val result = promotion.show("starting") { throw IllegalStateException("not allowed") }

        assertThat(result).isFalse()
        assertThat(promotion.promoted).isFalse()
    }

    @Test
    fun `a refused promotion is not asked for again in the same run`() = runTest {
        val promotion = ForegroundPromotion(mayPromote = { true })
        promotion.show("starting") { throw IllegalStateException("not allowed") }

        assertThat(promotion.show("1 of 3", record)).isFalse()

        assertThat(shown).isEmpty()
    }

    @Test
    fun `a refused update keeps a promoted job in the foreground`() = runTest {
        val promotion = ForegroundPromotion(mayPromote = { true })
        promotion.show("starting", record)

        val result = promotion.show("1 of 3") { throw IllegalStateException("work finished") }

        assertThat(result).isTrue()
        assertThat(promotion.promoted).isTrue()
    }

    @Test
    fun `cancellation goes through`() {
        val promotion = ForegroundPromotion(mayPromote = { true })

        assertThrows(CancellationException::class.java) {
            kotlinx.coroutines.runBlocking { promotion.show("starting") { throw CancellationException("stopped") } }
        }
    }

    @Test
    fun `only a process at the top counts as on screen`() {
        assertThat(importanceIsOnScreen(RunningAppProcessInfo.IMPORTANCE_FOREGROUND)).isTrue()
        // Casting or playing with the screen off: the playback service holds the process here.
        assertThat(importanceIsOnScreen(RunningAppProcessInfo.IMPORTANCE_FOREGROUND_SERVICE)).isFalse()
        assertThat(importanceIsOnScreen(RunningAppProcessInfo.IMPORTANCE_VISIBLE)).isFalse()
        assertThat(importanceIsOnScreen(RunningAppProcessInfo.IMPORTANCE_CACHED)).isFalse()
    }
}
