package com.stash.feature.nowplaying.radio

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.FavoriteBorder
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.automirrored.filled.PlaylistAdd
import androidx.compose.material.icons.rounded.Star
import androidx.compose.material.icons.rounded.StarBorder
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil3.compose.AsyncImage
import com.stash.core.media.radio.InternetStation
import com.stash.core.media.radio.RadioPick
import com.stash.core.media.radio.StationFilter
import com.stash.core.model.Playlist
import com.stash.core.model.Track
import com.stash.core.model.isScannedSong
import com.stash.core.ui.components.ListenTogetherRole
import com.stash.core.ui.components.LocalAppSnackbar
import com.stash.core.ui.components.LocalListenTogetherRole
import com.stash.core.ui.components.SaveToPlaylistSheet
import com.stash.core.ui.components.SectionHeader
import com.stash.core.ui.components.bottomChromePadding
import com.stash.core.ui.icons.RadioSignal
import com.stash.core.ui.util.formatDuration
import com.stash.feature.nowplaying.NowPlayingUiState
import com.stash.feature.nowplaying.R
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

@Composable
fun RadioScreen(
    player: NowPlayingUiState,
    onStartCurrent: () -> Unit,
    onOpenSessions: (() -> Unit)?,
    isSyncedRadio: (Playlist) -> Boolean,
    onOpenMix: (Long) -> Unit,
    viewModel: RadioViewModel = hiltViewModel(),
) {
    val online by viewModel.online.collectAsStateWithLifecycle(initialValue = null)
    val library by viewModel.library.collectAsStateWithLifecycle()
    val favourites by viewModel.favourites.collectAsStateWithLifecycle(initialValue = emptyList())
    val favouriteUrls = remember(favourites) { favourites.mapTo(mutableSetOf()) { it.url } }
    val live = player.broadcast
    val song = player.currentTrack
    val solo = LocalListenTogetherRole.current == ListenTogetherRole.NONE
    var internet by rememberSaveable { mutableStateOf(live != null) }
    var musicQuery by rememberSaveable { mutableStateOf("") }
    var stationQuery by rememberSaveable { mutableStateOf("") }
    var pickedChoice by rememberSaveable { mutableStateOf(false) }
    var filter by rememberSaveable { mutableStateOf(StationFilter.NAME) }
    var lookup by rememberSaveable { mutableStateOf<String?>(null) }
    var saving by remember { mutableStateOf<Track?>(null) }
    val context = LocalContext.current
    val snackbar = LocalAppSnackbar.current
    val focus = LocalFocusManager.current
    val scroll = rememberLazyListState()
    val scope = rememberCoroutineScope()
    LifecycleResumeEffect(Unit) {
        viewModel.refresh()
        onPauseOrDispose {}
    }
    LaunchedEffect(viewModel) {
        viewModel.messages.collect { snackbar?.show(context.getString(it)) }
    }

    val picks by produceState<RadioSearchState>(RadioSearchState.Idle, internet, musicQuery, solo) {
        value = RadioSearchState.Idle
        if (!internet && solo && musicQuery.isNotBlank()) {
            value = RadioSearchState.Searching
            delay(StartRadioViewModel.SEARCH_WAIT_MS)
            value = viewModel.search(musicQuery.trim())
        }
    }
    var retry by remember { mutableIntStateOf(0) }
    val showingFavourites = filter == StationFilter.FAVOURITES
    val browsing = filter.canBrowse && stationQuery.isBlank()
    // Give each search its own result state so a previous filter's rows cannot be tapped while loading.
    val canBrowseLive = internet && solo && online == true
    val directory by key(canBrowseLive, filter, stationQuery, retry) {
        produceState<DirectoryResults>(DirectoryResults.Loading) {
            if (!canBrowseLive || showingFavourites) return@produceState
            value = if (browsing) {
                viewModel.choices(filter)?.let { DirectoryResults.Choices(it) }
            } else {
                if (!pickedChoice && stationQuery.isNotBlank()) delay(StartRadioViewModel.SEARCH_WAIT_MS)
                viewModel.stations(filter, stationQuery)?.let { DirectoryResults.Stations(it) }
            } ?: DirectoryResults.Failed
        }
    }

    LazyColumn(
        state = scroll,
        modifier = Modifier.fillMaxSize().imePadding(),
        contentPadding = PaddingValues(top = 16.dp, bottom = bottomChromePadding(24.dp)),
    ) {
        item("heading") {
            Row(Modifier.fillMaxWidth().padding(horizontal = 20.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.radio_title), Modifier.weight(1f).semantics { heading() },
                    style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold)
                if (onOpenSessions != null) TextButton(onClick = onOpenSessions) {
                    Text(stringResource(R.string.radio_sessions))
                }
            }
        }
        item("playing") {
            if (live != null || song != null) {
                Column(
                    Modifier.padding(horizontal = 20.dp, vertical = 12.dp).fillMaxWidth()
                        .background(MaterialTheme.colorScheme.surfaceContainerHigh, RoundedCornerShape(18.dp)).padding(14.dp),
                ) {
                    if (live != null) {
                        val current by viewModel.currentStation.collectAsStateWithLifecycle(initialValue = null)
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            Text(live.station, Modifier.weight(1f), style = MaterialTheme.typography.labelLarge,
                                color = MaterialTheme.colorScheme.primary)
                            current?.takeIf { it.name == live.station }?.let { station ->
                                StationStar(station, station.url in favouriteUrls, viewModel::setFavourite)
                            }
                        }
                        Text(
                            when {
                                live.failed -> stringResource(R.string.radio_stream_failed)
                                player.isBuffering -> stringResource(R.string.radio_tuning)
                                else -> live.nowPlaying ?: stringResource(R.string.radio_no_title)
                            },
                            style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(vertical = 8.dp),
                        )
                        if (!live.failed) Button(onClick = { lookup = live.nowPlaying.orEmpty() }) {
                            Text(stringResource(R.string.radio_find))
                        }
                    } else if (song != null) {
                        Text(stringResource(R.string.radio_current), style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.primary)
                        RecordingRow(song, onLike = { viewModel.save(song, RadioSave.Liked) }, onPlaylist = { saving = song })
                        if (solo) FilledTonalButton(onClick = onStartCurrent) {
                            Icon(RadioSignal.Icon, null, Modifier.size(20.dp))
                            Spacer(Modifier.width(8.dp))
                            Text(stringResource(R.string.radio_from_current))
                        }
                    }
                }
            }
        }
        if (!solo) {
            item { Note(R.string.radio_in_session) }
            return@LazyColumn
        }
        item("modes") {
            Row(
                Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).selectableGroup()
                    .padding(horizontal = 20.dp, vertical = 12.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                TabPill(stringResource(R.string.radio_music), !internet) { internet = false }
                TabPill(stringResource(R.string.radio_internet), internet) { internet = true }
            }
        }

        if (internet) {
            if (online != true) {
                if (online == false) item { Note(R.string.radio_needs_online) }
                return@LazyColumn
            }
            item("station-search") {
                StationSearch(
                    filter = filter,
                    query = stationQuery,
                    onQuery = {
                        stationQuery = it
                        pickedChoice = false
                    },
                    onFilter = { option ->
                        // Keep manually typed words when switching search fields. A category selection
                        // belongs to its own list, and a pasted address must never become search text.
                        if (pickedChoice || showingFavourites || option == StationFilter.FAVOURITES ||
                            option == StationFilter.URL || filter == StationFilter.URL || "://" in stationQuery
                        ) {
                            stationQuery = ""
                        }
                        pickedChoice = false
                        filter = option
                    },
                )
            }
            if (filter != StationFilter.URL) item {
                val heading = when {
                    showingFavourites -> R.string.radio_saved_stations
                    stationQuery.isNotBlank() -> R.string.radio_results
                    filter == StationFilter.GENRE -> R.string.radio_browse_genres
                    filter == StationFilter.COUNTRY -> R.string.radio_browse_countries
                    filter == StationFilter.LANGUAGE -> R.string.radio_browse_languages
                    else -> R.string.radio_popular
                }
                SectionHeader(stringResource(heading))
            }
            // Favourites are searchable even when Radio Browser is unavailable. Never send the
            // local query or a saved stream URL to the station directory.
            val visible = if (showingFavourites) {
                val text = stationQuery.trim()
                DirectoryResults.Stations(favourites.filter {
                    it.name.contains(text, ignoreCase = true) || it.detail.contains(text, ignoreCase = true)
                })
            } else directory
            when (val list = visible) {
                DirectoryResults.Loading -> item { Loading() }
                DirectoryResults.Failed -> item {
                    Note(R.string.radio_directory_failed)
                    TextButton(onClick = { retry++ }, modifier = Modifier.padding(horizontal = 12.dp)) {
                        Text(stringResource(R.string.radio_retry))
                    }
                }
                is DirectoryResults.Choices -> {
                    if (list.items.isEmpty()) item { Note(R.string.radio_no_choices) }
                    items(list.items, key = { "choice:$it" }) { choice ->
                        ListItem(
                            headlineContent = { Text(choice) },
                            trailingContent = { Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null) },
                            modifier = Modifier.clickable(role = Role.Button) {
                                focus.clearFocus()
                                pickedChoice = true
                                stationQuery = choice
                                scope.launch { scroll.scrollToItem(0) }
                            },
                        )
                    }
                }
                is DirectoryResults.Stations -> {
                    if (list.items.isEmpty()) item {
                        Note(when {
                            showingFavourites && favourites.isEmpty() -> R.string.radio_no_favourites
                            showingFavourites -> R.string.radio_no_favourite_matches
                            stationQuery.trimStart().startsWith("http://", ignoreCase = true) -> R.string.radio_url_http
                            filter == StationFilter.URL || "://" in stationQuery -> R.string.radio_url_help
                            else -> R.string.radio_no_stations
                        })
                    }
                    items(list.items, key = { it.url }) { station ->
                        ListItem(
                            headlineContent = { Text(station.name, maxLines = 2, overflow = TextOverflow.Ellipsis) },
                            supportingContent = if (station.detail.isEmpty()) null else ({
                                Text(station.detail, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }),
                            leadingContent = { Icon(RadioSignal.Icon, null, tint = MaterialTheme.colorScheme.primary) },
                            trailingContent = {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Icon(Icons.Default.PlayArrow, null)
                                    StationStar(station, station.url in favouriteUrls, viewModel::setFavourite)
                                }
                            },
                            modifier = Modifier.clickable(role = Role.Button) {
                                focus.clearFocus()
                                viewModel.tuneIn(station)
                                scope.launch { scroll.scrollToItem(0) }
                            },
                        )
                    }
                }
            }
        } else {
            item("music-search") {
                Column(Modifier.padding(horizontal = 20.dp)) {
                    SearchField(musicQuery, { musicQuery = it })
                }
            }
            musicRows(library, musicQuery.trim(), picks, isSyncedRadio, onOpenMix) {
                focus.clearFocus()
                viewModel.pick(it)
            }
        }
    }

    lookup?.let { initial ->
        FindSongSheet(
            initial, viewModel,
            onLike = { viewModel.save(it, RadioSave.Liked); lookup = null },
            onPlaylist = { saving = it; lookup = null },
            onDismiss = { lookup = null },
        )
    }
    saving?.let { selection ->
        SaveToPlaylistSheet(
            playlists = player.userPlaylists,
            onSaveToPlaylist = { viewModel.save(selection, RadioSave.Playlist(it)) },
            onCreatePlaylist = {
                viewModel.save(selection, RadioSave.NewPlaylist(it))
                saving = null
            },
            onDismiss = { saving = null },
        )
    }
}

