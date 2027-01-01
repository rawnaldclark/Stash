package com.stash.app.navigation
import androidx.annotation.StringRes
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.navigation.NavController
import androidx.navigation.NavDestination.Companion.hasRoute
import com.stash.core.ui.icons.StashNavIcons
import kotlinx.serialization.Serializable

enum class TopLevelDestination(val selectedIcon: ImageVector, val unselectedIcon: ImageVector, @StringRes val label: Int, val route: Any) {
    // One Iconsax "Broken" glyph per tab for both states, as in Namida; the bar tints it.
    HOME(StashNavIcons.Home, StashNavIcons.Home, com.stash.app.R.string.nav_home, HomeRoute),
    LIBRARY(StashNavIcons.Library, StashNavIcons.Library, com.stash.app.R.string.nav_library, LibraryRoute),
    SEARCH(StashNavIcons.Search, StashNavIcons.Search, com.stash.app.R.string.nav_search, SearchRoute),
    SYNC(StashNavIcons.Sync, StashNavIcons.Sync, com.stash.app.R.string.nav_sync, SyncRoute),
    SETTINGS(StashNavIcons.Settings, StashNavIcons.Settings, com.stash.app.R.string.nav_settings, SettingsRoute),
}

@Serializable data object HomeRoute
@Serializable data object LibraryRoute
@Serializable data object SearchRoute
@Serializable data object SyncRoute
@Serializable data object SettingsRoute
@Serializable data object NowPlayingRoute
@Serializable data class PlaylistDetailRoute(val playlistId: Long, val openShare: Boolean = false)
@Serializable data class ArtistDetailRoute(val artistName: String)
@Serializable data class AlbumDetailRoute(val albumName: String, val artistName: String)
@Serializable data class LikedSongsDetailRoute(val source: String? = null)
/**
 * Sync → Failed Matches. [focusTrackId]: the song to open "find it yourself" on, set by Now
 * Playing's "Find a better match" (the song was just flagged); null from the Sync tab.
 */
@Serializable data class FailedMatchesRoute(val focusTrackId: Long? = null)
@Serializable data object FailedDownloadsRoute
@Serializable data object DownloadManagementRoute
@Serializable data object BlockedSongsRoute
@Serializable data object EqualizerRoute
@Serializable data object LibraryHealthRoute
@Serializable data object ShrinkLibraryRoute
@Serializable data object PossibleDuplicatesRoute
@Serializable data object DiagnosticsPreviewRoute
@Serializable data object SettingsPlaybackRoute
@Serializable data object SettingsAudioQualityRoute
@Serializable data object SettingsLosslessSourcesRoute

/** Playing streams in the phone's own Tidal app: its setup page, full screen. */
@Serializable data object SettingsTidalAppRoute
/** Settings › Add-ons: the play order, each add-on's switch, Get add-ons (add-ons phase 4 §2.1). */
@Serializable data object SettingsAddonsRoute
/** One add-on's page (§2.9); [key]: its row in the play order, `tidal` or `addon:<id>`. Never a link. */
@Serializable data class SettingsAddonRoute(val key: String)

/** Settings › Add-ons › Mornye extensions; with a key, opened at that extension's settings, and with [verify] on its verification page. */
@Serializable data class SettingsMornyeRoute(val key: String? = null, val verify: Boolean = false)
/**
 * Add from a link (§2.2). [link]: a link shared to Stash or an official add-on's, read as the screen opens.
 * [replace]: the handle of the add-on whose link is being replaced, from its page.
 */
@Serializable data class SettingsAddonAddRoute(val link: String? = null, val replace: String? = null)
/** Settings › Accounts & Sync; [cloud]: opened from Your Stash's Cloud rows, Cloud storage is scrolled into view. */
@Serializable data class SettingsAccountsRoute(val cloud: Boolean = false)
/**
 * Settings › Library & Storage; [backup]: opened from Your Stash's Backups rows, the name of the
 * [com.stash.feature.settings.weblink.BackupShortcut] to start there.
 */
