package com.stash.core.media.radio

import com.google.common.truth.Truth.assertThat
import org.junit.Test

class InternetRadioTest {
    @Test fun `a station is one public stream with a usable name, never a private or cleartext URL`() {
        val stations = parseStations(
            """[
                {"name":" Jazz FM ","country":"UK","tags":"jazz,music","codec":"AAC","url_resolved":"https://radio.example.org/live","hls":1},
                {"name":"Duplicate","url":"https://radio.example.org/live"},
                {"name":"Local","url":"https://127.0.0.1/live"},
                {"name":"Insecure","url":"http://radio.example.org/old"},
                {"name":"Credentials","url":"https://user:pass@radio.example.org/live"},
                {"url_resolved":"http://example.com/old","url":"https://other.example.org/audio"}
            ]""",
        )
        assertThat(stations).containsExactly(
            InternetStation("Jazz FM", "https://radio.example.org/live", "UK · jazz · AAC", hls = true),
            InternetStation("other.example.org", "https://other.example.org/audio"),
        ).inOrder()
    }

    @Test fun `a pasted stream keeps its port and query but does not use the secret in the label`() {
        val station = InternetStation.direct(" https://fm.example.com:8443/live?key=abc ")
        assertThat(station?.name).isEqualTo("fm.example.com")
        assertThat(station?.url).isEqualTo("https://fm.example.com:8443/live?key=abc")
        assertThat(InternetStation.direct("file:///music")).isNull()
        assertThat(InternetStation.direct("https://router.local/audio")).isNull()
    }

    @Test fun `ICY and separate title and artist tags identify the playing song only once`() {
        assertThat(broadcastInfo("FM", " Artist - Song ", null, false).nowPlaying).isEqualTo("Artist - Song")
        assertThat(broadcastInfo("FM", "Song", "Artist", false).nowPlaying).isEqualTo("Artist - Song")
        assertThat(broadcastInfo("FM", "Artist - Song", "Artist", false).nowPlaying).isEqualTo("Artist - Song")
        assertThat(broadcastInfo("FM", "Next", "Band", false).nowPlaying).isEqualTo("Band - Next")
    }

    @Test fun `no metadata, a station name or a failed stream must not be presented as a song`() {
        assertThat(broadcastInfo("FM", "Title by Artist - Station on radio.example.com", null, false).nowPlaying)
            .isEqualTo("Title by Artist")
        assertThat(broadcastInfo("FM", "Band - Song - Station on radio.example.com", null, false).nowPlaying)
            .isEqualTo("Band - Song")
        for (text in listOf(null, " ", " FM ", "fm", "Tracklist: https://radio.example.org/")) {
            assertThat(broadcastInfo("FM", text, "Band", false).nowPlaying).isNull()
        }
        assertThat(broadcastInfo("FM", "Old song", null, true).nowPlaying).isNull()
    }
}
