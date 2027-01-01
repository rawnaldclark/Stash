package com.stash.core.data.listenbrainz

import com.google.common.truth.Truth.assertThat
import org.junit.Test

/**
 * JSPF as ListenBrainz serves it (issue #1113). The shapes follow MusicBrainz's JSPF extension: the kind of a troi-bot
 * playlist is its `source_patch`, nested under the playlist extension's `additional_metadata.algorithm_metadata`.
 */
class ListenBrainzPlaylistsTest {

    private val jams = "11111111-1111-4111-8111-111111111111"
    private val oldJams = "22222222-2222-4222-8222-222222222222"
    private val exploration = "33333333-3333-4333-8333-333333333333"
    private val roundUp = "44444444-4444-4444-8444-444444444444"

    private fun entry(mbid: String, title: String, date: String, patch: String?) = """
        { "playlist": {
            "title": "$title",
            "creator": "troi-bot",
            "identifier": "https://listenbrainz.org/playlist/$mbid",
            "date": "$date",
            "extension": { "${ListenBrainzPlaylists.PLAYLIST_EXTENSION}": {
                "created_for": "rob",
                "additional_metadata": ${if (patch == null) "{}" else """{ "algorithm_metadata": { "source_patch": "$patch" } }"""}
            } },
            "track": []
        } }
    """

    private val createdFor = """
        { "count": 4, "offset": 0, "playlist_count": 4, "playlists": [
            ${entry(jams, "Weekly Jams for rob, week of 2026-12-14 Mon", "2026-12-14T04:00:00.000000+00:00", "weekly-jams")},
            ${entry(exploration, "Weekly Exploration for rob, week of 2026-12-14 Mon", "2026-12-14T04:00:01.000000+00:00", "weekly-exploration")},
            ${entry(oldJams, "Weekly Jams for rob, week of 2026-12-07 Mon", "2026-12-07T04:00:00.000000+00:00", "weekly-jams")},
            ${entry(roundUp, "Top Discoveries of 2025 for rob", "2026-01-02T00:00:00.000000+00:00", "top-discoveries-of-2025")}
        ] }
    """

    @Test fun `the created for list reads each playlist's kind from its source patch`() {
        val list = ListenBrainzPlaylists.parseCreatedFor(createdFor)

        assertThat(list.map { it.mbid }).containsExactly(jams, exploration, oldJams, roundUp).inOrder()
        assertThat(list.map { it.kind }).containsExactly(
            ListenBrainzPlaylistKind.WEEKLY_JAMS,
            ListenBrainzPlaylistKind.WEEKLY_EXPLORATION,
            ListenBrainzPlaylistKind.WEEKLY_JAMS,
            ListenBrainzPlaylistKind.OTHER,
        ).inOrder()
        assertThat(list.first().url).isEqualTo("https://listenbrainz.org/playlist/$jams/")
    }

    @Test fun `the newest of each weekly kind is offered, and a round-up never is`() {
        val latest = ListenBrainzPlaylists.latestOfEachKind(ListenBrainzPlaylists.parseCreatedFor(createdFor))

        assertThat(latest.map { it.mbid }).containsExactly(jams, exploration).inOrder()
    }

    @Test fun `with no source patch the title says the kind, and an unknown patch is never guessed from the title`() {
        val body = """{ "playlists": [
            ${entry(jams, "Weekly Exploration for rob, week of 2026-12-14 Mon", "2026-12-14", null)},
            ${entry(oldJams, "Daily Jams for rob, 2026-12-20 Sun", "2026-12-20", null)},
            ${entry(exploration, "Weekly Jams for rob, but remixed", "2026-12-14", "some-new-patch")}
        ] }"""

        assertThat(ListenBrainzPlaylists.parseCreatedFor(body).map { it.kind }).containsExactly(
            ListenBrainzPlaylistKind.WEEKLY_EXPLORATION,
            ListenBrainzPlaylistKind.DAILY_JAMS,
            ListenBrainzPlaylistKind.OTHER,
        ).inOrder()
    }

    @Test fun `a playlist's songs keep their words, album, duration in ms and the matched release's cover`() {
        val body = """
            { "playlist": {
                "title": "Weekly Jams for rob, week of 2026-12-14 Mon",
                "creator": "troi-bot",
                "identifier": "https://listenbrainz.org/playlist/${jams.uppercase()}",
                "track": [
                  { "title": "Weird Fishes / Arpeggi", "creator": "Radiohead", "album": "In Rainbows", "duration": 318000,
                    "identifier": ["https://musicbrainz.org/recording/55555555-5555-4555-8555-555555555555"],
                    "extension": { "${ListenBrainzPlaylists.TRACK_EXTENSION}": {
                        "additional_metadata": { "caa_release_mbid": "66666666-6666-4666-8666-666666666666" } } } },
                  { "title": "Teardrop", "creator": "Massive Attack",
                    "identifier": "https://musicbrainz.org/recording/77777777-7777-4777-8777-777777777777" },
                  { "title": "", "creator": "Nobody" },
                  { "title": "No artist" },
                  "not a track"
                ]
            } }
        """

        val playlist = ListenBrainzPlaylists.parsePlaylist(body)!!

        assertThat(playlist.mbid).isEqualTo(jams)
        assertThat(playlist.kind).isEqualTo(ListenBrainzPlaylistKind.WEEKLY_JAMS)
        assertThat(playlist.creator).isEqualTo("troi-bot")
        assertThat(playlist.songs.map { it.title to it.artist })
            .containsExactly("Weird Fishes / Arpeggi" to "Radiohead", "Teardrop" to "Massive Attack").inOrder()
        val first = playlist.songs.first()
        assertThat(first.album).isEqualTo("In Rainbows")
        assertThat(first.durationMs).isEqualTo(318_000L)
        assertThat(first.artwork)
            .containsExactly("https://coverartarchive.org/release/66666666-6666-4666-8666-666666666666/front-250")
        assertThat(playlist.songs[1].album).isNull()
        assertThat(playlist.songs[1].artwork).isEmpty()
    }

    @Test fun `anything that is not a playlist reads as nothing, never an error`() {
        assertThat(ListenBrainzPlaylists.parsePlaylist("not json")).isNull()
        assertThat(ListenBrainzPlaylists.parsePlaylist("""{ "playlist": { "title": "No identifier" } }""")).isNull()
        assertThat(ListenBrainzPlaylists.parseCreatedFor("[]")).isEmpty()
        assertThat(ListenBrainzPlaylists.parseCreatedFor("""{ "playlists": [ { "playlist": { "title": "x" } }, 3 ] }""")).isEmpty()
    }

    @Test fun `a playlist with no title or songs still opens, named for ListenBrainz`() {
        val playlist = ListenBrainzPlaylists.parsePlaylist(
            """{ "playlist": { "identifier": "https://listenbrainz.org/playlist/$jams" } }""",
        )!!

        assertThat(playlist.title).isEqualTo("ListenBrainz playlist")
        assertThat(playlist.songs).isEmpty()
        assertThat(playlist.kind).isEqualTo(ListenBrainzPlaylistKind.OTHER)
    }
}
