package com.stash.feature.nowplaying.radio

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.automirrored.filled.PlaylistAdd
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.FavoriteBorder
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.rounded.Star
import androidx.compose.material.icons.rounded.StarBorder
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil3.compose.AsyncImage
import com.stash.core.media.radio.InternetStation
import com.stash.core.media.radio.StationFilter
import com.stash.core.model.Broadcast
import com.stash.core.model.Track
import com.stash.core.model.isScannedSong
import com.stash.core.ui.ambient.LocalAlbumChrome
import com.stash.core.ui.components.CrispChipRow
import com.stash.core.ui.components.GlassCard
import com.stash.core.ui.components.ListenTogetherRole
import com.stash.core.ui.components.LocalAppSnackbar
import com.stash.core.ui.components.LocalListenTogetherRole
import com.stash.core.ui.components.SaveToPlaylistSheet
import com.stash.core.ui.components.SectionHeader
import com.stash.core.ui.components.StashModalBottomSheet
import com.stash.core.ui.components.bottomChromePadding
import com.stash.core.ui.components.buttons.Button
import com.stash.core.ui.components.buttons.FilledTonalButton
import com.stash.core.ui.components.buttons.IconButton
import com.stash.core.ui.components.buttons.IconToggleButton
import com.stash.core.ui.components.buttons.TextButton
import com.stash.core.ui.components.isTv
import com.stash.core.ui.components.tvFocusRing
import com.stash.core.ui.components.tvFocusRingOf
import com.stash.core.ui.components.tvInnerButtons
import com.stash.core.ui.icons.RadioSignal
import com.stash.core.ui.util.formatDuration
import com.stash.feature.nowplaying.NowPlayingUiState
import com.stash.feature.nowplaying.R
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** The search box's choices, in the order shown: the listener's own stations next to the popular ones. */
private val FILTERS = listOf(
    StationFilter.NAME, StationFilter.FAVOURITES, StationFilter.GENRE, StationFilter.COUNTRY, StationFilter.LANGUAGE, StationFilter.URL,
)

/**
 * Live radio: real internet stations, opened from Home's card, the mini player and the media notification while one plays.
 * The station that is on (its song, a star, Find song), then the directory: popular stations, or by genre, country and
 * language, the listener's favourites, or a pasted link. In Offline mode it is one line and asks nobody anything.
 */
