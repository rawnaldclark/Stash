package com.stash.feature.library.madeforyou

import com.google.common.truth.Truth.assertThat
import com.stash.core.data.madeforyou.Pick
import org.junit.Test

/** The making screen's pacing: what is shown is a prefix of what arrived, typed no faster than can be followed, and never left far behind. */
class PacerTest {

    private val sentence = "Their late listening leans hard on Mazzy Star, with Cigarettes After Sex right beside it."

    private fun para(sentences: Int, open: Boolean = false) = Feed.Para(List(sentences) { sentence }.joinToString(" "), open = open)

    private fun pick(n: Int) = Pick("Song $n", "Artist", "why", isNew = n % 2 == 0)

    /** Runs [pacer] for [seconds] at 60 frames a second. */
    private fun run(pacer: Pacer, feed: List<Feed>, seconds: Float, each: (Float) -> Unit = {}) {
        var t = 0f
        while (t < seconds) {
            pacer.step(1f / 60f, feed)
            t += 1f / 60f
            each(t)
        }
    }

    @Test fun what_is_shown_is_always_a_prefix_of_the_real_text() {
        val feed = listOf(Feed.Note("Reading 2,318 likes."), Feed.Heading("Reading the request"), para(3), para(2))
        val pacer = Pacer(reduced = false)
        run(pacer, feed, 40f) {
            val shown = pacer.visible(feed)
            // Entries are shown in order, and only the last has any of it unwritten.
            shown.dropLast(1).forEach { assertThat(it.chars).isEqualTo(it.entry.units) }
            shown.forEach { assertThat(it.index).isAtLeast(0) }
            shown.forEach { s ->
                val full = when (val e = s.entry) { is Feed.Para -> e.text; is Feed.Heading -> e.text; is Feed.Note -> e.text; is Feed.Song -> "" }
                assertThat(full.startsWith(s.text)).isTrue()
                assertThat(s.text.length).isEqualTo(s.chars)
            }
        }
        assertThat(pacer.caughtUp(feed)).isTrue()
    }

    @Test fun typing_never_beats_seventy_five_characters_a_second() {
        // One very long thought arrives at once: nothing can land whole, so this is typing at its fastest.
        val feed = listOf(para(240))
        val pacer = Pacer(reduced = false)
        var t = 0f
        while (t < 200f) {
            pacer.step(1f / 60f, feed)
            t += 1f / 60f
            // The clocks are 75 a second at most; typing may be one lead ahead of the reader.
            assertThat(pacer.shown).isAtMost(75f * t + Pace.LEAD + 1f)
            if (t < 100f) assertThat(pacer.speed).isEqualTo(Pace.CATCH_MAX)
        }
        assertThat(pacer.landed).isEqualTo(0)
        assertThat(pacer.shown / t).isAtMost(75.5f)
    }

    @Test fun it_types_at_the_readers_pace_when_nothing_is_behind() {
        // One sentence: under five seconds of reading, so nothing hurries.
        val feed = listOf(para(1))
        val pacer = Pacer(reduced = false)
        run(pacer, feed, 1f) { assertThat(pacer.speed).isEqualTo(1f) }
        assertThat(pacer.shown).isAtMost(Pace.TYPE_CPS + 1f)
        assertThat(pacer.shown).isAtLeast(Pace.READ_CPS * 0.6f)
        run(pacer, feed, 4f)
        assertThat(pacer.caughtUp(feed)).isTrue()
        assertThat(pacer.landed).isEqualTo(0)
    }

    @Test fun a_calm_run_is_typed_all_the_way() {
        // A two-sentence thought every five seconds for a minute (35 characters a second): typing keeps up.
        val all = List(12) { para(2) }
        val pacer = Pacer(reduced = false)
        var t = 0f
        var worst = 0
        while (t < 60f) {
            val feed = all.take((t / 5f).toInt() + 1)
            pacer.step(1f / 60f, feed)
            worst = maxOf(worst, pacer.waitingThoughts(feed))
            t += 1f / 60f
        }
        assertThat(pacer.landed).isEqualTo(0)
        assertThat(worst).isAtMost(1)
        // Done with the answer: the story is whole within a few seconds.
        var after = 0f
        while (!pacer.caughtUp(all) && after < 10f) { pacer.step(1f / 60f, all, fast = true); after += 1f / 60f }
        assertThat(after).isAtMost(1f)
    }

