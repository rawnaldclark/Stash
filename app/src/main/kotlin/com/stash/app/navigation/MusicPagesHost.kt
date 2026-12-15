package com.stash.app.navigation

import android.widget.Toast
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.navigation.NavHostController
import com.stash.app.R
import com.stash.core.data.navigation.MusicPage
import com.stash.core.model.MusicPageQuery
import com.stash.core.ui.components.MusicPages
import com.stash.data.ytmusic.model.AlbumSource
import com.stash.feature.nowplaying.sheet.PlayerSheetAnchor
import com.stash.feature.nowplaying.sheet.PlayerSheetState

/**
 * The app's [MusicPages] (every menu's View Artist and View Album, Now Playing's and the queue's included): asks
 * [MusicPagesViewModel] for the page and opens what it finds. An online page is the Search artist or album page, a
 * library page the Library's own, as Stats and Top open them; nothing found is a toast. From the player, the player
 * steps aside as the page opens behind it, as its artist tap does.
 */
@Composable
internal fun rememberMusicPages(
    navController: NavHostController,
    playerSheet: PlayerSheetState,
    viewModel: MusicPagesViewModel = hiltViewModel(),
): MusicPages {
    val context = LocalContext.current
    fun ticket() = MusicPageTicket(
        entryId = navController.currentBackStackEntry?.id,
        playerOpen = playerSheet.targetAnchor != PlayerSheetAnchor.MINI,
    )
    LaunchedEffect(viewModel, navController, playerSheet) {
        viewModel.found.collect { (page, asked) ->
            if (page is MusicPage.NotFound) {
                val text = if (page.kind == MusicPage.Kind.ARTIST) R.string.music_page_artist_not_found else R.string.music_page_album_not_found
                Toast.makeText(context, context.getString(text), Toast.LENGTH_SHORT).show()
                return@collect
            }
            // The listener went Back, moved on or closed the player while it was looked up: nothing opens by itself.
            if (ticket() != asked) return@collect
            if (asked.playerOpen) playerSheet.collapse()
            when (page) {
                is MusicPage.OnlineArtist ->
                    navController.navigate(SearchArtistRoute(page.id, page.name, page.avatarUrl, page.focusAlbum))
                is MusicPage.OnlineAlbum -> navController.navigate(
                    SearchAlbumRoute(
                        browseId = page.id,
                        title = page.title,
                        artist = page.artist,
                        thumbnailUrl = page.artUrl,
                        year = null,
                        source = AlbumSource.YOUTUBE,
                    ),
                )
                is MusicPage.LibraryArtist -> navController.navigate(ArtistDetailRoute(page.name))
                is MusicPage.LibraryAlbum -> navController.navigate(AlbumDetailRoute(page.album, page.artist))
                is MusicPage.NotFound -> Unit
            }
        }
    }
    return remember(viewModel, navController, playerSheet) {
        object : MusicPages {
            override fun viewArtist(song: MusicPageQuery) = viewModel.viewArtist(song, ticket())
            override fun viewAlbum(song: MusicPageQuery) = viewModel.viewAlbum(song, ticket())
        }
    }
}
