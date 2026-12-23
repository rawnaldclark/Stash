package com.stash.core.data.weblink.merge

import com.google.common.truth.Truth.assertThat
import com.stash.core.data.weblink.handoff.WireSong
import com.stash.core.model.weblink.Hlc
import org.junit.Test

/**
 * [LikesMerge.diff] and [LikesMerge.apply] with the phone's note beside a base record ([LikeRec.listed]): a phone decides a service of
 * a like only when its own list has held the song. The rule without the note is the shared vectors' ([SyncMergeVectorsTest]).
 */
class LikesMergeListedTest {
    private val at = Hlc(5_000, 0, "d_me000000")
    private val old = Hlc(1_000, 0, "d_other000")

    /** The services this phone has a Liked Songs list of (none of SoundCloud). */
    private val owns = setOf("stash", "spotify", "youtube")

    private fun s(t: String) = WireSong(t, "Artist")
    private fun base(title: String, likedOn: List<String>?, listed: List<String>?) = LikeRec(s(title), true, old, likedOn, listed)
    private fun List<LikeRec<WireSong>>.said() = map { Triple(it.s.title, it.on, it.likedOn) }

    @Test fun `of a like that isn't here a phone takes back what its own lists held, and the heart`() {
        val base = listOf(
            base("Another phone's", listOf("spotify"), emptyList()),
            base("This phone's", listOf("spotify"), listOf("spotify")),
            base("On two services, one of them here", listOf("spotify", "youtube"), listOf("youtube")),
            base("Heart, and another phone's", listOf("stash", "spotify"), emptyList()),
            base("Heart", listOf("stash"), emptyList()),
            base("From before origins", null, emptyList()),
            base("Its list is no longer here", listOf("soundcloud"), listOf("soundcloud")),
            base("On a service this version doesn't know", emptyList(), emptyList()),
        )
        assertThat(LikesMerge.diff(base, emptyList(), at, owns).said()).containsExactly(
            Triple("This phone's", false, null),
            Triple("On two services, one of them here", true, listOf("spotify")),
            Triple("Heart, and another phone's", true, listOf("spotify")),
            Triple("Heart", false, null),
            Triple("From before origins", false, null),
        ).inOrder()
    }

    @Test fun `a like that is here keeps another phone's word, and sends nothing when that is all that differs`() {
        val base = listOf(
            base("Another phone's Spotify", listOf("stash", "spotify"), emptyList()),
            base("Taken off this phone's Spotify", listOf("stash", "spotify"), listOf("spotify")),
            base("Hearted here now", listOf("spotify"), emptyList()),
            base("On YouTube Music here now", listOf("stash", "spotify"), emptyList()),
        )
        val liked = listOf(
            LikedSong(s("Another phone's Spotify"), likedOn = listOf("stash")),
            LikedSong(s("Taken off this phone's Spotify"), likedOn = listOf("stash")),
            LikedSong(s("Hearted here now"), likedOn = listOf("stash")),
            LikedSong(s("On YouTube Music here now"), likedOn = listOf("stash", "youtube")),
        )
        assertThat(LikesMerge.diff(base, liked, at, owns).said()).containsExactly(
            Triple("Taken off this phone's Spotify", true, listOf("stash")),
            Triple("Hearted here now", true, listOf("stash", "spotify")),
            Triple("On YouTube Music here now", true, listOf("stash", "spotify", "youtube")),
        ).inOrder()
    }

    @Test fun `without the note every service with a list here counts, one this version doesn't know never does`() {
        val base = listOf(base("Spotify", listOf("spotify"), null), base("SoundCloud", listOf("soundcloud"), null), base("Not known", emptyList(), null))
        assertThat(LikesMerge.diff(base, emptyList(), at, owns).said()).containsExactly(Triple("Spotify", false, null))
        // The computer and the web take everything in, so there a like that is gone is an unlike whatever it says.
        assertThat(LikesMerge.diff(base, emptyList(), at).said().map { it.second }).containsExactly(false, false, false)
    }

    @Test fun `an op notes the services this phone's own lists have, not those it only passes on`() {
        val base = listOf(
            base("Hearted here now", listOf("spotify"), emptyList()),
            base("Off YouTube Music here", listOf("spotify", "youtube"), listOf("youtube")),
            LikeRec(s("Unliked before"), false, old),
        )
        val liked = listOf(
            LikedSong(s("New"), likedOn = listOf("stash", "spotify")),
            LikedSong(s("Hearted here now"), likedOn = listOf("stash", "youtube")),
            LikedSong(s("Unliked before"), likedOn = listOf("stash", "spotify")),
        )
        val ops = LikesMerge.diff(base, liked, at, owns)
        assertThat(ops.associate { it.s.title to it.listed }).containsExactly(
            "New", listOf("spotify"),
            "Hearted here now", listOf("youtube"),
            "Unliked before", listOf("spotify"),
            "Off YouTube Music here", emptyList<String>(),
        )
        // And so they enter the base; nothing is left to say.
        val next = LikesMerge.apply(base, ops)
        assertThat(next.associate { it.s.title to it.listed }).isEqualTo(ops.associate { it.s.title to it.listed })
        assertThat(LikesMerge.diff(next, liked, at.copy(wall = 6_000), owns)).isEmpty()
    }

    @Test fun `the likes this phone could take back are the hearts and those its own lists have held`() {
        val base = listOf(
            base("Heart", listOf("stash"), emptyList()),
            base("From before origins", null, emptyList()),
            base("Heart, and another phone's", listOf("stash", "spotify"), emptyList()),
            base("This phone's", listOf("spotify"), listOf("spotify")),
            base("Another phone's", listOf("spotify"), emptyList()),
            base("Its list is no longer here", listOf("soundcloud"), listOf("soundcloud")),
            base("On a service this version doesn't know", emptyList(), emptyList()),
            LikeRec(s("Unliked"), false, old),
        )
        assertThat(LikesMerge.decided(base, owns)).isEqualTo(4)
        assertThat(LikesMerge.decided(base.map { it.copy(listed = null) }, owns)).isEqualTo(5) // without the note Spotify counts
    }

    @Test fun `the base's note goes with the record - a fill leaves it, an unlike ends it, an older op changes nothing`() {
        val state = listOf(base("Filled", null, listOf("spotify")), base("Unliked", listOf("spotify"), listOf("spotify")), base("Newer here", listOf("stash"), listOf("youtube")))
        val ops = listOf(
            LikeRec(s("Filled"), true, old, listOf("spotify")),
            LikeRec(s("Unliked"), false, at),
            LikeRec(s("Newer here"), true, Hlc(1, 0, "d_other000"), listOf("spotify"), listOf("spotify")),
        )
        assertThat(LikesMerge.apply(state, ops)).containsExactly(
            LikeRec(s("Filled"), true, old, listOf("spotify"), listOf("spotify")),
            LikeRec(s("Unliked"), false, at),
            state[2],
        ).inOrder()
    }

    @Test fun `the services among origins`() {
        assertThat(LikeOrigins.services(null)).isEmpty()
        assertThat(LikeOrigins.services(listOf("stash"))).isEmpty()
        assertThat(LikeOrigins.services(listOf("soundcloud", "tidal", "stash", "spotify", "spotify"))).containsExactly("spotify", "soundcloud").inOrder()
        assertThat(LikeOrigins.services(listOf("youtube"))).isSameInstanceAs(LikeOrigins.services(listOf("stash", "youtube")))
    }
}