    @Test fun a_heavy_run_is_never_far_behind_and_is_done_with_the_playlist() {
        // A three-sentence thought every second and a half for a minute (about 180 characters a second): far more
        // than can be typed. The story stays within a few thoughts of the model, and is whole soon after the answer.
        val all = List(40) { para(3) }
        val pacer = Pacer(reduced = false)
        var t = 0f
        while (t < 60f) {
            val feed = all.take((t / 1.5f).toInt() + 1)
            pacer.step(1f / 60f, feed)
            assertThat(pacer.waitingThoughts(feed)).isAtMost(Pace.MAX_WAITING + 1)
            t += 1f / 60f
        }
        // Some were typed, the rest landed whole.
        assertThat(pacer.landed).isGreaterThan(5)
        assertThat(pacer.landed).isLessThan(40)
        var after = 0f
        while (!pacer.caughtUp(all) && after < 10f) { pacer.step(1f / 60f, all, fast = true); after += 1f / 60f }
        assertThat(after).isAtMost(Pace.LAND_FAST_S * (Pace.MAX_WAITING + 2))
    }

    @Test fun once_the_answer_is_whole_nine_waiting_thoughts_land_in_about_two_seconds() {
        val feed = List(10) { para(3) }
        val pacer = Pacer(reduced = false)
        // The first is being written when the answer is done; nine wait behind it.
        pacer.step(1f / 60f, feed.take(1))
        var t = 0f
        val lengths = sortedSetOf<Int>()
        while (!pacer.caughtUp(feed) && t < 30f) {
            pacer.step(1f / 60f, feed, fast = true)
            lengths += pacer.shown.toInt()
            t += 1f / 60f
        }
        assertThat(t).isAtMost(2.4f)
        // Whole thoughts, one after another: every length shown is the end of a thought.
        val ends = feed.runningFold(0) { sum, f -> sum + f.units }.toSet()
        assertThat(ends).containsAtLeastElementsIn(lengths.filter { it > 1 })
    }

    @Test fun a_thought_still_arriving_is_typed_not_landed() {
        val feed = List(6) { para(2) } + para(2, open = true)
        val pacer = Pacer(reduced = false)
        // The closed ones land (the answer is whole in this test only to force it), then the open one is typed.
        var t = 0f
        while (t < 1.6f) { pacer.step(1f / 60f, feed, fast = true); t += 1f / 60f }
        assertThat(pacer.landed).isEqualTo(6)
        val open = pacer.visible(feed).last()
        assertThat(open.chars).isLessThan(open.entry.units)
    }

    @Test fun show_now_reveals_everything_that_has_arrived() {
        val feed = listOf(Feed.Note("Reading."), Feed.Heading("A heading"), para(5), Feed.Song(pick(1)), Feed.Song(pick(2)), para(4, open = true))
        val pacer = Pacer(reduced = false)
        run(pacer, feed, 3f)
        assertThat(pacer.caughtUp(feed)).isFalse()
        pacer.showNow(feed)
        assertThat(pacer.caughtUp(feed)).isTrue()
        assertThat(pacer.slots).isEqualTo(2)
        assertThat(pacer.visible(feed).map { it.chars }).isEqualTo(feed.filter { it.units > 0 }.map { it.units })
        assertThat(pacer.waiting(feed)).isEqualTo(0f)
    }

    @Test fun it_pauses_after_a_sentence() {
        val two = Feed.Para("First one here. Second one follows.")
        val pacer = Pacer(reduced = false)
        var stoppedAt = -1f
        var held = 0
        var last = -1f
        // 54 a second: the first sentence (15 characters) is whole after a bit over a quarter of a second.
        run(pacer, listOf(two), 2f) {
            if (pacer.shown == 15f && stoppedAt < 0) stoppedAt = it
            if (pacer.shown == last && pacer.shown == 15f) held++
            last = pacer.shown
        }
        assertThat(stoppedAt).isGreaterThan(0f)
        // 0.24 s at 60 frames a second is about 14 frames standing still at the full stop.
        assertThat(held).isAtLeast(10)
    }

    @Test fun it_pauses_after_a_paragraph_longer_than_after_a_sentence() {
        val feed = listOf(Feed.Para("Short."), Feed.Para("Next one."))
        val pacer = Pacer(reduced = false)
        var at = -1f
        var held = 0
        run(pacer, feed, 3f) {
            if (pacer.shown == 6f) { held++; if (at < 0) at = it }
        }
        // 0.5 s at 60 frames a second is about 30 frames.
        assertThat(held).isAtLeast(25)
    }

