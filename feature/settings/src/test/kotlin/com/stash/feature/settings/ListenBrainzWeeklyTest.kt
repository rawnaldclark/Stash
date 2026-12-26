package com.stash.feature.settings

import com.google.common.truth.Truth.assertThat
import com.stash.core.data.listenbrainz.ListenBrainzPlaylistClient.Weekly
import com.stash.core.data.listenbrainz.ListenBrainzPlaylistKind
import com.stash.core.data.listenbrainz.ListenBrainzPlaylistSummary
import com.stash.feature.settings.components.ListenBrainzWeekly
import com.stash.feature.settings.components.ListenBrainzWeeklyPlaylist
import com.stash.feature.settings.components.weeklyTitle
import org.junit.Test

/** What the ListenBrainz card shows of the weekly playlists (issue #1113). */
class ListenBrainzWeeklyTest {

    private val mbid = "11111111-1111-4111-8111-111111111111"

    @Test fun `this week's playlists become rows that open their page`() {
        val answer = Weekly.Ok("rob", listOf(ListenBrainzPlaylistSummary(mbid, "Weekly Jams for rob", ListenBrainzPlaylistKind.WEEKLY_JAMS, null)))

        assertThat(ListenBrainzPlaylistsViewModel.weeklyOf(answer)).isEqualTo(
            ListenBrainzWeekly.Ready(
                listOf(ListenBrainzWeeklyPlaylist(ListenBrainzPlaylistKind.WEEKLY_JAMS, "https://listenbrainz.org/playlist/$mbid/")),
            ),
        )
    }

    @Test fun `no playlists yet, no token, and no answer each show as such`() {
        assertThat(ListenBrainzPlaylistsViewModel.weeklyOf(Weekly.Ok("rob", emptyList()))).isEqualTo(ListenBrainzWeekly.NoneYet)
        assertThat(ListenBrainzPlaylistsViewModel.weeklyOf(Weekly.NotConnected)).isEqualTo(ListenBrainzWeekly.Hidden)
        assertThat(ListenBrainzPlaylistsViewModel.weeklyOf(Weekly.Unavailable)).isEqualTo(ListenBrainzWeekly.Unavailable)
    }

    @Test fun `each kind has its own row title`() {
        assertThat(ListenBrainzPlaylistKind.entries.map(::weeklyTitle).toSet()).hasSize(ListenBrainzPlaylistKind.entries.size)
    }
}