@Serializable data class SettingsLibraryStorageRoute(val backup: String? = null)
@Serializable data object SettingsAppearanceRoute
@Serializable data object SettingsHomeLayoutRoute
@Serializable data object SettingsAboutRoute
/** Settings › Audio & Quality › Output › Bluetooth codec. */
@Serializable data object SettingsBluetoothCodecRoute
@Serializable data class MixBuilderRoute(val recipeId: Long? = null)
/** Stash Bot. With [playlistId], a saved one is opened to be changed; 0 starts a new one, [ask] already typed in (never sent by itself). */
@Serializable data class MadeForYouRoute(val playlistId: Long = 0, val ask: String = "")
@Serializable data class SharedMixRoute(val shareId: String)
@Serializable data class SharedTrackRoute(val link: String)
/** A pasted or shared Spotify / YouTube link ([com.stash.core.data.link.MusicLinks]): its preview and Add to library. */
@Serializable data class LinkImportRoute(val link: String)
/** Library "+" › Import a playlist file: the picked document's content address, read into the same preview a link opens. */
@Serializable data class PlaylistFileRoute(val file: String)
/** [typed]: someone typed the code, so one that opens nothing may be a slip; a link's is a session that ended. */
@Serializable data class ListenJoinRoute(val code: String, val typed: Boolean = false)
/**
 * Settings › Library & Storage › Your Stash, the link's page (it was "Link Stash on the web"; owner decision D21); [link] is a
 * pairing link opened from outside (spec 2026-10-10 link-sync §2.2).
 */
@Serializable data class WebLinkRoute(val link: String? = null)
/**
 * The Stash account flow, full screen (plan 2026-11-29 A2): [start] is one of the settings feature's `AccountStart` places
 * (welcome, create, sign in, the steps a sign-up still owes, a new password, sign out everywhere, a new recovery code, the
 * likes question). Only navigated to while `BuildConfig.ACCOUNTS_ENABLED` is on.
 */
@Serializable data class AccountRoute(val start: String = "welcome")
// Community's routes. StashNavHost pops them while Community is off: a new one must join that check.
/** Community's See all (spec 2026-09-26 §3); [mine] opens it on Mine (after a live_limit). */
@Serializable data class CommunityRoute(val mine: Boolean = false)
@Serializable data class CommunityPostRoute(val postId: String)
/** Sessions: every station on the air (Sessions step 2). One of Community's routes. */
@Serializable data object SessionsRoute
/** Your station: this phone's own station (Sessions step 2). One of Community's routes. */
@Serializable data object YourStationRoute
/** A station's page, where its `…/s/{id}` link lands (Sessions step 2). One of Community's routes. */
@Serializable data class StationRoute(val stationId: String)

/**
 * History (Pick 3). [day] = an epoch-day to open on (a later Stats "busiest day" tap), or
 * [com.stash.feature.listening.history.HistoryViewModel.NO_DAY] for the newest listens. The
 * ViewModel reads it by this name.
 */
@Serializable data class ListeningHistoryRoute(val day: Long = -1L)

/**
 * Your listening (DESIGN.md wrapped-2026-10-18, Screen 1). [range] = a ListeningRange key ("7d",
 * "30d", "3m", "12m", "all"), null for the default (30 days). The ViewModel reads it by this name.
 */
@Serializable data class YourListeningRoute(val range: String? = null)

/**
 * Top songs / artists / albums / genres (Screen 2). [kind] = "songs", "artists", "albums" or "genres"; [range] as in
 * [YourListeningRoute]. The ViewModel reads both by these names.
 */
@Serializable data class TopRoute(val kind: String = "songs", val range: String? = null)

/**
 * The Recap story (Screen 3): [kind] "month" or "year", [year], and [month] 1..12 for a month (0
 * for a year). Full screen: the scaffold hides the mini player and tab bar. The ViewModel reads
 * the arguments by these names. [source] "lastfm" tells the connected Last.fm account's recap
 * (separate from Stash's own listening); anything else is Stash's own.
 */
