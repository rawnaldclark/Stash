package com.stash.feature.search

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.stash.core.ui.components.AlbumSquareCard
import com.stash.core.ui.components.SectionHeader
import com.stash.core.ui.components.bottomChromePadding
import com.stash.core.ui.components.buttons.IconButton
import com.stash.core.ui.components.buttons.TextButton
import com.stash.data.ytmusic.model.AlbumSource
import com.stash.data.ytmusic.model.AlbumSummary
import com.stash.data.ytmusic.model.MoodPlaylist
import com.stash.data.ytmusic.model.MoodShelf

/**
 * A mood's or a genre's page, opened from a tile of Search's "Moods & moments" or "Genres": YouTube Music's own rows
 * for it, in YouTube's order. A mood's rows are playlists ("Coffee shop blends", "Unwind + explore"...); a genre's are
 * Songs, Featured playlists, Community playlists and Albums. A song card plays the Songs row from that song, streamed;
 * a playlist opens on the album page ([onOpenAlbum], as a [AlbumSource.YOUTUBE_PLAYLIST]), which plays and downloads
 * it like an album; an album opens as itself.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MoodScreen(
    onBack: () -> Unit,
    onOpenAlbum: (AlbumSummary) -> Unit,
    viewModel: MoodViewModel = hiltViewModel(),
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(state.title) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.mood_back))
                    }
                },
            )
        },
    ) { padding ->
        Box(Modifier.fillMaxSize().padding(padding)) {
            when {
                // Everything here streams: Offline keeps the page closed and says how to open it
                state.offline -> Text(
                    text = stringResource(R.string.mood_offline),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.align(Alignment.Center).padding(32.dp),
                )
                state.loading -> CircularProgressIndicator(Modifier.align(Alignment.Center))
                state.failed -> Column(
                    modifier = Modifier.align(Alignment.Center).padding(32.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Text(
                        text = stringResource(R.string.mood_load_failed),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center,
                    )
                    Spacer(Modifier.height(12.dp))
                    TextButton(onClick = viewModel::retry) { Text(stringResource(R.string.mood_retry)) }
                }
                state.shelves.isEmpty() -> Text(
                    text = stringResource(R.string.mood_empty),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.align(Alignment.Center).padding(32.dp),
                )
                else -> LazyColumn(contentPadding = PaddingValues(bottom = bottomChromePadding(16.dp))) {
                    // YouTube's rows as they came: a static list, so no keys (two rows may share a title)
                    items(state.shelves) { shelf ->
                        Column {
                            SectionHeader(title = shelf.title)
                            MoodShelfRow(
                                shelf = shelf,
                                onPlaySong = { index -> viewModel.playSongs(shelf.songs, index) },
                                onOpenAlbum = onOpenAlbum,
                            )
                            Spacer(Modifier.height(8.dp))
                        }
                    }
                }
            }
        }
    }
}

/** One row of the page as cards: its songs, its playlists or its albums, whichever it holds. */
@Composable
private fun MoodShelfRow(
    shelf: MoodShelf,
    onPlaySong: (index: Int) -> Unit,
    onOpenAlbum: (AlbumSummary) -> Unit,
) {
    LazyRow(
        contentPadding = PaddingValues(horizontal = 20.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        // A row holds one kind; the keys are prefixed all the same, so a video id can never meet a playlist id
        itemsIndexed(shelf.songs, key = { _, song -> "song_${song.videoId}" }) { index, song ->
            val description = stringResource(R.string.mood_song_card, song.title, song.artist)
            AlbumSquareCard(
                title = song.title,
                artist = song.artist,
                thumbnailUrl = song.thumbnailUrl,
                year = null,
                onClick = { onPlaySong(index) },
                modifier = Modifier.semantics(mergeDescendants = true) { contentDescription = description },
            )
        }
        items(shelf.playlists, key = { "playlist_${it.id}" }) { playlist ->
            AlbumSquareCard(
                title = playlist.title,
                artist = playlist.subtitle,
                thumbnailUrl = playlist.thumbnailUrl,
                year = null,
                onClick = { onOpenAlbum(playlist.toAlbumNav()) },
            )
        }
        items(shelf.albums, key = { "album_${it.id}" }) { album ->
            AlbumSquareCard(
                title = album.title,
                artist = album.artist,
                thumbnailUrl = album.thumbnailUrl,
                year = album.year,
                onClick = { onOpenAlbum(album) },
            )
        }
    }
}

/** A mood's playlist as the album page opens it: the playlist's browse id, with YouTube's maker as its artist. */
internal fun MoodPlaylist.toAlbumNav(): AlbumSummary = AlbumSummary(
    id = id,
    title = title,
    artist = subtitle,
    thumbnailUrl = thumbnailUrl,
    year = null,
    source = AlbumSource.YOUTUBE_PLAYLIST,
)
