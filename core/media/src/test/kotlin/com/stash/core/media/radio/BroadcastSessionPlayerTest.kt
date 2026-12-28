package com.stash.core.media.radio

import android.os.Looper
import androidx.media3.common.C
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.common.SimpleBasePlayer
import com.google.common.truth.Truth.assertThat
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class BroadcastSessionPlayerTest {
    private class Local(var tags: MediaMetadata) : SimpleBasePlayer(Looper.getMainLooper()) {
        var playing = false
        var rejoined = 0
        fun refresh() = invalidateState()

        override fun handleSetPlayWhenReady(playWhenReady: Boolean): ListenableFuture<*> {
            playing = playWhenReady
            return Futures.immediateVoidFuture()
        }

        override fun handleSeek(mediaItemIndex: Int, positionMs: Long, seekCommand: Int): ListenableFuture<*> {
            if (positionMs == C.TIME_UNSET) rejoined++
            return Futures.immediateVoidFuture()
        }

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

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    @Test fun `Play soon after a pause goes on, and after a longer one joins the station where it is now`() {
        val local = Local(InternetStation("Jazz FM", "https://fm.example.org/live").mediaItem().mediaMetadata).apply { playing = true }
        var now = 1_000L
        val session = BroadcastSessionPlayer(local) { now }
        session.pause(); idle()
        now += BroadcastSessionPlayer.REJOIN_AFTER_MS - 1
        session.play(); idle()
        assertThat(local.playing).isTrue()
        assertThat(local.rejoined).isEqualTo(0)

        // Paused by something else (a call), and played from a button here: it counts from that pause
        local.playing = false
        local.refresh(); idle()
        now += BroadcastSessionPlayer.REJOIN_AFTER_MS
        session.play(); idle()
        assertThat(local.playing).isTrue()
        assertThat(local.rejoined).isEqualTo(1)
    }

    @Test fun `once the station ends it lets go of the player, and takes the next station`() {
        val meta = InternetStation("Jazz FM", "https://fm.example.org/live").mediaItem().mediaMetadata
        val session = BroadcastSessionPlayer(Local(meta))
        assertThat(session.mediaItemCount).isEqualTo(1)
        session.rest(); idle()
        assertThat(session.mediaItemCount).isEqualTo(0)
        session.follow(Local(InternetStation("City FM", "https://city.example.org/live").mediaItem().mediaMetadata)); idle()
        assertThat(session.mediaItemCount).isEqualTo(1)
        assertThat(session.mediaMetadata.station).isEqualTo("City FM") // its title over a real player: StashPlaybackServiceStationTest
    }
}