@Serializable data class RecapRoute(val kind: String = "month", val year: Int = 0, val month: Int = 0, val source: String = "stash")

/**
 * Your record (feature:record): the bundled record from Stash on the web, in a WebView, and its Mixes tab. Full screen like
 * [RecapRoute]: the scaffold hides the mini player and the tab bar. [tab]: the tab to open on ("mixes": Home's Show all), else the
 * one picked last (RecordViewModel reads it by this name).
 */
@Serializable data class YourRecordRoute(val tab: String? = null)

/** Live radio: internet stations, from Home's card, the mini player and the media notification while one plays. */
@Serializable data object LiveRadioRoute

/** One of Your record's history mixes ("era:1693526400000", "year:2018", "week"): a normal screen, the mini player stays. */
@Serializable data class RecordMixRoute(val id: String)

/**
 * Opens Your record, from anywhere (Home's card and shelf, Settings, a finished import, a mix's page), and never again over itself:
 * an import finished over the record (its own "Bring your Spotify") has nothing to open, and a page opened from the record goes
 * back to that one, wherever it is in the back stack. Navigating to it again replaced its back-stack entry in place, which crashed
 * the app while the NavHost was the Haze source (StashScaffold now keeps the source off the NavHost). [mixes]: on its Mixes tab (a
 * record already open keeps its own).
 */
fun NavController.openRecord(mixes: Boolean = false) {
    if (currentDestination?.hasRoute<YourRecordRoute>() == true) return
    // Anywhere under the page showing: that record, as it was (never a second one, with a second WebView, over it)
    if (popBackStack<YourRecordRoute>(inclusive = false)) return
    navigate(YourRecordRoute(tab = if (mixes) "mixes" else null)) { launchSingleTop = true }
}

@Serializable
data class SearchArtistRoute(
    val artistId: String,
    val name: String,
    val avatarUrl: String? = null,
    val focusAlbum: String? = null,
)

@Serializable
data class SearchAlbumRoute(
    val browseId: String,
    val title: String,
    val artist: String,
    val thumbnailUrl: String?,
    val year: String?,
    // Which catalog this album came from — routes AlbumCache + the play path.
    // Defaulted so any pre-update back-stack entry still deserializes.
    val source: com.stash.data.ytmusic.model.AlbumSource =
        com.stash.data.ytmusic.model.AlbumSource.YOUTUBE,
    // #481: the Qobuz release's track count when the card knew it (Home's Qobuz
    // rows, the artist page's Qobuz albums). Qobuz sends no release type, so this
    // tells a single from an album. Defaulted like [source].
    val qobuzTrackCount: Int? = null,
    // A Tidal link that named a song: its id, to scroll to (with a blank [browseId], the album is found from it).
    val highlightTrack: String? = null,
)

/** "See all" Qobuz-playlist browse, filtered by the [genre] chip label ("All" = none). */
@Serializable
data class PlaylistBrowseRoute(val genre: String = "All")

/**
 * A mood's or a genre's page from Search's "Moods & moments" and "Genres": YouTube Music's songs, playlists and
 * albums for the tile named [title], opened with its [params] (`MoodViewModel` reads both by these property names).
 */
@Serializable
data class MoodRoute(val title: String, val params: String)

/** "See all" browse of one Home mix rail; [rail] is a [MixRail] name. */
@Serializable
data class MixBrowseRoute(val rail: String)

/**
 * Full-screen per-source playlist management; [source] is a [SyncSource] name. For Spotify,
 * [spotifyAccountId] picks an other Spotify account's page by its account id; 0 (no such id) is
 * the main account's. [everySpotifyAccount] is the page that lists every Spotify account's, for
 * picking what to save.
 */
@Serializable
data class ManagePlaylistsRoute(
    val source: String,
    val spotifyAccountId: Long = 0L,
    val everySpotifyAccount: Boolean = false,
)

/** The Sync tab's "History, blocked songs, undo" screen. */
@Serializable data object SyncHistoryRoute
