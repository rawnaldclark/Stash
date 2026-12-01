package com.stash.app.di

import com.stash.core.media.PlayerRepository
import com.stash.data.download.backfill.TagPassGuard
import com.stash.data.download.files.SendToComputerCoordinator
import com.stash.data.download.files.SendToComputerState
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton

/**
 * Binds the guard the background tag-lookup pass asks before it rewrites a song's file. Lives in `:app` because
 * it is the first module that sees both the player (`:core:media`) and the send to a computer (`:data:download`).
 *
 * A song is in use while it is the one playing or loading, the one queued right after it (the player may already be
 * reading it), or while "Send to computer" is copying or handing files over: the pass leaves it and tries again later.
 */
@Module
@InstallIn(SingletonComponent::class)
object TagPassGuardModule {

    @Provides
    @Singleton
    fun provideTagPassGuard(
        player: PlayerRepository,
        send: SendToComputerCoordinator,
    ): TagPassGuard = TagPassGuard { trackId ->
        val sending = when (send.state.value) {
            SendToComputerState.Idle, is SendToComputerState.Finished, is SendToComputerState.Error -> false
            else -> true
        }
        val s = player.playerState.value
        val next = s.queue.getOrNull(s.currentIndex + 1)?.id
        sending || s.currentTrack?.id == trackId || next == trackId
    }
}