@Composable
fun LiveRadioScreen(
    player: NowPlayingUiState,
    onBack: () -> Unit,
    viewModel: LiveRadioViewModel = hiltViewModel(),
) {
    val online by viewModel.online.collectAsStateWithLifecycle(initialValue = null)
    val favourites by viewModel.favourites.collectAsStateWithLifecycle(initialValue = emptyList())
    val favouriteUrls = remember(favourites) { favourites.mapTo(mutableSetOf()) { it.url } }
    val station by viewModel.currentStation.collectAsStateWithLifecycle(initialValue = null)
    val live = player.broadcast
    val solo = LocalListenTogetherRole.current == ListenTogetherRole.NONE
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
    // On a TV the highlight stays on what was picked, so the next station is one press away: no keyboard to put away and no
    // jump to the top. A picked genre, country or language makes way for its stations, so there it goes to the first of those.
    val tv = isTv()
    val firstStation = remember { FocusRequester() }
    var toFirstStation by remember { mutableStateOf(false) }
    // A tap on a station brings its card into view. The first one's card joins the list, above what the list holds on to, only
    // once the station is on.
    var showCard by remember { mutableStateOf(false) }
    LaunchedEffect(showCard, live != null) {
        if (!showCard || live == null) return@LaunchedEffect
        scroll.scrollToItem(0)
        showCard = false
    }
    LaunchedEffect(viewModel) {
        viewModel.messages.collect { snackbar?.show(context.getString(it)) }
    }

    var retry by remember { mutableIntStateOf(0) }
    val showingFavourites = filter == StationFilter.FAVOURITES
    val browsing = filter.canBrowse && stationQuery.isBlank()
    // Give each search its own result state so a previous filter's rows cannot be tapped while loading.
    val canBrowseLive = solo && online == true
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

    LaunchedEffect(directory, toFirstStation) {
        if (!toFirstStation || (directory !is DirectoryResults.Stations && directory != DirectoryResults.Failed)) return@LaunchedEffect
        repeat(3) { withFrameNanos { } }
        // Nothing there to take it when no station came.
        runCatching { firstStation.requestFocus() }
        toFirstStation = false
    }

    Column(Modifier.fillMaxSize().statusBarsPadding()) {
        Row(Modifier.fillMaxWidth().padding(end = 16.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onBack) {
                Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.live_radio_back))
            }
            Text(
                stringResource(R.string.live_radio_title),
                style = MaterialTheme.typography.headlineSmall,
                color = MaterialTheme.colorScheme.onBackground,
                modifier = Modifier.weight(1f).semantics { heading() },
            )
        }
        LazyColumn(
            state = scroll,
            modifier = Modifier.fillMaxSize().imePadding(),
            contentPadding = PaddingValues(top = 4.dp, bottom = bottomChromePadding(24.dp)),
        ) {
            if (live != null) item("playing") {
                val on = station?.takeIf { it.name == live.station }
                StationCard(
                    live = live,
                    connecting = player.isBuffering,
                    star = { if (on != null) StationStar(on, on.url in favouriteUrls, viewModel::setFavourite) },
                    onFind = { lookup = live.nowPlaying.orEmpty() },
                    onRetry = on?.let { { viewModel.tuneIn(it) } },
                )
            }
            if (!solo) {
                item("session") { Note(R.string.live_radio_in_session) }
                return@LazyColumn
            }
            if (online != true) {
                if (online == false) item("offline") { Note(R.string.live_radio_needs_online) }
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
            if (filter != StationFilter.URL) item("heading") {
                val heading = when {
                    showingFavourites -> R.string.live_radio_your_stations
                    stationQuery.isNotBlank() -> R.string.live_radio_results
                    filter == StationFilter.GENRE -> R.string.live_radio_genres
                    filter == StationFilter.COUNTRY -> R.string.live_radio_countries
                    filter == StationFilter.LANGUAGE -> R.string.live_radio_languages
                    else -> R.string.live_radio_popular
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
                    Note(R.string.live_radio_directory_failed)
                    TextButton(onClick = { retry++ }, modifier = Modifier.padding(horizontal = 12.dp)) {
                        Text(stringResource(R.string.live_radio_try_again))
                    }
                }
                is DirectoryResults.Choices -> {
                    if (list.items.isEmpty()) item { Note(R.string.live_radio_no_choices) }
                    items(list.items, key = { "choice:$it" }) { choice ->
                        ListItem(
                            headlineContent = { Text(choice) },
                            trailingContent = { Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null) },
                            colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                            modifier = Modifier.tvFocusRing().clickable(role = Role.Button) {
                                focus.clearFocus()
                                toFirstStation = tv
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
                            showingFavourites && favourites.isEmpty() -> R.string.live_radio_no_favourites
                            showingFavourites -> R.string.live_radio_no_favourite_matches
                            stationQuery.trimStart().startsWith("http://", ignoreCase = true) -> R.string.live_radio_link_http
                            filter == StationFilter.URL || "://" in stationQuery -> R.string.live_radio_link_help
                            else -> R.string.live_radio_no_stations
                        })
                    }
                    itemsIndexed(list.items, key = { _, it -> it.url }) { i, row ->
                        StationRow(
                            station = row,
                            on = live != null && row.url == station?.url,
                            favourite = row.url in favouriteUrls,
                            onStar = viewModel::setFavourite,
                            onTune = {
                                if (!tv) focus.clearFocus()
                                viewModel.tuneIn(row)
                                showCard = !tv
                            },
                            modifier = if (i == 0) Modifier.focusRequester(firstStation) else Modifier,
                        )
                    }
                }
            }
            if (filter != StationFilter.URL && !showingFavourites) item("source") {
                Text(
                    stringResource(R.string.live_radio_source),
                    Modifier.padding(horizontal = 20.dp, vertical = 16.dp),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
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

/** The station that is on: its name with the star, the song it says it plays, and Find song. Pause and Stop are the mini player's. */
@Composable
private fun StationCard(
    live: Broadcast,
    connecting: Boolean,
    star: @Composable () -> Unit,
    onFind: () -> Unit,
    onRetry: (() -> Unit)?,
) {
    GlassCard(Modifier.padding(horizontal = 20.dp, vertical = 8.dp)) {
        Column {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Icon(RadioSignal.Icon, null, Modifier.size(20.dp), tint = LocalAlbumChrome.current.selectedTab)
                Text(
                    live.station,
                    Modifier.weight(1f).padding(horizontal = 8.dp),
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                star()
            }
            Text(
                when {
                    live.failed -> stringResource(R.string.live_radio_failed)
                    connecting -> stringResource(R.string.live_radio_connecting)
                    else -> live.nowPlaying ?: stringResource(R.string.live_radio_no_song)
                },
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.padding(top = 4.dp, bottom = 12.dp),
            )
            if (!live.failed) {
                FilledTonalButton(onClick = onFind) { Text(stringResource(R.string.live_radio_find)) }
            } else if (onRetry != null) {
                Button(onClick = onRetry) { Text(stringResource(R.string.live_radio_try_again)) }
            }
        }
    }
}

/** One station: a tap listens, the star keeps it. The one that is [on] wears the accent. */
@Composable
private fun StationRow(
    station: InternetStation,
    on: Boolean,
    favourite: Boolean,
    onStar: (InternetStation, Boolean) -> Unit,
    onTune: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val accent = LocalAlbumChrome.current.selectedTab
    ListItem(
        headlineContent = {
            Text(station.name, maxLines = 2, overflow = TextOverflow.Ellipsis, color = if (on) accent else MaterialTheme.colorScheme.onSurface)
        },
        supportingContent = if (station.detail.isEmpty()) null else ({
            Text(station.detail, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }),
        leadingContent = { Icon(RadioSignal.Icon, null, tint = if (on) accent else MaterialTheme.colorScheme.onSurfaceVariant) },
        trailingContent = { StationStar(station, favourite, onStar) },
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
        modifier = modifier.tvInnerButtons().tvFocusRing().clickable(role = Role.Button, onClick = onTune),
    )
}

@Composable
private fun Artwork(url: String?, modifier: Modifier) {
    Box(
        modifier.clip(RoundedCornerShape(12.dp)).background(MaterialTheme.colorScheme.surfaceContainerHighest),
        contentAlignment = Alignment.Center,
    ) {
        Icon(Icons.Default.MusicNote, null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
        if (url != null) AsyncImage(url, null, modifier = Modifier.matchParentSize(), contentScale = ContentScale.Crop)
    }
}

@Composable
private fun Note(message: Int) {
    Text(
        stringResource(message), Modifier.padding(horizontal = 20.dp, vertical = 12.dp),
        style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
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
    val tv = isTv()
    Column {
        SearchBox(query, onQuery, filter.hint(), Modifier.padding(horizontal = 20.dp, vertical = 8.dp), Modifier.focusRequester(requester), link = filter == StationFilter.URL)
        val labels = FILTERS.map { stringResource(it.label()) }
        CrispChipRow(
            chips = labels,
            selected = labels[FILTERS.indexOf(filter)],
            onSelect = { label ->
                val option = FILTERS[labels.indexOf(label)]
                if (option != filter) onFilter(option)
                if (option.canBrowse || option == StationFilter.FAVOURITES) {
                    if (!tv) focus.clearFocus()
                } else {
                    requester.requestFocus()
                    keyboard?.show()
                }
            },
        )
    }
}

/** The Start a radio sheet's search box, with the words for what it searches. */
@Composable
private fun SearchBox(
    query: String,
    onQuery: (String) -> Unit,
    hint: Int,
    modifier: Modifier = Modifier,
    fieldModifier: Modifier = Modifier,
    link: Boolean = false,
) {
    val on = MaterialTheme.colorScheme.onSurface
    val prompt = stringResource(hint)
    val keyboard = LocalSoftwareKeyboardController.current
    val source = remember { MutableInteractionSource() }
    Row(
        modifier
            .tvFocusRingOf(source, CircleShape)
            .fillMaxWidth()
            .height(48.dp)
            .clip(CircleShape)
            .background(on.copy(alpha = 0.06f))
            .border(1.dp, on.copy(alpha = 0.14f), CircleShape)
            .padding(start = 14.dp, end = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(Icons.Default.Search, null, tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(20.dp))
        Box(Modifier.weight(1f).padding(horizontal = 10.dp), contentAlignment = Alignment.CenterStart) {
            if (query.isEmpty()) {
                Text(prompt, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
            }
            BasicTextField(
                value = query,
                onValueChange = onQuery,
                interactionSource = source,
                singleLine = true,
                textStyle = MaterialTheme.typography.bodyLarge.copy(color = on),
                cursorBrush = SolidColor(on),
                keyboardOptions = KeyboardOptions(
                    keyboardType = if (link) KeyboardType.Uri else KeyboardType.Text,
                    imeAction = ImeAction.Search,
                ),
                keyboardActions = KeyboardActions(onSearch = { keyboard?.hide() }),
                modifier = fieldModifier.fillMaxWidth().semantics { contentDescription = prompt },
            )
        }
        if (query.isNotEmpty()) {
            IconButton(onClick = { onQuery("") }, modifier = Modifier.size(40.dp)) {
                Icon(
                    Icons.Default.Close, stringResource(R.string.radio_sheet_search_clear),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(18.dp),
                )
            }
        }
    }
}

private fun StationFilter.label() = when (this) {
    StationFilter.NAME -> R.string.live_radio_by_name
    StationFilter.GENRE -> R.string.live_radio_by_genre
    StationFilter.COUNTRY -> R.string.live_radio_by_country
    StationFilter.LANGUAGE -> R.string.live_radio_by_language
    StationFilter.FAVOURITES -> R.string.live_radio_by_favourites
    StationFilter.URL -> R.string.live_radio_by_link
}

private fun StationFilter.hint() = when (this) {
    StationFilter.NAME -> R.string.live_radio_name_hint
    StationFilter.GENRE -> R.string.live_radio_genre_hint
    StationFilter.COUNTRY -> R.string.live_radio_country_hint
    StationFilter.LANGUAGE -> R.string.live_radio_language_hint
    StationFilter.FAVOURITES -> R.string.live_radio_favourites_hint
    StationFilter.URL -> R.string.live_radio_link_hint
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
        Icon(
            imageVector = if (favourite) Icons.Rounded.Star else Icons.Rounded.StarBorder,
            contentDescription = stringResource(
                if (favourite) R.string.live_radio_remove_favourite else R.string.live_radio_add_favourite,
                station.name,
            ),
            tint = if (favourite) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(24.dp),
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
            if (version.isNotEmpty()) Text(
                version, style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
        }
        if (!song.isScannedSong) {
            IconButton(onClick = onLike, enabled = song.stashLikedAt == null) {
                Icon(
                    if (song.stashLikedAt != null) Icons.Default.Favorite else Icons.Default.FavoriteBorder,
                    stringResource(R.string.live_radio_like, song.title),
                )
            }
            IconButton(onClick = onPlaylist) {
                Icon(Icons.AutoMirrored.Filled.PlaylistAdd, stringResource(R.string.live_radio_add, song.title))
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun FindSongSheet(
    initial: String,
    viewModel: LiveRadioViewModel,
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
    StashModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = MaterialTheme.colorScheme.surface,
    ) {
        Column(Modifier.padding(horizontal = 20.dp)) {
            Text(
                stringResource(R.string.live_radio_find), style = MaterialTheme.typography.headlineSmall,
                modifier = Modifier.semantics { heading() },
            )
            Text(
                stringResource(R.string.live_radio_find_check), style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(vertical = 12.dp),
            )
            SearchBox(query, { query = it }, R.string.live_radio_find_hint)
        }
        LazyColumn(Modifier.fillMaxWidth().weight(1f, fill = false), contentPadding = PaddingValues(bottom = 24.dp)) {
            if (query.isBlank()) item { Note(R.string.live_radio_find_manual) }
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
