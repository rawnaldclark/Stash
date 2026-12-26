package com.stash.core.data.weblink.merge

import com.google.common.truth.Truth.assertThat
import com.stash.core.data.weblink.handoff.WireSong
import org.junit.Test

/** #1110: a computer's plain copy of a list a service syncs on the phone is recognised by name and most of its songs. */
class ServiceListCopyTest {
    private fun s(vararg t: String) = t.map { WireSong(it, "Artist") }

    private fun copy(hereName: String, here: List<WireSong>, thereName: String, there: List<WireSong>) =
        FirstMerge.copyOfServiceList(hereName, here, thereName, there)

    @Test fun `the same name and songs, in any order, is a copy`() {
        assertThat(copy("Chill", s("A", "B", "C"), "Chill", s("C", "A", "B"))).isTrue()
    }

    @Test fun `the name compares folded`() {
        assertThat(copy("Chill Vibes", s("A"), "  chill vibes ", s("A"))).isTrue()
    }

    @Test fun `the service's list moved on since the copy was taken - still a copy while half the songs are shared`() {
        // Spotify added two songs and dropped one since the computer took the phone's library.
        assertThat(copy("Daily Mix 1", s("A", "B", "C", "E", "F"), "Daily Mix 1", s("A", "B", "C", "D"))).isTrue()
    }

    @Test fun `a playlist of that name with mostly other songs is not a copy`() {
        assertThat(copy("Gym", s("A", "B", "C", "D"), "Gym", s("A", "X", "Y", "Z"))).isFalse()
    }

    @Test fun `another name is never a copy`() {
        assertThat(copy("Gym", s("A"), "Run", s("A"))).isFalse()
    }

    @Test fun `two empty lists match, an empty one never matches one with songs`() {
        assertThat(copy("Empty", emptyList(), "Empty", emptyList())).isTrue()
        assertThat(copy("Empty", emptyList(), "Empty", s("A"))).isFalse()
        assertThat(copy("Empty", s("A"), "Empty", emptyList())).isFalse()
    }
}
