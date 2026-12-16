package com.stash.core.data.db

import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import org.junit.Test

/**
 * The MATCH built from typed text: plain quoted words, a prefix star on the last one only, and nothing of the
 * typed text left that full-text search could read as syntax. The database test
 * ([com.stash.core.data.db.dao.TrackDaoSongCardSearchTest]) runs the same inputs against a real index.
 */
class FtsPrefixMatchTest {

    @Test
    fun `every word is quoted and only the last is a prefix`() {
        assertThat(ftsPrefixMatch("nigh")).isEqualTo("\"nigh*\"")
        assertThat(ftsPrefixMatch("  frank   nigh ")).isEqualTo("\"frank\" \"nigh*\"")
    }

    @Test
    fun `operator characters are separators, never syntax`() {
        val cases = mapOf(
            "\"nigh" to "\"nigh*\"",
            "nigh\"" to "\"nigh*\"",
            "nigh*" to "\"nigh*\"",
            "nigh**" to "\"nigh*\"",
            "-nigh" to "\"nigh*\"",
            "^nigh" to "\"nigh*\"",
            "(nigh)" to "\"nigh*\"",
            "title:nigh" to "\"title\" \"nigh*\"",
            "ok -computer" to "\"ok\" \"computer*\"",
            "ok*computer" to "\"ok\" \"computer*\"",
            "AC/DC" to "\"AC\" \"DC*\"",
            "don't" to "\"don\" \"t*\"",
            "nigh;DROP TABLE tracks" to "\"nigh\" \"DROP\" \"TABLE\" \"tracks*\"",
            "100% _x_ \\y" to "\"100\" \"x\" \"y*\"",
        )
        cases.forEach { (typed, match) -> assertWithMessage(typed).that(ftsPrefixMatch(typed)).isEqualTo(match) }
    }

    @Test
    fun `operator words are quoted, so they are plain words`() {
        assertThat(ftsPrefixMatch("nights OR computer")).isEqualTo("\"nights\" \"OR\" \"computer*\"")
        assertThat(ftsPrefixMatch("a NEAR b AND c NOT d"))
            .isEqualTo("\"a\" \"NEAR\" \"b\" \"AND\" \"c\" \"NOT\" \"d*\"")
    }

    @Test
    fun `text with no letter or digit asks nothing`() {
        listOf("", "   ", "\"", "*", "-", ":", "\"*\"", "()", "^", "''", "—", "🎵").forEach { typed ->
            assertWithMessage(typed).that(ftsPrefixMatch(typed)).isNull()
        }
    }

    @Test
    fun `letters of any script keep their accents and stay one word`() {
        assertThat(ftsPrefixMatch("Beyoncé")).isEqualTo("\"Beyoncé*\"")
        // A decomposed accent (e + combining acute) stays inside its word.
        assertThat(ftsPrefixMatch("Beyonce\u0301 halo")).isEqualTo("\"Beyonce\u0301\" \"halo*\"")
        assertThat(ftsPrefixMatch("夜に")).isEqualTo("\"夜に*\"")
        // A letter beyond the first 65,536 (a surrogate pair) is a letter, not two separators.
        assertThat(ftsPrefixMatch("\uD840\uDC0B")).isEqualTo("\"\uD840\uDC0B*\"")
    }
}
