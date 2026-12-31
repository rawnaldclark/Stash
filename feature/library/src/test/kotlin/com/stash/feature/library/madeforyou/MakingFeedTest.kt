package com.stash.feature.library.madeforyou

import android.content.res.Resources
import com.google.common.truth.Truth.assertThat
import com.stash.core.data.madeforyou.Live
import com.stash.core.data.madeforyou.Pick
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** How the model's thinking, the app's notes and the songs become the one feed the making screen paces. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class MakingFeedTest {

    private val resources: Resources by lazy { RuntimeEnvironment.getApplication().resources }

    private fun pick(title: String = "Halah", artist: String = "Mazzy Star") = Pick(title, artist, "why", isNew = false)

    private fun making(vararg pieces: String): Making = pieces.fold(Making()) { m, p -> m.after(Live.Thought(p), resources) }

    private fun texts(m: Making) = m.feed.map {
        when (it) {
            is Feed.Note -> "note:" + it.text
            is Feed.Heading -> "head:" + it.text
            is Feed.Para -> (if (it.ref != null) "aside(${it.ref}):" else "para:") + it.text
            is Feed.Song -> "song:" + it.pick.title
        }
    }

    // ── The feed ─────────────────────────────────────────────────────────────────────────────

    @Test fun thinking_splits_into_headings_and_paragraphs() {
        val m = making("**Reading the request**\n\nThey want slow songs. Late plays lean on Mazzy Star.", "\n\n**Where the drive goes**\n\nA drive needs a pulse.").finished(0)
        assertThat(texts(m)).containsExactly(
            "head:Reading the request", "para:They want slow songs. Late plays lean on Mazzy Star.", "head:Where the drive goes", "para:A drive needs a pulse.",
        ).inOrder()
    }

    @Test fun a_blank_line_split_between_two_pieces_still_ends_the_paragraph() {
        val m = making("First thought is here.\n", "\nSecond thought is here.").finished(0)
        assertThat(texts(m)).containsExactly("para:First thought is here.", "para:Second thought is here.").inOrder()
    }

    @Test fun a_heading_ends_at_its_closing_marks_even_without_a_blank_line() {
        val m = making("**Choosing the songs** Opening with Halah.").finished(0)
        assertThat(texts(m)).containsExactly("head:Choosing the songs", "para:Opening with Halah.").inOrder()
    }

    @Test fun a_heading_waits_until_it_is_whole() {
        val m = making("**Choosing the")
        assertThat(m.feed).isEmpty()
    }

    @Test fun a_thought_shows_only_its_finished_sentences_while_it_arrives_and_never_takes_one_back() {
        var m = making("Their late plays lean on Mazzy Star. Radiohead is")
        assertThat(texts(m)).containsExactly("para:Their late plays lean on Mazzy Star.")
        val before = (m.feed.single() as Feed.Para).text
        m = m.after(Live.Thought(" their most played overall. That is the"), resources)
        val now = m.feed.single() as Feed.Para
        assertThat(now.text).startsWith(before)
        assertThat(now.open).isTrue()
        assertThat(now.text).isEqualTo("Their late plays lean on Mazzy Star. Radiohead is their most played overall.")
        // Whole once something closes it.
        m = m.finished(0)
        assertThat((m.feed.single() as Feed.Para).text).endsWith("That is the")
        assertThat((m.feed.single() as Feed.Para).open).isFalse()
    }

    @Test fun an_abbreviation_does_not_end_a_sentence() {
        val m = making("They like Mr.")
        assertThat(m.feed).isEmpty()
    }

    @Test fun each_song_adds_an_entry_and_its_aside_names_it() {
        val m = Making().after(Live.Landed(pick(), ""), resources).after(Live.Landed(pick("Them", "Nils Frahm"), "Liked in March and never played again."), resources)
        assertThat(texts(m)).containsExactly("song:Halah", "song:Them", "aside(Them · Nils Frahm):Liked in March and never played again.").inOrder()
        assertThat(m.landed.map { it.title }).containsExactly("Halah", "Them").inOrder()
    }

    @Test fun looking_and_refill_add_notes_and_end_the_thought_before_them() {
        val m = making("Bonobo is next to Khruangbin.").after(Live.Looking(listOf("Bonobo", "Mount Kimbie", "Anenon", "A", "B")), resources).after(Live.Refill, resources)
        assertThat(texts(m)).containsExactly(
            "para:Bonobo is next to Khruangbin.", "note:Looking up songs by Bonobo, Mount Kimbie, Anenon and 2 more.", "note:A few of those didn't hold up. Finding others.",
        ).inOrder()
        assertThat(m.refilling).isTrue()
    }

    /** The header follows the notes as they show ("Looking up songs"), in any language, so each note says what it is about. */
    @Test fun `a note says what it is about, and only two kinds change the header`() {
        val m = Making(done = listOf(Feed.Note("Reading 2,318 likes and 14,906 plays.")))
            .after(Live.Looking(listOf("Bonobo")), resources).after(Live.Refill, resources)
        assertThat(m.feed.filterIsInstance<Feed.Note>().map { it.about })
            .containsExactly(Feed.Note.About.Other, Feed.Note.About.Looking, Feed.Note.About.Refill).inOrder()
    }

    @Test fun what_arrived_is_never_capped_at_six_thousand_characters() {
        val line = "A thought about the songs, one after another, and where each of them sits. "
        var m = Making()
        repeat(200) { m = m.after(Live.Thought(line.repeat(3) + "\n\n"), resources) }
        val chars = m.feed.sumOf { it.units }
        assertThat(chars).isGreaterThan(6_000 * 5)
        assertThat(m.feed.first()).isEqualTo(Feed.Para(line.repeat(3).trim()))
    }

    @Test fun a_safety_bound_stops_a_runaway_answer() {
        var m = Making()
        repeat(2_000) { m = m.after(Live.Thought("x".repeat(500) + ". \n\n"), resources) }
        assertThat(m.feed.sumOf { it.units }).isLessThan(200_000 + 1_000)
    }

    // ── Ready ────────────────────────────────────────────────────────────────────────────────

    @Test fun finished_closes_the_last_thought_and_marks_the_playlist_ready() {
        val m = making("The last thought has no full stop").finished(25)
        assertThat(m.ready).isTrue()
        assertThat(m.count).isEqualTo(25)
        assertThat(texts(m)).containsExactly("para:The last thought has no full stop")
        assertThat((m.feed.single() as Feed.Para).open).isFalse()
    }

    // ── Thinking about the answer's own format ───────────────────────────────────────────────

    @Test fun thinking_about_the_json_is_left_out() {
        val m = making("They want slow songs for the drive. I'm planning a response in JSON with the songs, a name and a note. Khruangbin gives a slow groove.").finished(0)
        assertThat(texts(m)).containsExactly("para:They want slow songs for the drive. Khruangbin gives a slow groove.")
    }

    @Test fun a_thought_that_is_only_about_the_format_leaves_nothing() {
        val m = making("**Formatting the response**\n\nI need to structure the output as JSON. The songs array should hold objects with a title.").finished(0)
        assertThat(m.feed).isEmpty()
    }

    @Test fun music_reasoning_is_never_left_out() {
        val kept = listOf(
            "The response to Kid A was cold, but it is their quietest album.",
            "I want a structure that builds: a quiet start, a lift in the middle, then down.",
            "The output of Boards of Canada's later records is slower.",
            "Opening with Halah: it's their most played Mazzy Star song.",
            "Keep the format of a late night: no big drums in the first ten songs.",
            "A reply to Khruangbin's groove, with a key change in the middle.",
            "They play it on Sunday mornings, so the answer is something gentle.",
        )
        kept.forEach { assertThat(Thinking.isMeta(it)).isFalse() }
        assertThat(making(kept.joinToString(" ")).finished(0).feed.single()).isEqualTo(Feed.Para(kept.joinToString(" ")))
    }

    @Test fun sentences_about_the_answers_shape_are_what_goes() {
        listOf(
            "I'm planning a response in JSON with the songs, the name and a note.",
            "The output should be a JSON object with a songs array.",
            "I need to format the response as valid JSON.",
            "Let me structure the answer with the name first.",
            "I'll write the response now, keeping to the required format.",
            "No markdown, no code fences.",
            "Each song needs a title field and an artist field called artist.",
            "I should make sure the schema is followed.",
        ).forEach { assertThat(Thinking.isMeta(it)).isTrue() }
    }

    /** Sentences the model wrote on a real run (Pixel 5, 2026-12-12), about its own answer. */
    @Test fun real_thinking_about_the_answers_parts_is_left_out() {
        listOf(
            "I'm checking the final output: songs stays empty, and the name and description fields stay blank too, since they're not needed here.",
            "I'm working out a plan only, with the note as one or two plain sentences, up to 30 artists, and songs, name and did left empty.",
            "I'll write them briefly and settle how to phrase the why-lines for the new songs.",
            "I'm checking the aside count against the plan.",
            "I'll add a few asides, roughly one in six songs.",
        ).forEach { assertThat(Thinking.isMeta(it)).isTrue() }
    }

    /** Sentences from the same real run that are about the music, the rules for the list or the input, and stay. */
    @Test fun real_thinking_about_the_music_and_the_rules_stays() {
        listOf(
            "I'm settling on a distinct angle for the note, pulling from the quieter, folk-leaning side of the library rather than the evening or Radiohead threads already used.",
            "I'm trying to pin down the split: the rules cap playlist-list songs at two, which leaves only four unlisted library songs.",
            "I'm seeing that Radiohead would end up with three songs in the list, which breaks the two-per-artist limit.",
            "I'll drop Jigsaw Falling Into Place and put in Mazzy Star's Into Dust instead, which brings Mazzy Star to two.",
            "I'm checking which library songs I can actually name exactly, since the summary only gives a few explicitly.",
            "I end on Thom Yorke's slow piano, bringing it down.",
            "I'm laying out the 25 in running order now, starting with the quiet tracks.",
        ).forEach { assertThat(Thinking.isMeta(it)).isFalse() }
    }

    @Test fun headings_about_the_answer_go_and_others_stay() {
        assertThat(Thinking.isMetaHeading("Formatting the response")).isTrue()
        assertThat(Thinking.isMetaHeading("Planning the output")).isTrue()
        assertThat(Thinking.isMetaHeading("Structuring JSON")).isTrue()
        assertThat(Thinking.isMetaHeading("Reading the request")).isFalse()
        assertThat(Thinking.isMetaHeading("Choosing the songs")).isFalse()
        assertThat(Thinking.isMetaHeading("Where the drive goes")).isFalse()
        assertThat(Thinking.isMetaHeading("Responding to their late nights")).isFalse()
    }

    // ── How far the list is ─────────────────────────────────────────────────────────────────

    @Test fun a_first_playlist_counts_up_to_what_was_asked_for() {
        assertThat(Making(count = 25).tally(0, resources)).isEqualTo("0 of 25")
        assertThat(Making(count = 25).tally(7, resources)).isEqualTo("7 of 25")
        assertThat(Making(count = 25).tally(27, resources)).isEqualTo("27 of 27")
    }

    @Test fun a_change_does_not_say_how_long_it_will_be_until_it_is_whole() {
        val longer = Making(count = 25, change = true)
        assertThat(longer.tally(0, resources)).isEmpty()
        assertThat(longer.tally(1, resources)).isEqualTo("1 song")
        assertThat(longer.tally(12, resources)).isEqualTo("12 songs")
        assertThat(longer.finished(33).tally(30, resources)).isEqualTo("30 of 33")
    }
}