private fun LazyListScope.musicRows(
    library: RadioLibrary?,
    query: String,
    search: RadioSearchState,
    isSyncedRadio: (Playlist) -> Boolean,
    onOpenMix: (Long) -> Unit,
    onPick: (RadioPick) -> Unit,
) {
    if (query.isEmpty()) {
        if (library == null) {
            item { Loading() }
            return
        }
        item { Note(R.string.radio_choose) }
        rail(R.string.radio_song, library.recent, onPick)
        rail(R.string.radio_artist, library.artists, onPick)
        rail(R.string.radio_playlist, library.playlists, onPick)
        val mixes = library.sources.filter(isSyncedRadio).map { RadioPick.Playlist(it.id, it.name, it.artUrl) }
        rail(R.string.radio_synced, mixes) { onOpenMix(it.id) }
    } else {
        val playlists = library?.playlists.orEmpty().filter { it.name.contains(query, ignoreCase = true) }
        when (search) {
            RadioSearchState.Idle, RadioSearchState.Searching -> item { Loading() }
            RadioSearchState.Failed -> item { Note(R.string.radio_sheet_search_failed) }
            RadioSearchState.Offline -> item { Note(R.string.radio_sheet_search_offline) }
            is RadioSearchState.Results -> {
                if (search.isEmpty && playlists.isEmpty()) item { Note(R.string.radio_sheet_search_none) }
                rail(R.string.radio_song, search.songs, onPick)
                rail(R.string.radio_artist, search.artists, onPick)
            }
        }
        rail(R.string.radio_playlist, playlists, onPick)
    }
}

