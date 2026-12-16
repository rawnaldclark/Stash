package com.stash.core.model

import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import org.junit.Test

/**
 * The one rule for what a playing song shows ([CatalogDisplay.shown]), over a broad set of rows as
 * YouTube writes them and of catalog answers: the catalog's own words when a trusted catalog's audio
 * is heard, the row otherwise, and never a "cleaned" title.
 */
class CatalogDisplayTest {

    private val frame = "https://i.ytimg.com/vi/abc123/maxresdefault.jpg"
    private val cover = "https://covers.example/album/1280.jpg"

    private fun row(title: String, artist: String = "Some Channel", album: String = "", art: String? = frame) =
        ShownDetails(title, artist, album, art)

    /** Titles as YouTube uploads carry them: the noise a catalog title never has. */
    private val noisy = listOf(
        "Song (Official Audio)",
        "Song (Official Video)",
        "Song [HD]",
        "Artist - Song (Official Music Video)",
        "\"Song\" (Official Video)",
        "Song | Official Audio",
        "Song (Lyrics)",
        "Song (Visualizer)",
        "Artist - Song [4K Remaster]",
        "SONG // official audio",
        "Artist – Song (Audio)",
        "Song (feat. Other) [Official Lyric Video]",
        "  Song  ",
    )

    /** Channel names YouTube gives as the artist. */
    private val channels = listOf("Artist - Topic", "ArtistVEVO", "Artist Official", "Some Label Records", "")

    @Test fun `a catalog's title and artist are shown for every noisy row`() {
        val catalog = CatalogDetails.of("Song", "Artist", "The Album", cover)
        for (title in noisy) for (channel in channels) {
            val shown = CatalogDisplay.shown(row(title, channel), catalog, "tidal")
            assertWithMessage("$title / $channel").that(shown).isEqualTo(ShownDetails("Song", "Artist", "The Album", cover))
        }
    }

    @Test fun `without a catalog every noisy row is shown as it is`() {
        for (title in noisy) for (channel in channels) {
            val row = row(title, channel)
            assertWithMessage("$title / $channel").that(CatalogDisplay.shown(row, null, "tidal")).isSameInstanceAs(row)
        }
    }

    /** A catalog's version words are the recording's name: shown whole, never trimmed to the "song". */
    @Test fun `the catalog's own version words are shown exactly`() {
        val versions = listOf(
            "Song (Remastered 2011)",
            "Song (Live)",
            "Song (Live at Wembley Stadium, 1986)",
            "Song (Acoustic)",
            "Song (Sped Up)",
            "Song (Taylor's Version)",
            "Song (Taylor's Version) [From The Vault]",
            "Song - A COLORS SHOW",
            "Song (Remix)",
            "Song (feat. Other) [Someone Remix]",
            "Song (Instrumental)",
            "Song - 2011 Remaster",
            "Song (Demo)",
            "Song, Pt. 2",
            "Song (Slowed + Reverb)",
            "Song (Radio Edit)",
        )
        for (version in versions) {
            val shown = CatalogDisplay.shown(row("Song (Official Video)"), CatalogDetails.of(version, "Artist"), "tidal")
            assertWithMessage(version).that(shown.title).isEqualTo(version)
        }
    }

    /**
     * A row that names a version is shown as that version unless a catalog's audio is heard, and
     * then as what the catalog calls ITS audio: a wrong match shows itself, it is never papered over.
     */
    @Test fun `a version row is never shown as another version by the rule itself`() {
        val versionRows = listOf(
            "Song (Live)", "Song (Remix)", "Song (Acoustic)", "Song (Sped Up)", "Song (Taylor's Version)",
            "Song | A COLORS SHOW", "Song (Remastered 2011)",
        )
        for (title in versionRows) {
            // No match (the matcher refused the studio cut for a version row): the row stays.
            assertWithMessage("$title, no match").that(CatalogDisplay.shown(row(title), null, null).title).isEqualTo(title)
            // YouTube plays it: the row stays, whatever details ride along.
            assertWithMessage("$title, youtube").that(
                CatalogDisplay.shown(row(title), CatalogDetails.of("Song", "Artist"), "youtube").title,
            ).isEqualTo(title)
            // The catalog's own cut of that version plays: its words, version included.
            assertWithMessage("$title, same version").that(
                CatalogDisplay.shown(row(title), CatalogDetails.of(title, "Artist"), "qbdlx").title,
            ).isEqualTo(title)
            // A wrong match (the studio cut for a version row) is SHOWN as the studio cut: what is heard.
            assertWithMessage("$title, wrong match").that(
                CatalogDisplay.shown(row(title), CatalogDetails.of("Song", "Artist"), "tidal").title,
            ).isEqualTo("Song")
        }
    }

