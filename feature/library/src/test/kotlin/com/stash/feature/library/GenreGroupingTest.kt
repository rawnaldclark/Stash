package com.stash.feature.library

import com.google.common.truth.Truth.assertThat
import com.stash.core.data.genre.ArtistGenreIndex
import com.stash.core.data.genre.WeightedGenre
import com.stash.core.data.library.FirstNames
import com.stash.core.data.library.SongEdit
import com.stash.core.model.Track
import org.junit.After
import org.junit.Test

/** The Genre sort: which section a song lands in, and the order of sections and songs. */
class GenreGroupingTest {

    @After fun nothingEdited() = FirstNames.keep(emptyMap())

    private fun track(id: Long, title: String, artist: String) = Track(id = id, title = title, artist = artist)

    private val index = ArtistGenreIndex.of(
        mapOf(
            "Radiohead" to listOf(WeightedGenre("alternative", 1f), WeightedGenre("electronic", 0.5f)),
            "Aphex Twin" to listOf(WeightedGenre("electronic", 1f)),
            "Drake" to listOf(WeightedGenre("hip-hop", 0.6f), WeightedGenre("r&b", 1f)),
            "Earth, Wind & Fire" to listOf(WeightedGenre("funk", 1f)),
        ),
    )

    @Test fun a_song_is_under_its_artists_strongest_genre() {
        val sections = groupTracksByGenre(listOf(track(1, "Karma Police", "Radiohead"), track(2, "Passionfruit", "Drake")), index)

        assertThat(sections.map { it.key }).containsExactly("alternative", "r&b").inOrder()
        assertThat(sections.map { it.name }).containsExactly("Alternative", "R&B").inOrder()
    }

    @Test fun sections_run_a_to_z_and_songs_without_a_genre_come_last() {
        val tracks = listOf(
            track(1, "Unknown Thing", "Some Channel"),
            track(2, "Xtal", "Aphex Twin"),
            track(3, "Hey Ya", "Outkast"), // not in the index
            track(4, "Karma Police", "Radiohead"),
            track(5, "September", "Earth, Wind & Fire"),
        )

        val sections = groupTracksByGenre(tracks, index)

        assertThat(sections.map { it.key }).containsExactly("alternative", "electronic", "funk", GenreSection.NO_GENRE_KEY).inOrder()
        val none = sections.last()
        assertThat(none.isNoGenre).isTrue()
        assertThat(none.name).isNull()
        assertThat(none.tracks.map { it.id }).containsExactly(3L, 1L).inOrder() // Outkast, Some Channel
    }

    @Test fun within_a_genre_songs_go_by_artist_then_title_and_ties_by_id() {
        val tracks = listOf(
            track(1, "b side", "Radiohead"),
            track(2, "Airbag", "Radiohead"),
            track(3, "Airbag", "Radiohead"),
            track(4, "Xtal", "Aphex Twin"),
        )
        // Same genre for both artists.
        val sameGenre = ArtistGenreIndex.of(
            mapOf(
                "Radiohead" to listOf(WeightedGenre("rock", 1f)),
                "Aphex Twin" to listOf(WeightedGenre("rock", 1f)),
            ),
        )

        val ids = groupTracksByGenre(tracks, sameGenre).single().tracks.map { it.id }

        assertThat(ids).containsExactly(4L, 2L, 3L, 1L).inOrder() // Aphex; Radiohead: Airbag, Airbag, b side
    }

    @Test fun a_featured_credit_and_a_collaboration_follow_the_first_act() {
        val tracks = listOf(
            track(1, "One Dance", "Drake feat. Wizkid"),
            track(2, "Money in the Grave", "Drake, Rick Ross"),
            track(3, "Let's Groove", "earth, wind & fire"),
        )

        val sections = groupTracksByGenre(tracks, index)

        assertThat(sections.map { it.key }).containsExactly("funk", "r&b").inOrder()
        assertThat(sections.last().tracks.map { it.id }).containsExactly(2L, 1L).inOrder() // same artist key, by title
    }

    @Test fun every_song_appears_once_and_the_order_does_not_depend_on_the_input_order() {
        val tracks = (1L..40L).map { track(it, "Song ${it % 7}", listOf("Radiohead", "Drake", "Nobody", "Aphex Twin")[(it % 4).toInt()]) }

        val a = groupTracksByGenre(tracks, index)
        val b = groupTracksByGenre(tracks.shuffled(java.util.Random(7)), index)

        assertThat(a.flatMap { it.tracks }.map { it.id }.sorted()).isEqualTo((1L..40L).toList())
        assertThat(b).isEqualTo(a)
    }

    @Test fun an_empty_index_puts_everything_under_no_genre_and_no_songs_means_no_sections() {
        val sections = groupTracksByGenre(listOf(track(1, "A", "X"), track(2, "B", "Y")), ArtistGenreIndex.EMPTY)

        assertThat(sections).hasSize(1)
        assertThat(sections.single().isNoGenre).isTrue()
        assertThat(groupTracksByGenre(emptyList(), index)).isEmpty()
    }

    @Test fun a_stored_genre_with_zero_weight_does_not_count() {
        val zero = ArtistGenreIndex.of(mapOf("Radiohead" to listOf(WeightedGenre("rock", 0f))))

        val sections = groupTracksByGenre(listOf(track(1, "A", "Radiohead")), zero)

        assertThat(sections.single().isNoGenre).isTrue()
    }

