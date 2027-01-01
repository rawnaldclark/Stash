package com.stash.feature.home

import com.google.common.truth.Truth.assertThat
import com.stash.core.data.tipjar.TickerAnnouncement
import org.junit.Test

class TickerTapeTest {

    private fun shoutouts(n: Int) = (1..n).map {
        TickerSegment.Shoutout(name = "S$it", amount = "$$it", message = "m$it")
    }

    @Test
    fun `the tape reads name, amount, message, each voice followed by an interpunct`() {
        val pieces = tickerPieces(
            listOf(
                TickerSegment.Shoutout("Ann", "$5", "Love it"),
                TickerSegment.Shoutout("Bo", "$3", " "),
                TickerSegment.Announcement("Buy music"),
            ),
        )
        assertThat(pieces.joinToString("") { it.text })
            .isEqualTo("Ann · $5  “Love it”    ·    Bo · $3    ·    Buy music    ·    ")
        assertThat(pieces.map { it.ink }).containsExactly(
            TickerInk.NAME, TickerInk.MESSAGE, TickerInk.SEPARATOR,
            TickerInk.NAME, TickerInk.SEPARATOR,
            TickerInk.ANNOUNCEMENT, TickerInk.SEPARATOR,
        ).inOrder()
    }

    private fun kinds(tape: List<TickerSegment>) =
        tape.map { if (it is TickerSegment.Announcement) it.text else "s" }

    @Test
    fun `announcement lands after every third supporter, cycling`() {
        val tape = buildTickerSegments(
            shoutouts(9),
            announcements = listOf("A", "B", "C"),
            every = 3,
        )
        assertThat(kinds(tape))
            .containsExactly("s", "s", "s", "A", "s", "s", "s", "B", "s", "s", "s", "C")
            .inOrder()
    }

    @Test
    fun `nine supporters and two lines give each line twice, spread evenly`() {
        // The owner's report: three slots used to read mission, Bandcamp, mission, and the last
        // mission met the first one again at the wrap. A second round evens it out.
        val tape = buildTickerSegments(shoutouts(9), announcements = listOf("M", "B"), every = 3)
        assertThat(kinds(tape))
            .containsExactly("s", "s", "M", "s", "s", "B", "s", "s", "M", "s", "s", "s", "B")
            .inOrder()
    }

    @Test
    fun `a cadence under one counts as one`() {
        val tape = buildTickerSegments(shoutouts(2), announcements = listOf("A"), every = 0)
        assertThat(kinds(tape)).containsExactly("s", "A", "s", "A").inOrder()
    }

    @Test
    fun `a repeated text counts once`() {
        val tape = buildTickerSegments(shoutouts(3), announcements = listOf("A", "A", "B"), every = 3)
        val texts = tape.filterIsInstance<TickerSegment.Announcement>().map { it.text }
        assertThat(texts).containsExactly("A", "B").inOrder()
    }

    /**
     * Every combination the server could send (any number of lines, any cadence) against a supporter
     * list from empty to longer than a few rounds. Failures are collected so one run names them all.
     */
    @Test
    fun `the weave is fair for every supporter count, line count and cadence`() {
        val failures = mutableListOf<String>()
        for (supporters in 0..12) for (lineCount in 1..4) for (every in 1..5) {
            val lines = (1..lineCount).map { "L$it" }
            val tape = buildTickerSegments(shoutouts(supporters), lines, every)
            val case = "supporters=$supporters lines=$lineCount every=$every tape=${kinds(tape)}"
            weaveFailure(tape, shoutouts(supporters), lines, every)?.let { failures += "$case: $it" }
        }
        assertThat(failures).isEmpty()
    }

    @Test
    fun `no lines means no announcements, at any cadence`() {
        for (supporters in 0..12) for (every in 1..5) {
            val tape = buildTickerSegments(shoutouts(supporters), emptyList(), every)
            assertThat(tape).containsExactlyElementsIn(shoutouts(supporters)).inOrder()
        }
    }

    /** The first rule [tape] breaks, or null when it keeps them all. */
    private fun weaveFailure(
        tape: List<TickerSegment>,
        expectedShoutouts: List<TickerSegment.Shoutout>,
        lines: List<String>,
        every: Int,
    ): String? {
        if (tape.filterIsInstance<TickerSegment.Shoutout>() != expectedShoutouts) {
            return "shout-outs missing, doubled or out of order"
        }
        val said = tape.filterIsInstance<TickerSegment.Announcement>().map { it.text }
        if (said.any { it !in lines }) return "an unknown line"
        val counts = lines.map { line -> said.count { it == line } }
        if (counts.distinct().size != 1 || counts.first() == 0) return "unequal counts per loop $counts"
        // The tape loops: a segment's neighbour after the last one is the first one.
        if (tape.size > 1 && tape.indices.any { i ->
                val a = tape[i]
                a is TickerSegment.Announcement && a == tape[(i + 1) % tape.size]
            }
        ) {
            return "a line sits right next to itself"
        }
        if (lines.size > 1 && said.indices.any { said[it] == said[(it + 1) % said.size] }) {
            return "a line follows itself (with only shout-outs between), wrap included"
        }
        // Shout-outs between each announcement and the next, across the wrap.
        val gaps = run {
            val runs = mutableListOf<Int>()
            var current = 0
            tape.forEach { if (it is TickerSegment.Announcement) { runs += current; current = 0 } else current++ }
            // The run before the first announcement continues the run after the last one.
            runs[0] += current
            runs
        }
        if (gaps.any { it > every }) return "more than $every supporters between announcements: gaps $gaps"
        if (gaps.max() - gaps.min() > 1) return "announcements bunched: gaps $gaps"
        // The fewest whole rounds: one round fewer would leave some gap over the cadence.
        val needed = maxOf(1, (expectedShoutouts.size + every - 1) / every)
        if (said.size > lines.size && said.size - lines.size >= needed) {
            return "more rounds than the cadence needs (${said.size} lines said, $needed needed)"
        }
        return null
    }