    @Test fun `only a catalog's origin shows its details`() {
        val catalog = CatalogDetails.of("Song", "Artist", "Album", cover)
        val row = row("Artist - Song (Official Video)", "ArtistVEVO")
        val trusted = listOf("tidal", "qbdlx", "file", "addon:official-catalog", "addon:x")
        val never = listOf(null, "", "youtube", "jiosaavn", "soundcloud", "cloud", "addon:", "TIDAL", "antra", "kennyy", "unknown")
        for (origin in trusted) {
            assertWithMessage("$origin").that(CatalogDisplay.shown(row, catalog, origin).title).isEqualTo("Song")
            assertWithMessage("$origin").that(CatalogDisplay.isCatalogOrigin(origin)).isTrue()
        }
        for (origin in never) {
            assertWithMessage("$origin").that(CatalogDisplay.shown(row, catalog, origin)).isSameInstanceAs(row)
            assertWithMessage("$origin").that(CatalogDisplay.isCatalogOrigin(origin)).isFalse()
        }
    }

    @Test fun `a catalog answer without a cover still shows its title and keeps the row's cover`() {
        val shown = CatalogDisplay.shown(row("Song (Official Audio)", art = frame), CatalogDetails.of("Song", "Artist"), "tidal")
        assertThat(shown).isEqualTo(ShownDetails("Song", "Artist", "", frame))
    }

    @Test fun `each part the catalog did not give stays the row's`() {
        val row = ShownDetails("Row title", "Row artist", "Row album", "/kept/cover.jpg")
        assertThat(CatalogDisplay.shown(row, CatalogDetails("Song"), "tidal"))
            .isEqualTo(ShownDetails("Song", "Row artist", "Row album", "/kept/cover.jpg"))
        assertThat(CatalogDisplay.shown(row, CatalogDetails("Song", " ", " ", " "), "tidal"))
            .isEqualTo(ShownDetails("Song", "Row artist", "Row album", "/kept/cover.jpg"))
        assertThat(CatalogDisplay.shown(row, CatalogDetails("Song", "Artist", "Album", cover), "tidal"))
            .isEqualTo(ShownDetails("Song", "Artist", "Album", cover))
    }

    /** A kept file or an album cover the row already has is replaced too: the cover is the audio's. */
    @Test fun `the catalog's cover replaces any cover the row has`() {
        val catalog = CatalogDetails.of("Song", "Artist", null, cover)
        for (art in listOf(null, "", frame, "/data/user/0/app/files/downloaded_art/ab.jpg", "https://lh3.googleusercontent.com/x=w544", "https://i.scdn.co/image/abc")) {
            assertWithMessage("$art").that(CatalogDisplay.shown(row("Song", art = art), catalog, "tidal").art).isEqualTo(cover)
        }
    }

    @Test fun `a catalog with a blank title shows the row`() {
        val row = row("Song (Lyrics)")
        assertThat(CatalogDisplay.shown(row, CatalogDetails("   ", "Artist", "Album", cover), "tidal")).isSameInstanceAs(row)
        assertThat(CatalogDetails.of(" ", "Artist")).isNull()
        assertThat(CatalogDetails.of(null, "Artist")).isNull()
    }

    @Test fun `details are trimmed and blanks count as not said`() {
        assertThat(CatalogDetails.of("  Song (Live) ", " Artist ", "  ", ""))
            .isEqualTo(CatalogDetails("Song (Live)", "Artist", null, null))
    }

    @Test fun `a track draws its catalog's words and keeps its own`() {
        val row = Track(id = 7, title = "Artist - Song (Official Video)", artist = "ArtistVEVO", album = "", albumArtUrl = frame, albumArtPath = "/kept.jpg")
        assertThat(row.shownTitle).isEqualTo(row.title)
        assertThat(row.shownArtist).isEqualTo(row.artist)
        assertThat(row.shownAlbum).isEqualTo("")
        assertThat(row.shownArt).isEqualTo("/kept.jpg")

        val playing = row.copy(playingAs = CatalogDetails("Song", "Artist", "Album", cover))
        assertThat(playing.shownTitle).isEqualTo("Song")
        assertThat(playing.shownArtist).isEqualTo("Artist")
        assertThat(playing.shownAlbum).isEqualTo("Album")
        assertThat(playing.shownArt).isEqualTo(cover)
        // The row's identity is untouched.
        assertThat(playing.id).isEqualTo(7)
        assertThat(playing.title).isEqualTo("Artist - Song (Official Video)")
        assertThat(playing.artist).isEqualTo("ArtistVEVO")

        val partial = row.copy(playingAs = CatalogDetails("Song"))
        assertThat(partial.shownArtist).isEqualTo("ArtistVEVO")
        assertThat(partial.shownAlbum).isEqualTo("")
        assertThat(partial.shownArt).isEqualTo("/kept.jpg")
    }
}
