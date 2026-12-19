package com.stash.core.media.tidal

import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import org.junit.Test

/** What Tidal really answered on a phone (12-19) for each song asked, and the answers that must not pass. */
class TidalMatchTest {
    private fun check(expected: Boolean, title: String, artist: String, ms: Long, gotTitle: String, gotArtist: String, gotMs: Long) {
        val got = TidalNow("TRACK::1", gotTitle, gotArtist, gotMs, TidalNow.State.PLAYING, 0, 0)
        assertWithMessage("$title by $artist -> $gotTitle by $gotArtist").that(TidalMatch.isSong(title, artist, ms, got)).isEqualTo(expected)
    }

    @Test fun `the right song in the words of either catalog`() {
        check(true, "Bohemian Rhapsody", "Queen", 354_000, "Bohemian Rhapsody", "Queen", 354_000)
        check(true, "Wolf Like Me", "TV on the Radio", 279_000, "Wolf Like Me", "TV On The Radio", 288_000)
        check(true, "Rusty Cage", "Soundgarden", 266_000, "Rusty Cage (Remastered 2016)", "Soundgarden", 266_000)
        check(true, "Tum Hi Ho", "Arijit Singh", 262_000, "Tum Hi Ho (From \"Aashiqui 2\")", "Arijit Singh", 262_000)
        check(true, "夜に駆ける", "YOASOBI", 261_000, "夜に駆ける", "YOASOBI", 261_000)
        check(true, "Группа крови", "Кино", 284_000, "Группа крови", "Кино", 284_000)
        check(true, "Intro", "xx", 128_000, "Intro", "The xx", 128_000)
        check(true, "Halo", "Beyonce", 261_000, "Halo", "Beyoncé", 261_000)
        check(true, "Superhero", "Metro Boomin, Future", 182_000, "Superhero (Heroes & Villains) [with Future]", "Metro Boomin", 182_000)
        check(true, "Midnight City (Eric Prydz Private Remix)", "M83", 0, "Midnight City (Eric Prydz Private Remix)", "M83", 361_000)
    }

    @Test fun `a music video's length says less`() {
        val lump = TidalNow("TRACK::1", "Lump", "The Presidents of the United States of America", 134_000, TidalNow.State.PLAYING, 0, 0)
        assertThat(TidalMatch.isSong("Lump", "The Presidents of the United States of America", 158_000, lump)).isFalse()
        assertThat(TidalMatch.isSong("Lump", "The Presidents of the United States of America", 158_000, lump, lengthIsTheSongs = false)).isTrue()
        assertThat(TidalMatch.isSong("Lump", "The Presidents of the United States of America", 720_000, lump, lengthIsTheSongs = false)).isFalse()
    }

    @Test fun `another song, artist, version or length`() {
        check(false, "Yellow (8-bit chiptune remix)", "xX_pixelfan_Xx", 0, "Stars (8bit Chiptune Markymix Remix)", "Haberdashery", 340_000)
        check(false, "Hurt", "Johnny Cash", 218_000, "Hurt", "Nine Inch Nails", 374_000)
        check(false, "Hello", "Adele", 0, "Hello", "Lionel Richie", 248_000)
        check(false, "Alive", "Pearl Jam", 341_000, "Alive (Live)", "Pearl Jam", 341_000)
        check(false, "Midnight City", "M83", 244_000, "Midnight City (Eric Prydz Private Remix)", "M83", 361_000)
        check(false, "Blue Monday", "New Order", 448_000, "Blue Monday", "New Order", 245_000)
    }
}
