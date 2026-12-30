package com.stash.feature.sync

import com.stash.feature.sync.components.SchedulePart
import com.stash.feature.sync.components.scheduleParts
import com.stash.feature.sync.components.splitScheduleTemplate
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * Auto-sync's sentence ("Sync daily at 6:00 AM on Wi-Fi only") was three strings around the chips and is one now, so a
 * language can order it its own way. Each language that had the three keeps its own words, with the spaces around the chips.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class ScheduleSentenceTest {

    private fun sentence(qualifiers: String): String {
        RuntimeEnvironment.setQualifiers(qualifiers)
        return RuntimeEnvironment.getApplication().getString(R.string.sync_schedule_summary, "[days]", "[time]", "[net]")
    }

    @Test fun `every language says it in its own words`() {
        assertEquals("Sync [days] at [time] on [net]", sentence("en-rUS"))
        assertEquals("Synchronisieren [days] um [time] im [net]", sentence("de-rDE"))
        assertEquals("Sincronizar [days] a las [time] en [net]", sentence("es-rES"))
        assertEquals("Synchroniser [days] à [time] sur [net]", sentence("fr-rFR"))
        assertEquals("동기화 [days] 에서 [time] 에서 [net]", sentence("ko-rKR"))
        assertEquals("Sincronizar [days] às [time] na [net]", sentence("pt-rBR"))
        assertEquals("同步 [days] 在 [time] 使用 [net]", sentence("zh-rCN"))
    }

    @Test fun `the chips stand where the sentence puts them, and nothing of it is lost`() {
        val days = "\u0000DAYS\u0000"
        val time = "\u0000TIME\u0000"
        val net = "\u0000NET\u0000"
        assertEquals(listOf("Sync ", days, " at ", time, " on ", net), splitScheduleTemplate("Sync $days at $time on $net"))
        assertEquals(listOf(net, ", ", time, " ", days, "."), splitScheduleTemplate("$net, $time $days."))
    }

    /** Pixel 5, Dec 30: wrapped before "on", the second line stood in by a space. */
    @Test fun `no line can start with a space, and none of the spaces is lost`() {
        val days = "\u0000DAYS\u0000"
        val time = "\u0000TIME\u0000"
        val net = "\u0000NET\u0000"
        assertEquals(
            listOf(SchedulePart("Sync "), SchedulePart(days, " "), SchedulePart("at "), SchedulePart(time, " "), SchedulePart("on "), SchedulePart(net)),
            scheduleParts("Sync $days at $time on $net"),
        )
        // Only a space between two chips, and words that follow a chip with none.
        assertEquals(
            listOf(SchedulePart(days, " "), SchedulePart(time), SchedulePart(", "), SchedulePart(net)),
            scheduleParts("$days $time, $net"),
        )
    }
}