    @Test fun no_genre_section_tells_artists_not_asked_yet_from_ones_with_no_genre() {
        val withChecked = ArtistGenreIndex.of(
            mapOf("Radiohead" to listOf(WeightedGenre("alternative", 1f))),
            untaggable = listOf("Some Channel"),
        )
        val tracks = listOf(
            track(1, "A", "Radiohead"),
            track(2, "B", "Some Channel"),
            track(3, "C", "Fresh Artist"), // not asked yet
            track(4, "D", "Fresh Artist"),
            track(5, "E", "Another Fresh Artist feat. X"),
        )

        val none = groupTracksByGenre(tracks, withChecked).last()

        assertThat(none.isNoGenre).isTrue()
        assertThat(none.artistsLookingUp).isEqualTo(2) // two artists, three songs
        assertThat(none.hasCheckedWithoutGenre).isTrue()
        assertThat(none.noteCount).isEqualTo(2)
    }

    @Test fun a_fresh_library_says_still_looking_up_and_never_that_last_fm_has_none() {
        val none = groupTracksByGenre(listOf(track(1, "Karma Police", "Radiohead")), ArtistGenreIndex.EMPTY).single()

        assertThat(none.artistsLookingUp).isEqualTo(1)
        assertThat(none.hasCheckedWithoutGenre).isFalse()
        assertThat(none.noteCount).isEqualTo(1)
    }

    @Test fun once_every_artist_was_asked_only_the_last_fm_card_remains() {
        val asked = ArtistGenreIndex.of(emptyMap(), untaggable = listOf("Some Channel"))

        val none = groupTracksByGenre(listOf(track(1, "A", "Some Channel")), asked).single()

        assertThat(none.artistsLookingUp).isEqualTo(0)
        assertThat(none.hasCheckedWithoutGenre).isTrue()
        assertThat(none.noteCount).isEqualTo(1)
    }

    @Test fun the_list_layout_numbers_header_sections_note_and_songs() {
        val sections = groupTracksByGenre(
            listOf(track(1, "A", "Radiohead"), track(2, "B", "Radiohead"), track(3, "C", "Nobody")),
            index,
        )

        val layout = GenreListLayout.of(sections, "No genre yet")

        // 0 screen header | 1 Alternative header | 2, 3 songs | 4 No genre header | 5 note | 6 song
        assertThat(layout.itemCount).isEqualTo(7)
        assertThat(layout.itemIndexOfTrack(1L)).isEqualTo(2)
        assertThat(layout.itemIndexOfTrack(2L)).isEqualTo(3)
        assertThat(layout.itemIndexOfTrack(3L)).isEqualTo(6)
        assertThat(layout.itemIndexOfTrack(99L)).isEqualTo(-1)
        assertThat(layout.itemIndexOfTrack(null)).isEqualTo(-1)
        assertThat((0..6).map { layout.labelAt(it) }).containsExactly(
            "Alternative", "Alternative", "Alternative", "Alternative", "No genre yet", "No genre yet", "No genre yet",
        ).inOrder()
        assertThat(layout.labelAt(7)).isNull()
    }

    /** Pixel 5, Dec 29: "Starlings" by Elbow, renamed to an artist nobody knows, went to "No genre yet". */
    @Test fun a_song_whose_typed_artist_has_no_genre_keeps_the_one_of_the_artist_it_came_with() {
        FirstNames.keep(mapOf(1L to SongEdit("Xtal", "Aphex Twin", "", ""), 2L to SongEdit("Airbag", "Radiohead", "", "")))
        val typed = ArtistGenreIndex.of(
            mapOf("Aphex Twin" to listOf(WeightedGenre("electronic", 1f)), "Drake" to listOf(WeightedGenre("hip-hop", 1f))),
            untaggable = listOf("Nobody Test"),
        )

        val sections = groupTracksByGenre(
            listOf(track(1, "Birds Test", "Nobody Test"), track(2, "Airbag", "Drake"), track(3, "Other", "Nobody Test")), typed,
        )

        assertThat(sections.map { it.key to it.tracks.map(Track::id) }).containsExactly(
            "electronic" to listOf(1L),
            "hip-hop" to listOf(2L), // a typed artist with a genre is the listener's word on it
            GenreSection.NO_GENRE_KEY to listOf(3L), // nobody's edit: the same artist, no other to ask
        ).inOrder()
    }

    @Test fun a_renamed_song_is_still_looked_up_while_the_artist_it_came_with_was_not_asked_about() {
        FirstNames.keep(mapOf(1L to SongEdit("Starlings", "Elbow", "", "")))
        val asked = ArtistGenreIndex.of(emptyMap(), untaggable = listOf("Nobody Test"))

        val none = groupTracksByGenre(listOf(track(1, "Birds Test", "Nobody Test")), asked).single()

        assertThat(none.artistsLookingUp).isEqualTo(1)
        assertThat(none.hasCheckedWithoutGenre).isFalse()
    }

    @Test fun artists_nobody_asked_about_are_the_shown_ones_and_the_ones_songs_came_with() {
        FirstNames.keep(mapOf(1L to SongEdit("Starlings", "Elbow", "", ""), 2L to SongEdit("Airbag", "Radiohead", "", "")))
        val asked = ArtistGenreIndex.of(mapOf("Radiohead" to listOf(WeightedGenre("alternative", 1f))), untaggable = listOf("Nobody Test"))

        val unasked = artistsNotAskedAbout(
            listOf(
                track(1, "Birds Test", "Nobody Test"), // asked, no genre; Elbow was not asked about
                track(2, "Airbag", "Fresh Artist feat. X"),
                track(3, "Other", "fresh artist"), // the same act
                track(4, "No artist", ""),
            ),
            asked,
        )

        assertThat(unasked).containsExactly("elbow", "fresh artist")
    }
}