    @Test
    fun `all announcements appear even with fewer supporters than the cadence`() {
        val tape = buildTickerSegments(
            shoutouts(2),
            announcements = listOf("A", "B", "C"),
            every = 3,
        )
        val announcements = tape.filterIsInstance<TickerSegment.Announcement>().map { it.text }
        assertThat(announcements).containsExactly("A", "B", "C").inOrder()
    }

    @Test
    fun `supporter order is preserved`() {
        val tape = buildTickerSegments(shoutouts(5))
        val names = tape.filterIsInstance<TickerSegment.Shoutout>().map { it.name }
        assertThat(names).containsExactly("S1", "S2", "S3", "S4", "S5").inOrder()
    }

    @Test
    fun `offset wraps at tape width and resumes proportionally`() {
        // 10 px/s over a 100 px tape: 5 s in = 50 px, 12 s in = 20 px (wrapped).
        assertThat(marqueeOffsetPx(5_000, 10f, 100)).isWithin(0.01f).of(50f)
        assertThat(marqueeOffsetPx(12_000, 10f, 100)).isWithin(0.01f).of(20f)
        // Unmeasured tape is safe.
        assertThat(marqueeOffsetPx(5_000, 10f, 0)).isEqualTo(0f)
    }

    @Test
    fun `offset stays precise after hours of uptime`() {
        val eightHoursMs = 8L * 3600 * 1000
        val offset = marqueeOffsetPx(eightHoursMs, 28f * 3.5f, 40_000)
        assertThat(offset).isAtLeast(0f)
        assertThat(offset).isLessThan(40_000f)
    }

    private val builtIn = listOf("built-in 1", "built-in 2")
    private fun ann(
        id: String,
        from: String? = null,
        until: String? = null,
        apps: List<String>? = null,
    ) = TickerAnnouncement(id = id, text = "text $id", from = from, until = until, apps = apps)

    @Test
    fun `no remote field keeps the built-in lines and the default cadence`() {
        val lines = resolveTickerLines(null, null, builtIn, "2026-12-12")
        assertThat(lines.texts).containsExactly("built-in 1", "built-in 2").inOrder()
        assertThat(lines.every).isEqualTo(ANNOUNCEMENT_EVERY)
    }

    @Test
    fun `a remote list replaces the built-in lines, in order, with its cadence`() {
        val lines = resolveTickerLines(listOf(ann("b"), ann("a")), 5, builtIn, "2026-12-12")
        assertThat(lines.texts).containsExactly("text b", "text a").inOrder()
        assertThat(lines.every).isEqualTo(5)
    }

    @Test
    fun `an empty remote list means no announcements, not the built-in lines`() {
        assertThat(resolveTickerLines(emptyList(), null, builtIn, "2026-12-12").texts).isEmpty()
    }

    @Test
    fun `from and until are inclusive and use the device date`() {
        val remote = listOf(
            ann("future", from = "2026-12-13"),
            ann("starts-today", from = "2026-12-12"),
            ann("ends-today", until = "2026-12-12"),
            ann("past", until = "2026-12-11"),
            ann("window", from = "2026-12-01", until = "2026-12-31"),
        )
        val texts = resolveTickerLines(remote, null, builtIn, "2026-12-12").texts
        assertThat(texts).containsExactly("text starts-today", "text ends-today", "text window").inOrder()
    }

    @Test
    fun `apps filter keeps entries for android or for every app`() {
        val remote = listOf(
            ann("all"),
            ann("web-only", apps = listOf("web")),
            ann("android-too", apps = listOf("android", "desktop")),
        )
        val texts = resolveTickerLines(remote, null, builtIn, "2026-12-12").texts
        assertThat(texts).containsExactly("text all", "text android-too").inOrder()
    }

    @Test
    fun `a zero cadence falls back to the default`() {
        assertThat(resolveTickerLines(null, 0, builtIn, "2026-12-12").every).isEqualTo(ANNOUNCEMENT_EVERY)
    }

    /**
     * The tape's loop: a step on a frame (the callback runs [lateMs] after the frame), then a sleep of
     * [TAPE_STEP_WAIT_MS], then a step on the first frame after it. Steps a second over 10 s, on a screen refreshing
     * [hz] times a second.
     */
    private fun stepsPerSecond(hz: Double, lateMs: Double): Double {
        val frame = 1000.0 / hz
        var at = 0.0
        var steps = 0
        while (at < 10_000.0) {
            val awake = at + lateMs + TAPE_STEP_WAIT_MS
            at = Math.ceil(awake / frame) * frame
            steps++
        }
        return steps / 10.0
    }

    @Test
    fun `the tape takes about 30 steps a second on common screens, not one every frame`() {
        for (hz in listOf(60.0, 90.0, 120.0, 144.0)) {
            for (late in listOf(0.5, 2.0, 4.0)) {
                assertThat(stepsPerSecond(hz, late)).isIn(com.google.common.collect.Range.closed(24.0, 41.0))
            }
        }
    }
}
