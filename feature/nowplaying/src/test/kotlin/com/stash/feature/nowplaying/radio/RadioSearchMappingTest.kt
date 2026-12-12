package com.stash.feature.nowplaying.radio

import com.google.common.truth.Truth.assertThat
import com.stash.core.media.radio.RadioPick
import com.stash.data.ytmusic.model.ArtistSummary
import com.stash.data.ytmusic.model.SearchAllResults
import com.stash.data.ytmusic.model.SearchResultSection
import com.stash.data.ytmusic.model.TopResultItem
import com.stash.data.ytmusic.model.TrackSummary
import org.junit.Test

/** An online search result becomes what a station can start from: a RadioPick. */
class RadioSearchMappingTest {

    private fun track(id: String, title: String, artist: String, art: String? = "art-$id") =
        TrackSummary(videoId = id, title = title, artist = artist, album = null, durationSeconds = 200.0, thumbnailUrl = art)

    @Test
    fun `a song becomes a Song pick with its id and cover`() {
        val picks = listOf(track("v1", "Alison", "Slowdive")).toSongPicks()
        assertThat(picks).containsExactly(RadioPick.Song("Alison", "Slowdive", "v1", "art-v1"))
    }

    @Test
    fun `rows without an id, title or artist are left out, and repeats collapse`() {
        val picks = listOf(
            track("", "No id", "A"),
            track("v2", " ", "A"),
            track("v3", "T", ""),
            track("v4", "Souvlaki Space Station", "Slowdive"),
            track("v5", "souvlaki space station", "SLOWDIVE"),
        ).toSongPicks()
        assertThat(picks.map { it.ytVideoId }).containsExactly("v4")
    }

    @Test
    fun `songs are capped`() {
        val picks = (1..40).map { track("v$it", "T$it", "A") }.toSongPicks()
        assertThat(picks).hasSize(SEARCH_SONGS)
    }

    @Test
    fun `artists come from the top card and the Artists shelf as Artist picks`() {
        val top = ArtistSummary("UC1", "Slowdive", "top.jpg")
        val shelf = listOf(ArtistSummary("UC1", "Slowdive", "dup.jpg"), ArtistSummary("UC2", "Mojave 3", null), ArtistSummary("UC3", "", null))
        val results = SearchAllResults(
            listOf(
                SearchResultSection.Top(TopResultItem.ArtistTop(top)),
                SearchResultSection.Songs(listOf(track("v1", "T", "A"))),
                SearchResultSection.Artists(shelf),
            ),
        )
        assertThat(results.toArtistPicks()).containsExactly(
            RadioPick.Artist("Slowdive", "UC1", "top.jpg"),
            RadioPick.Artist("Mojave 3", "UC2", null),
        ).inOrder()
    }

    @Test
    fun `a search with no artists maps to none`() {
        assertThat(SearchAllResults(emptyList()).toArtistPicks()).isEmpty()
    }
}
