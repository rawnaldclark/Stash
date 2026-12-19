package com.stash.core.media.radio

import android.os.Looper
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.common.SimpleBasePlayer
import com.google.common.truth.Truth.assertThat
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class BroadcastSessionPlayerTest {
    private class Local(var tags: MediaMetadata) : SimpleBasePlayer(Looper.getMainLooper()) {
        var playing = false
        fun refresh() = invalidateState()

        override fun getState(): State = State.Builder()
            .setAvailableCommands(Player.Commands.Builder().addAllCommands().build())
            .setPlaylist(listOf(MediaItemData.Builder("id").setMediaMetadata(tags).build()))
            .setCurrentMediaItemIndex(0)
            .setPlayWhenReady(playing, Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST)
            .setPlaybackState(Player.STATE_READY)
            .build()
    }

    @Test fun `controls show the station immediately and alongside changing songs, forwarding playback events`() {
        val station = InternetStation("Jazz FM", "https://fm.example.org/live").mediaItem().mediaMetadata
        val local = Local(station)
        val session = BroadcastSessionPlayer(local)
        assertThat(session.mediaMetadata.title).isEqualTo("Jazz FM")
        val updates = mutableListOf<MediaMetadata>()
        var started = false
        session.addListener(object : Player.Listener {
            override fun onMediaMetadataChanged(mediaMetadata: MediaMetadata) {
                updates.add(mediaMetadata)
            }
            override fun onIsPlayingChanged(isPlaying: Boolean) {
                started = isPlaying
            }
        })
        local.playing = true
        local.tags = station.buildUpon().setTitle("Band - First").build()
        local.refresh()
        shadowOf(Looper.getMainLooper()).idle()
        assertThat(started).isTrue()
        local.tags = station.buildUpon().setArtist("Duo").setTitle("Next").build()
        local.refresh()
        shadowOf(Looper.getMainLooper()).idle()
        assertThat(updates.map { it.title }).containsExactly("Band - First", "Duo - Next").inOrder()
        assertThat(updates.map { it.artist }).containsExactly("Jazz FM", "Jazz FM")
        assertThat(broadcastInfo("Jazz FM", "Duo - Next", "Jazz FM", false).nowPlaying).isEqualTo("Duo - Next")
        val music = MediaMetadata.Builder().setTitle("Ordinary music").build()
        session.follow(Local(music))
        assertThat(session.mediaMetadata).isEqualTo(music)
    }
}
