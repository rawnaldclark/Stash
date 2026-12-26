package com.stash.core.media

import android.content.Context
import androidx.annotation.StringRes
import com.stash.core.media.radio.RadioPick
import com.stash.core.model.RadioStartResult
import com.stash.core.model.Track
import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.flow.StateFlow
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Start radio from the Library: the song menus (Songs, playlists, Liked, albums, an artist's songs,
 * History) and Library's artist page. The same seeds the rest of the app uses: a song's menu starts
 * a song radio (RadioSeed.Song, as Search, Now Playing's queue and Your record do) and an artist
 * page starts an artist radio (RadioSeed.Artist, as Search's artist page does; without its browse
 * id, which Library doesn't have, the generator looks the artist up by name).
 *
 * Since recommendations v2 each call opens the Start a radio sheet on the song or the artist, and the
 * station starts from there: the calls return null (the sheet says itself why a station didn't start).
 * With "Start radio right away" on, the station starts at once instead ([PlayerRepository.requestRadio]):
 * [tuning] is true while it is built, and the player's toast says why one didn't start.
 */
interface RadioStarter {

    /** A station a radio button started at once is being built ([PlayerRepository.radioStarting]). Drives the tuning indicator. */
    val tuning: StateFlow<Boolean>

    /** A song radio seeded from [track]; nothing (null) while another start is [tuning]. */
    suspend fun fromSong(track: Track): String?

    /** An artist radio seeded from [artistName]; nothing (null) for a blank name or while [tuning]. */
    suspend fun fromArtist(artistName: String): String?

    companion object {
        /** The hint for a station that didn't start; null for [RadioStartResult.Started]. */
        @StringRes
        fun failureMessage(result: RadioStartResult): Int? = when (result) {
            RadioStartResult.Started -> null
            RadioStartResult.PlayerNotReady -> R.string.radio_failed_player_not_ready
            RadioStartResult.NoStation -> R.string.radio_failed_no_station
            RadioStartResult.DownloadMode -> R.string.radio_failed_download_mode
        }
    }
}

/** [RadioStarter] on the player. See RadioStarterTest. */
@Singleton
class PlayerRadioStarter @Inject constructor(
    private val playerRepository: PlayerRepository,
    @ApplicationContext private val context: Context,
) : RadioStarter {

    override val tuning: StateFlow<Boolean> get() = playerRepository.radioStarting

    // Recommendations v2: a radio button opens the Start a radio sheet on what it was tapped on. The station starts
    // from the sheet, which shows its own busy state and says itself why a station didn't start; with "Start radio
    // right away" on, the player starts it and toasts a failure itself. Either way there is no line to return.
    override suspend fun fromSong(track: Track): String? {
        playerRepository.requestRadio(
            RadioPick.Song(track.title, track.artist, track.youtubeId, track.albumArtPath ?: track.albumArtUrl),
        )
        return null
    }

    override suspend fun fromArtist(artistName: String): String? {
        val name = artistName.trim()
        if (name.isNotEmpty()) playerRepository.requestRadio(RadioPick.Artist(name))
        return null
    }
}

@Module
@InstallIn(SingletonComponent::class)
abstract class RadioStarterModule {
    @Binds
    abstract fun bindRadioStarter(impl: PlayerRadioStarter): RadioStarter
}