private fun <T : RadioPick> LazyListScope.rail(title: Int, choices: List<T>, onPick: (T) -> Unit) {
    if (choices.isEmpty()) return
    item(key = title) {
        SectionHeader(stringResource(title))
        LazyRow(contentPadding = PaddingValues(horizontal = 20.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            items(choices, key = { it.key }) { pick ->
                Column(Modifier.width(124.dp).clip(RoundedCornerShape(12.dp)).clickable(role = Role.Button) { onPick(pick) }) {
                    Artwork(pick.artUrl, Modifier.size(124.dp), pick is RadioPick.Artist)
                    Text(pick.label, Modifier.padding(top = 6.dp), style = MaterialTheme.typography.titleSmall,
                        maxLines = 2, overflow = TextOverflow.Ellipsis)
                    if (pick is RadioPick.Song) Text(pick.artist, style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        }
    }
}

@Composable
private fun Artwork(url: String?, modifier: Modifier, round: Boolean = false) {
    Box(modifier.clip(if (round) CircleShape else RoundedCornerShape(12.dp))
        .background(MaterialTheme.colorScheme.surfaceContainerHighest), contentAlignment = Alignment.Center) {
        Icon(Icons.Default.MusicNote, null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
        if (url != null) AsyncImage(url, null, modifier = Modifier.matchParentSize(), contentScale = ContentScale.Crop)
    }
}

@Composable
private fun Note(message: Int) {
    Text(stringResource(message), Modifier.padding(horizontal = 20.dp, vertical = 12.dp),
        style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

@Composable
private fun Loading() {
    Box(Modifier.fillMaxWidth().padding(24.dp), contentAlignment = Alignment.Center) {
        CircularProgressIndicator(Modifier.size(24.dp))
    }
}

private sealed interface Results<out T> {
    data object Loading : Results<Nothing>
    data object Failed : Results<Nothing>
    data class Ready<T>(val items: List<T>) : Results<T>
    companion object {
        fun <T> of(items: List<T>?): Results<T> = if (items == null) Failed else Ready(items)
    }
}

private sealed interface DirectoryResults {
    data object Loading : DirectoryResults
    data object Failed : DirectoryResults
    data class Choices(val items: List<String>) : DirectoryResults
    data class Stations(val items: List<InternetStation>) : DirectoryResults
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun StationSearch(
    filter: StationFilter,
    query: String,
    onQuery: (String) -> Unit,
    onFilter: (StationFilter) -> Unit,
) {
    val requester = remember { FocusRequester() }
    val focus = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    Column(Modifier.padding(horizontal = 20.dp)) {
        SearchField(query, onQuery, filter.hint(), Modifier.focusRequester(requester))
        FlowRow(Modifier.fillMaxWidth().selectableGroup(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            StationFilter.entries.forEach { option ->
                FilterChip(
                    selected = option == filter,
                    onClick = {
                        if (option != filter) onFilter(option)
                        if (option.canBrowse || option == StationFilter.FAVOURITES) {
                            focus.clearFocus()
                        } else {
                            requester.requestFocus()
                            keyboard?.show()
                        }
                    },
                    label = { Text(stringResource(option.label())) },
                )
            }
        }
    }
}

private fun StationFilter.label() = when (this) {
    StationFilter.NAME -> R.string.radio_name
    StationFilter.GENRE -> R.string.radio_genre
    StationFilter.COUNTRY -> R.string.radio_country
    StationFilter.LANGUAGE -> R.string.radio_language
    StationFilter.FAVOURITES -> R.string.radio_favourites
    StationFilter.URL -> R.string.radio_url
}

private fun StationFilter.hint() = when (this) {
    StationFilter.NAME -> R.string.radio_name_hint
    StationFilter.GENRE -> R.string.radio_genre_hint
    StationFilter.COUNTRY -> R.string.radio_country_hint
    StationFilter.LANGUAGE -> R.string.radio_language_hint
    StationFilter.FAVOURITES -> R.string.radio_favourites_hint
    StationFilter.URL -> R.string.radio_url_hint
}

@Composable
private fun StationStar(
    station: InternetStation,
    favourite: Boolean,
    onChange: (InternetStation, Boolean) -> Unit,
) {
    IconToggleButton(
        checked = favourite,
        onCheckedChange = { onChange(station, it) },
        modifier = Modifier.size(48.dp),
    ) {
        // Keep the selected star white and visible on light themes too.
        val contrast = favourite && MaterialTheme.colorScheme.surface.luminance() > 0.25f
        Icon(
            imageVector = if (favourite) Icons.Rounded.Star else Icons.Rounded.StarBorder,
            contentDescription = stringResource(
                if (favourite) R.string.radio_remove_favourite else R.string.radio_add_favourite,
                station.name,
            ),
            tint = if (favourite) Color.White else MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(34.dp)
                .background(if (contrast) Color.Black.copy(alpha = 0.62f) else Color.Transparent, CircleShape)
                .padding(5.dp),
        )
    }
}

@Composable
private fun RecordingRow(song: Track, onLike: () -> Unit, onPlaylist: () -> Unit) {
    Row(Modifier.fillMaxWidth().padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Artwork(song.albumArtPath ?: song.albumArtUrl, Modifier.size(48.dp))
        Column(Modifier.weight(1f).padding(horizontal = 10.dp)) {
            Text(song.title, style = MaterialTheme.typography.titleSmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
            Text(song.artist, style = MaterialTheme.typography.bodyMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
            val version = listOfNotNull(
                song.durationMs.takeIf { it > 0 }?.let { formatDuration(it) },
                song.album.takeIf { it.isNotBlank() },
            ).joinToString(" · ")
            if (version.isNotEmpty()) Text(version, style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        if (!song.isScannedSong) {
            IconButton(onClick = onLike, enabled = song.stashLikedAt == null) {
                Icon(if (song.stashLikedAt != null) Icons.Default.Favorite else Icons.Default.FavoriteBorder,
                    stringResource(R.string.radio_like, song.title))
            }
            IconButton(onClick = onPlaylist) {
                Icon(Icons.AutoMirrored.Filled.PlaylistAdd, stringResource(R.string.radio_add, song.title))
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun FindSongSheet(
    initial: String,
    viewModel: RadioViewModel,
    onLike: (Track) -> Unit,
    onPlaylist: (Track) -> Unit,
    onDismiss: () -> Unit,
) {
    var query by rememberSaveable { mutableStateOf(initial) }
    val matches by produceState<Results<Track>>(Results.Loading, query) {
        value = Results.Loading
        if (query.isNotBlank()) {
            delay(StartRadioViewModel.SEARCH_WAIT_MS)
            value = Results.of(viewModel.findSong(query.trim()))
        }
    }
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        Column(Modifier.padding(horizontal = 20.dp)) {
            Text(stringResource(R.string.radio_find), style = MaterialTheme.typography.headlineSmall)
            Text(stringResource(R.string.radio_confirm), style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.padding(vertical = 12.dp))
            SearchField(query, { query = it }, R.string.radio_find_hint)
        }
        LazyColumn(Modifier.fillMaxWidth().weight(1f, fill = false), contentPadding = PaddingValues(bottom = 24.dp)) {
            if (query.isBlank()) item { Note(R.string.radio_manual) }
            else when (val list = matches) {
                Results.Loading -> item { Loading() }
                Results.Failed -> item { Note(R.string.radio_sheet_search_failed) }
                is Results.Ready -> {
                    if (list.items.isEmpty()) item { Note(R.string.radio_sheet_search_none) }
                    items(list.items, key = { it.youtubeId ?: it.id }) { track ->
                        Box(Modifier.padding(horizontal = 20.dp)) {
                            RecordingRow(track, { onLike(track) }, { onPlaylist(track) })
                        }
                    }
                }
            }
        }
    }
}