    @Test fun it_waits_while_the_paragraph_is_still_arriving() {
        val open = listOf(Feed.Para("Done sentence. ", open = true))
        val pacer = Pacer(reduced = false)
        run(pacer, open, 5f)
        // Nothing more has arrived, so nothing more is shown, and no paragraph pause is taken.
        assertThat(pacer.shown).isEqualTo(open[0].units.toFloat())
    }

    @Test fun catching_up_is_capped_at_two_and_a_half_times() {
        val pacer = Pacer(reduced = false)
        val huge = listOf<Feed>(Feed.Para("x".repeat(50_000)))
        pacer.step(0.016f, huge)
        assertThat(pacer.speed).isEqualTo(Pace.CATCH_MAX)
        // Just over the threshold speeds up a little, not to the cap.
        val some = listOf<Feed>(Feed.Para("x".repeat((Pace.READ_CPS * 8).toInt())))
        val p2 = Pacer(reduced = false)
        p2.step(0.016f, some)
        assertThat(p2.speed).isGreaterThan(1f)
        assertThat(p2.speed).isLessThan(Pace.CATCH_MAX)
        // Under the threshold it runs at the reader's pace.
        val p3 = Pacer(reduced = false)
        p3.step(0.016f, listOf(Feed.Para("x".repeat(100))))
        assertThat(p3.speed).isEqualTo(1f)
    }

    @Test fun reduced_motion_shows_whole_sentences() {
        val feed = listOf(para(3))
        val pacer = Pacer(reduced = true)
        val seen = sortedSetOf<Int>()
        run(pacer, feed, 20f) { seen += pacer.shown.toInt() }
        // No letter by letter: every length ever shown is the end of a sentence.
        val text = (feed[0] as Feed.Para).text
        seen.filter { it > 0 }.forEach { n -> assertThat(text[n - 1]).isEqualTo('.') }
        assertThat(seen.filter { it > 0 }).hasSize(3)
        assertThat(pacer.showNowVisible(listOf(Feed.Para("x".repeat(5_000))))).isFalse()
    }

    @Test fun songs_fill_the_playlist_one_every_four_tenths_of_a_second_at_most() {
        val feed = List(5) { Feed.Song(pick(it)) }
        val pacer = Pacer(reduced = false)
        run(pacer, feed, 1.0f)
        // 1 s: the first at once, then at 0.4 and 0.8.
        assertThat(pacer.slots).isEqualTo(3)
        run(pacer, feed, 2f)
        assertThat(pacer.slots).isEqualTo(5)
    }

    @Test fun once_the_answer_is_whole_the_rest_of_the_playlist_fills_quickly() {
        val feed = List(25) { Feed.Song(pick(it)) }
        val pacer = Pacer(reduced = false)
        // Slowly at first: just under two seconds is five songs.
        var t = 0f
        while (t < 1.9f) { pacer.step(1f / 60f, feed); t += 1f / 60f }
        assertThat(pacer.slots).isEqualTo(5)
        // Whole: the other twenty are on the list in about two seconds (80 ms apart).
        t = 0f
        while (t < 2.2f) { pacer.step(1f / 60f, feed, fast = true); t += 1f / 60f }
        assertThat(pacer.slots).isEqualTo(25)
    }

    @Test fun the_waiting_row_shows_past_eight_seconds_and_goes_under_five() {
        val pacer = Pacer(reduced = false)
        val big = listOf<Feed>(Feed.Para("x".repeat((Pace.READ_CPS * 9).toInt())))
        assertThat(pacer.showNowVisible(big)).isTrue()
        // Between five and eight, it stays once shown.
        val mid = listOf<Feed>(Feed.Para("x".repeat((Pace.READ_CPS * 6).toInt())))
        assertThat(pacer.showNowVisible(mid)).isTrue()
        val small = listOf<Feed>(Feed.Para("x".repeat((Pace.READ_CPS * 4).toInt())))
        assertThat(pacer.showNowVisible(small)).isFalse()
        // And once away, six seconds is not enough to bring it back.
        assertThat(pacer.showNowVisible(mid)).isFalse()
    }

    @Test fun it_counts_the_thoughts_still_to_come() {
        val feed = listOf(Feed.Heading("H"), para(1), para(1), para(1))
        val pacer = Pacer(reduced = false)
        run(pacer, feed, 1f)
        // One is being written, two are waiting.
        assertThat(pacer.waitingThoughts(feed)).isEqualTo(2)
    }
}
