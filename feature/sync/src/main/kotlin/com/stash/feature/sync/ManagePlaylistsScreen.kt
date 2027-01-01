package com.stash.feature.sync

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Clear
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.foundation.border
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.material.icons.filled.Layers
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.stash.core.data.db.dao.SavedSongsOnPhone
import com.stash.core.data.mix.LastFmRecommendationState
import com.stash.core.model.PlaylistType
import com.stash.core.ui.components.buttons.IconButton
import com.stash.core.ui.components.buttons.TextButton
import com.stash.core.ui.components.tvFocusRing
import com.stash.core.ui.components.tvFocusRingAround
import com.stash.core.ui.components.tvFocusRingOf
import com.stash.core.ui.components.tvInnerButtons
import com.stash.core.ui.components.tvSkipped
import com.stash.core.ui.theme.SpaceGrotesk
import com.stash.core.ui.theme.StashTheme
import com.stash.feature.sync.components.CoverTile
import com.stash.feature.sync.components.InLibraryCheck
import com.stash.feature.sync.components.SaveCircle
import com.stash.feature.sync.components.SyncAmbientBackdrop

/** Which of an account's lists is showing. */
private enum class ManageTab { PLAYLISTS, ALBUMS, MIXES, LIKED }

/**
 * One account's rows, split the way its page shows them. A saved album
 * ([com.stash.core.data.album.SavedAlbums]: Spotify's synced saved albums, YouTube Music's) is a
 * release, not a playlist: it goes under Albums, never among the playlists (item 5, 2026-11-02),
 * and keeps its Save circle and its place in "taken out" there.
 */
internal data class ManageLists(
    val playlists: List<SyncPlaylistRow>,
    val albums: List<SyncPlaylistRow>,
    val mixes: List<SyncPlaylistRow>,
    val liked: List<SyncPlaylistRow>,
)

internal fun manageLists(rows: List<SyncPlaylistRow>): ManageLists = ManageLists(
    playlists = rows.filter { it.isOwnPlaylist() },
    albums = rows.filter { it.album },
    mixes = rows.filter { !it.album && it.type == PlaylistType.DAILY_MIX },
    liked = rows.filter { !it.album && it.type == PlaylistType.LIKED_SONGS },
)

/**
 * One account's playlists, mixes and liked songs, every one with its cover and
 * a Save circle. In Stream only all of it is already in the library, and Save
 * keeps a playlist on the phone too; in Download mode Save is how anything gets
 * there. Save is the playlist page's Download switch ([SyncViewModel.onSavePlaylist]),
 * so the two always agree. The Sync tab overhaul, 2026-10-29: this used to be
 * a list of on/off switches whose meaning changed with the mode.
 *
 * Each Spotify account has its own page (plan 2026-11-04 §3.7): [spotifyAccountId] null is the
 * main account's, listing its rows only (it used to list every Spotify row); an other account's id
 * lists that account's, under "Spotify · Sam", with that account's own albums and mixes switches.
 * [everySpotifyAccount] lists every Spotify account's on one page, each account's under its name
 * with its own switches: for picking what to save in Download mode, so no account is missed.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ManagePlaylistsScreen(
    source: SyncSource,
    onBack: () -> Unit,
    onOpenPlaylist: (Long) -> Unit,
    spotifyAccountId: Long? = null,
    everySpotifyAccount: Boolean = false,
    viewModel: SyncViewModel = hiltViewModel(),
) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    // Issue #255: the Last.fm manage surface is driven by recommendation state.
    val lastFmState by viewModel.lastFmState.collectAsStateWithLifecycle()
    val streamOnly by viewModel.streamingEnabled.collectAsStateWithLifecycle()
    val onPhone by viewModel.savedSongsOnPhone.collectAsStateWithLifecycle()

    if (source == SyncSource.LASTFM) {
        Scaffold(
            topBar = {
                TopAppBar(
                    title = { Text(stringResource(R.string.sync_source_lastfm)) },
                    navigationIcon = {
                        IconButton(onClick = onBack) {
                            Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.sync_back))
                        }
                    },
                )
            },
        ) { innerPadding ->
            LastFmManageContent(
                state = lastFmState,
                onToggle = viewModel::onLastFmRecommendationsToggled,
                modifier = Modifier.fillMaxSize().padding(innerPadding),
            )
        }
        return
    }

    val every = everySpotifyAccount && source == SyncSource.SPOTIFY
    val otherAccountId = spotifyAccountId.takeIf { source == SyncSource.SPOTIFY && !every }
    // Null on the main account's page, and on an other account's until the accounts are read (or once it's gone).
    val otherAccount = otherAccountId?.let { id -> uiState.spotifyOtherAccounts.firstOrNull { it.id == id } }
    // Every account's page, account by account; with only the main account it is just its page.
    val groups = if (every && uiState.spotifyOtherAccounts.isNotEmpty()) uiState.spotifyAccountGroups() else null
    val rows = uiState.accountPageRows(source, otherAccountId, everySpotifyAccount = every)
    val (playlists, albums, mixes, liked) = manageLists(rows)
    // Spotify's tab is always there: its switch decides whether saved albums sync at all.
    val showAlbumsTab = source == SyncSource.SPOTIFY || albums.isNotEmpty()
    val name = when {
        otherAccount != null -> stringResource(R.string.sync_account_spotify_named, otherAccount.name)
        source == SyncSource.SPOTIFY -> stringResource(R.string.sync_source_spotify)
        source == SyncSource.SOUNDCLOUD -> stringResource(R.string.sync_source_soundcloud)
        else -> stringResource(R.string.sync_source_youtube_music)
    }
    val brand = if (source == SyncSource.SOUNDCLOUD) androidx.compose.ui.graphics.Color(0xFFFF5500) else if (source == SyncSource.SPOTIFY) StashTheme.extendedColors.spotifyGreen else StashTheme.extendedColors.youtubeRed

    var tab by rememberSaveable { mutableStateOf(if (source == SyncSource.SOUNDCLOUD) ManageTab.LIKED else ManageTab.PLAYLISTS) }
    var query by rememberSaveable { mutableStateOf("") }
    // Taken-out playlists fold under one row at the bottom, closed until asked for.
    var showOut by rememberSaveable { mutableStateOf(false) }
    // Albums' Save all, waiting for its confirm: the ids it will save.
    var confirmSaveAll by remember { mutableStateOf<List<Long>?>(null) }
    val q = query.trim()
    // The query reaches every tab, so search never looks broken behind a tab (#310).
    fun matches(row: SyncPlaylistRow) = q.isBlank() || row.name.contains(q, ignoreCase = true)
    val shown = when (tab) {
        ManageTab.PLAYLISTS -> playlists
        ManageTab.ALBUMS -> albums
        ManageTab.MIXES -> mixes
        ManageTab.LIKED -> liked
    }.filter(::matches)

    // Land at the top once the list loads: rows arrive a frame after the screen.
    val listState = rememberLazyListState()
    LaunchedEffect(rows.isEmpty()) {
        if (rows.isNotEmpty()) listState.scrollToItem(0)
    }

    val arts = (playlists + mixes).mapNotNull { it.artUrl }.distinct()
    Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
        SyncAmbientBackdrop(arts = arts.take(2), modifier = Modifier.height(400.dp))

        LazyColumn(
            state = listState,
            modifier = Modifier.fillMaxSize().statusBarsPadding(),
            contentPadding = PaddingValues(start = 20.dp, end = 20.dp, bottom = 96.dp),
        ) {
            item(key = "header") {
                Column {
                    IconButton(onClick = onBack, modifier = Modifier.padding(start = 0.dp)) {
                        Icon(
                            Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = stringResource(R.string.sync_back),
                            tint = MaterialTheme.colorScheme.onBackground,
                        )
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(top = 6.dp),
                        verticalAlignment = Alignment.Bottom,
                    ) {
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Box(Modifier.size(8.dp).clip(CircleShape).background(brand))
                                Text(
                                    text = when {
                                        !streamOnly -> stringResource(R.string.sync_manage_pick_to_save)
                                        rows.isNotEmpty() && rows.none { it.userHidden } -> stringResource(R.string.sync_manage_all_in_library)
                                        else -> stringResource(R.string.sync_manage_in_library_count, rows.count { !it.userHidden }, rows.size)
                                    },
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            Text(
                                text = name,
                                fontFamily = SpaceGrotesk,
                                fontWeight = FontWeight.SemiBold,
                                fontSize = 30.sp,
                                letterSpacing = (-0.5).sp,
                                color = MaterialTheme.colorScheme.onBackground,
                            )
                        }
                        // Saves what's in the library; one taken out stays out. Playlists and albums
                        // alike (an album's Save is its page's Download, as a playlist's is), all
                        // queued for one download run. Albums ask first: a library can hold hundreds.
                        val unsaved = shown.filter { !it.userHidden && !it.saved(streamOnly) }
                        if ((tab == ManageTab.PLAYLISTS || tab == ManageTab.ALBUMS) && unsaved.isNotEmpty()) {
                            TextButton(onClick = {
                                if (tab == ManageTab.ALBUMS) {
                                    confirmSaveAll = unsaved.map { it.id }
                                } else {
                                    viewModel.onSaveAll(unsaved.map { it.id })
                                }
                            }) { Text(stringResource(R.string.sync_manage_save_all)) }
                        }
                    }
                }
            }

            item(key = "search") {
                SearchField(
                    query = query,
                    onQueryChange = { query = it },
                    modifier = Modifier.padding(top = 16.dp),
                )
            }

            item(key = "tabs") {
                // Four tabs (Spotify's Albums made it four) don't fit a phone's width: the row
                // scrolls, as Library's does, rather than squeezing a label onto two lines.
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState())
                        .padding(top = 12.dp, bottom = 10.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    TabPill(
                        label = stringResource(R.string.sync_manage_tab_playlists, playlists.size),
                        selected = tab == ManageTab.PLAYLISTS,
                        onClick = { tab = ManageTab.PLAYLISTS },
                    )
                    if (showAlbumsTab) {
                        TabPill(
                            label = stringResource(R.string.sync_manage_tab_albums, albums.size),
                            selected = tab == ManageTab.ALBUMS,
                            onClick = { tab = ManageTab.ALBUMS },
                        )
                    }
                    TabPill(
                        label = stringResource(R.string.sync_manage_tab_mixes, mixes.size),
                        selected = tab == ManageTab.MIXES,
                        onClick = { tab = ManageTab.MIXES },
                    )
                    if (liked.isNotEmpty()) {
                        TabPill(
                            label = stringResource(R.string.sync_manage_tab_liked),
                            selected = tab == ManageTab.LIKED,
                            onClick = { tab = ManageTab.LIKED },
                        )
                    }
                }
            }

            // How much of this tab is in the library, and the bulk way in or out: an account
            // can bring 30 mixes nobody asked for.
            if (shown.isNotEmpty() && q.isBlank()) {
                item(key = "in-library-count") {
                    val inLibrary = shown.count { !it.userHidden }
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(bottom = 2.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = stringResource(R.string.sync_manage_in_library_count, inLibrary, shown.size),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.weight(1f),
                        )
                        if (inLibrary < shown.size) {
                            TextButton(onClick = {
                                shown.filter { it.userHidden }.forEach { viewModel.onSetInLibrary(it.id, true) }
                            }) { Text(stringResource(R.string.sync_manage_add_all)) }
                        }
                        if (inLibrary > 0) {
                            TextButton(onClick = {
                                shown.filterNot { it.userHidden }.forEach { viewModel.onSetInLibrary(it.id, false) }
                            }) { Text(stringResource(R.string.sync_manage_remove_all)) }
                        }
                    }
                }
            }

            // The discovery switch shows even with no mixes yet, so they can be
            // stopped before the first sync pulls any in (#335, #344).
            if (tab == ManageTab.MIXES) {
                // Every account's page: each account's switch heads its own group below.
                if (groups == null) {
                    item(key = "mixes-discovery") {
                        // An other account's page before the accounts are read: no switch rather than the wrong one.
                        if (otherAccount != null || otherAccountId == null) MixesSwitchFor(otherAccount, uiState, viewModel)
                    }
                }
                // What Stack means, once, above the mixes that have it.
                if (shown.any { it.stackable && !it.userHidden }) {
                    item(key = "mixes-stack-note") {
                        Text(
                            text = stringResource(R.string.sync_stack_explainer),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(bottom = 6.dp),
                        )
                    }
                }
            }
            // Shown before the first album arrives, so saved albums can be kept out from the start.
            if (tab == ManageTab.ALBUMS && source == SyncSource.SPOTIFY && groups == null) {
                item(key = "albums-sync") {
                    if (otherAccount != null || otherAccountId == null) SpotifyAlbumsSwitchFor(otherAccount, uiState, viewModel)
                }
            }
            if (tab == ManageTab.LIKED && source == SyncSource.YOUTUBE) {
                item(key = "liked-studio") {
                    StudioOnlyToggleRow(
                        enabled = uiState.youtubeLikedStudioOnly,
                        onChange = viewModel::onYoutubeLikedStudioOnlyChanged,
                    )
                }
            }

            val rowContent: @Composable (SyncPlaylistRow) -> Unit = { row ->
                PlaylistSaveRow(
                    row = row,
                    saved = row.saved(streamOnly),
                    onPhone = onPhone[row.id],
                    onToggle = { viewModel.onSavePlaylist(row.id, it) },
                    onSetInLibrary = { viewModel.onSetInLibrary(row.id, it) },
                    onSetStack = { viewModel.onSetStack(row.id, it) },
                    onOpen = { onOpenPlaylist(row.id) },
                )
            }
            val (out, inLibrary) = shown.partition { it.userHidden }

            // Every account's page: each account under its name, its own switch first on Mixes and
            // Albums (shown with nothing under it yet, as on its own page), then its rows.
            groups?.forEach { group ->
                val other = group.otherAccount
                val groupKey = other?.id ?: 0L
                val groupIds = group.rows.mapTo(HashSet()) { it.id }
                val inThisTab = inLibrary.filter { it.id in groupIds }
                val switchFirst = tab == ManageTab.MIXES || tab == ManageTab.ALBUMS
                if (inThisTab.isEmpty() && !switchFirst) return@forEach
                item(key = "group-$groupKey") {
                    AccountGroupHeader(
                        name = other?.let { stringResource(R.string.sync_account_spotify_named, it.name) } ?: stringResource(R.string.sync_source_spotify),
                    )
                }
                if (tab == ManageTab.MIXES) {
                    item(key = "group-$groupKey-mixes") { MixesSwitchFor(other, uiState, viewModel) }
                }
                if (tab == ManageTab.ALBUMS) {
                    item(key = "group-$groupKey-albums") { SpotifyAlbumsSwitchFor(other, uiState, viewModel) }
                }
                items(inThisTab, key = { it.id }) { rowContent(it) }
            }

            if (shown.isEmpty()) {
                item(key = "empty") {
                    Text(
                        text = if (q.isNotBlank()) {
                            stringResource(R.string.sync_manage_no_match, q)
                        } else {
                            stringResource(R.string.sync_manage_empty)
                        },
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(vertical = 12.dp),
                    )
                }
            } else {
                if (groups == null) items(inLibrary, key = { it.id }) { rowContent(it) }
                // What was taken out folds away; a search opens it, so a match is never hidden.
                if (out.isNotEmpty()) {
                    val open = showOut || q.isNotBlank()
                    item(key = "out-of-library") {
                        OutOfLibraryHeader(count = out.size, expanded = open, onToggle = { showOut = !showOut })
                    }
                    if (open) items(out, key = { it.id }) { rowContent(it) }
                }
            }
        }
    }

    // Saving every album can mean hundreds of downloads, so it says how many first.
    confirmSaveAll?.let { ids ->
        AlertDialog(
            onDismissRequest = { confirmSaveAll = null },
            title = { Text(pluralStringResource(R.plurals.sync_manage_save_all_albums_title, ids.size, ids.size)) },
            text = { Text(stringResource(R.string.sync_manage_save_all_albums_body)) },
            confirmButton = {
                TextButton(onClick = {
                    confirmSaveAll = null
                    viewModel.onSaveAll(ids)
                }) { Text(stringResource(R.string.sync_manage_save_all)) }
            },
            dismissButton = {
                TextButton(onClick = { confirmSaveAll = null }) { Text(stringResource(R.string.sync_cancel)) }
            },
        )
    }
}

@Composable
private fun PlaylistSaveRow(
    row: SyncPlaylistRow,
    saved: Boolean,
    onPhone: SavedSongsOnPhone?,
    onToggle: (Boolean) -> Unit,
    onSetInLibrary: (Boolean) -> Unit,
    onSetStack: (Boolean) -> Unit,
    onOpen: () -> Unit,
) {
    val inLibrary = !row.userHidden
    Row(
        modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        InLibraryCheck(
            inLibrary = inLibrary,
            playlistName = row.name,
            label = stringResource(R.string.sync_in_library),
            onState = stringResource(R.string.sync_in_library_on),
            offState = stringResource(R.string.sync_in_library_off),
            onToggle = onSetInLibrary,
        )
        // The cover opens what its words do: one stop for a remote, not two. Right from the words goes to the Stack pill.
        CoverTile(url = row.artUrl, modifier = Modifier.size(56.dp).alpha(if (inLibrary) 1f else 0.4f)
            .tvSkipped().clickable(role = Role.Button, onClick = onOpen))
        Column(Modifier.weight(1f).tvInnerButtons().tvFocusRingAround().clickable(role = Role.Button, onClick = onOpen), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                text = row.name,
                style = MaterialTheme.typography.bodyLarge,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            val songs = pluralStringResource(R.plurals.sync_songs_count, row.trackCount, row.trackCount)
            Text(
                text = when {
                    !inLibrary -> stringResource(R.string.sync_manage_not_in_library)
                    !saved -> songs
                    row.savedState(onPhone) == SavedState.All -> stringResource(R.string.sync_manage_on_phone, songs)
                    row.savedState(onPhone) == SavedState.Partly -> stringResource(R.string.sync_manage_on_phone_some, songs, onPhone?.onPhone ?: 0)
                    else -> songs
                },
                style = MaterialTheme.typography.bodySmall,
                color = if (saved && inLibrary) StashTheme.extendedColors.cyanLight else MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (row.stackable && inLibrary) {
                StackPill(stacking = row.stackSongs, playlistName = row.name, onToggle = onSetStack)
            }
        }
        SaveCircle(
            saved = saved,
            playlistName = row.name,
            saveLabel = stringResource(R.string.sync_save),
            savedState = stringResource(R.string.sync_saved_state),
            notSavedState = stringResource(R.string.sync_not_saved_state),
            onToggle = onToggle,
        )
    }
}

/**
 * A stackable mix's Stack switch, as a small pill under its song count: outlined "Stack" when
 * the mix mirrors this week's songs, filled "Stacking" when it keeps them all. A pill, not a
 * second switch on the row, so the save circle stays the row's one big control.
 */
@Composable
private fun StackPill(stacking: Boolean, playlistName: String, onToggle: (Boolean) -> Unit) {
    val label = stringResource(R.string.sync_stack)
    val stateOn = stringResource(R.string.sync_stack_on)
    val stateOff = stringResource(R.string.sync_stack_off)
    val shape = RoundedCornerShape(12.dp)
    Row(
        modifier = Modifier
            .padding(top = 4.dp)
            .tvFocusRing(shape)
            .clip(shape)
            .then(
                if (stacking) Modifier.background(MaterialTheme.colorScheme.primary.copy(alpha = 0.18f))
                else Modifier.border(1.dp, MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.4f), shape),
            )
            .clickable(role = Role.Switch) { onToggle(!stacking) }
            .semantics {
                contentDescription = "$label: $playlistName"
                stateDescription = if (stacking) stateOn else stateOff
            }
            .padding(horizontal = 10.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        Icon(
            imageVector = Icons.Filled.Layers,
            contentDescription = null,
            tint = if (stacking) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(14.dp),
        )
        Text(
            text = if (stacking) stringResource(R.string.sync_stacking) else label,
            style = MaterialTheme.typography.labelSmall,
            fontWeight = FontWeight.SemiBold,
            color = if (stacking) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/** The fold over the playlists taken out of the library: "Not in your library · 12". */
@Composable
private fun OutOfLibraryHeader(count: Int, expanded: Boolean, onToggle: () -> Unit) {
    val expandedDesc = stringResource(if (expanded) R.string.sync_state_expanded else R.string.sync_state_collapsed)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 10.dp)
            .tvFocusRingAround(corner = 10.dp, above = 0.dp)
            .clip(RoundedCornerShape(10.dp))
            .clickable(role = Role.Button, onClick = onToggle)
            .semantics { stateDescription = expandedDesc }
            .padding(vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = stringResource(R.string.sync_manage_out_section, count),
            style = MaterialTheme.typography.titleSmall,
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.weight(1f),
        )
        Icon(
            imageVector = if (expanded) Icons.Filled.ExpandLess else Icons.Filled.ExpandMore,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun TabPill(label: String, selected: Boolean, onClick: () -> Unit) {
    Text(
        text = label,
        style = MaterialTheme.typography.labelLarge,
        maxLines = 1,
        softWrap = false,
        fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
        color = if (selected) MaterialTheme.colorScheme.background else MaterialTheme.colorScheme.onSurface,
        modifier = Modifier
            .tvFocusRing(RoundedCornerShape(17.dp))
            .clip(RoundedCornerShape(17.dp))
            .background(if (selected) MaterialTheme.colorScheme.onBackground else StashTheme.extendedColors.glassBackgroundHover)
            .clickable(role = Role.Tab, onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 9.dp),
    )
}

@Composable
private fun SearchField(query: String, onQueryChange: (String) -> Unit, modifier: Modifier = Modifier) {
    val source = remember { MutableInteractionSource() }
    Row(
        modifier = modifier
            .fillMaxWidth()
            .height(44.dp)
            .tvFocusRingOf(source, RoundedCornerShape(22.dp))
            .clip(RoundedCornerShape(22.dp))
            .background(StashTheme.extendedColors.glassBackgroundHover)
            .padding(start = 14.dp, end = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Icon(Icons.Filled.Search, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(18.dp))
        Box(Modifier.weight(1f)) {
            if (query.isEmpty()) {
                Text(
                    text = stringResource(R.string.sync_manage_search),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            BasicTextField(
                value = query,
                onValueChange = onQueryChange,
                interactionSource = source,
                singleLine = true,
                textStyle = MaterialTheme.typography.bodyMedium.copy(color = MaterialTheme.colorScheme.onSurface),
                cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                modifier = Modifier.fillMaxWidth(),
            )
        }
        if (query.isNotEmpty()) {
            IconButton(onClick = { onQueryChange("") }) {
                Icon(Icons.Filled.Clear, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

/**
 * Master switch for discovering the service's own algorithmic mixes.
 *
 * Distinct from [MixHideRow] below, and the difference is the whole point:
 * hiding a mix removes it from Home but sync still fetches it every run. This
 * stops them being fetched at all, which is what shortens the sync people were
 * complaining about (#344), and stops new ones appearing (#335).
 */
@Composable
private fun DiscoverMixesRow(
    enabled: Boolean,
    onChange: (Boolean) -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .tvFocusRingAround(above = 0.dp)
            .clickable { onChange(!enabled) }
            .padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = stringResource(R.string.sync_discover_mixes_title),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Text(
                text = stringResource(if (enabled) R.string.sync_discover_mixes_on else R.string.sync_discover_mixes_off),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        com.stash.core.ui.components.StashSwitch(
            checked = enabled,
            onCheckedChange = onChange,
        )
    }
}

/**
 * The Mixes tab's switch for an account: [other]'s own (off by default), or with null the main
 * account's (and other services'), "Discover mixes automatically".
 */
@Composable
private fun MixesSwitchFor(other: SpotifyOtherAccount?, uiState: SyncUiState, viewModel: SyncViewModel) {
    if (other != null) {
        OtherAccountMixesRow(enabled = other.syncMixes, onChange = { viewModel.onSyncOtherAccountMixesChanged(other.id, it) })
    } else {
        DiscoverMixesRow(enabled = uiState.discoverAutoMixes, onChange = viewModel::onDiscoverAutoMixesChanged)
    }
}

/** The Albums tab's saved-albums switch for a Spotify account: [other]'s own, or with null the main account's. */
@Composable
private fun SpotifyAlbumsSwitchFor(other: SpotifyOtherAccount?, uiState: SyncUiState, viewModel: SyncViewModel) {
    if (other != null) {
        SyncSavedAlbumsRow(enabled = other.syncAlbums, onChange = { viewModel.onSyncOtherAccountAlbumsChanged(other.id, it) })
    } else {
        SyncSavedAlbumsRow(enabled = uiState.syncSpotifySavedAlbums, onChange = viewModel::onSyncSpotifySavedAlbumsChanged)
    }
}

/** An account's name over its rows on the page that lists every Spotify account's: its dot as the page header's. */
@Composable
private fun AccountGroupHeader(name: String) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(top = 18.dp, bottom = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Box(Modifier.size(8.dp).clip(CircleShape).background(StashTheme.extendedColors.spotifyGreen))
        Text(
            text = name,
            style = MaterialTheme.typography.titleSmall,
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.onBackground,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/**
 * An other Spotify account's mixes on or off for sync; off by default (its `spotify_accounts.sync_mixes`):
 * two accounts' "Daily Mix 1" would otherwise sit side by side on Home. Drawn as [DiscoverMixesRow],
 * which it stands in for on that account's page.
 */
@Composable
private fun OtherAccountMixesRow(
    enabled: Boolean,
    onChange: (Boolean) -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .tvFocusRingAround(above = 0.dp)
            .clickable { onChange(!enabled) }
            .padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = stringResource(R.string.sync_other_account_mixes_title),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Text(
                text = stringResource(if (enabled) R.string.sync_other_account_mixes_on else R.string.sync_other_account_mixes_off),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        com.stash.core.ui.components.StashSwitch(
            checked = enabled,
            onCheckedChange = onChange,
        )
    }
}

/** Spotify's saved albums on or off for sync; on by default (SyncPreferencesManager.syncSpotifySavedAlbums). */
@Composable
private fun SyncSavedAlbumsRow(
    enabled: Boolean,
    onChange: (Boolean) -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .tvFocusRingAround(above = 0.dp)
            .clickable { onChange(!enabled) }
            .padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = stringResource(R.string.sync_saved_albums_title),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Text(
                text = stringResource(if (enabled) R.string.sync_saved_albums_on else R.string.sync_saved_albums_off),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        com.stash.core.ui.components.StashSwitch(
            checked = enabled,
            onCheckedChange = onChange,
        )
    }
}

/**
 * What Home will actually do with the mix, in words. The rails show their 12
 * freshest mixes; an untouched mix surfaces when a sync adds to it, a pinned one
 * always leads, a hidden one never appears.
 */
@androidx.annotation.StringRes
internal fun homeVisibilityLabelRes(hidden: Boolean, pinned: Boolean): Int = when {
    hidden -> R.string.sync_home_visibility_hidden
    pinned -> R.string.sync_home_visibility_pinned
    else -> R.string.sync_home_visibility_default
}

internal fun homeVisibilityLabel(
    hidden: Boolean,
    pinned: Boolean,
    res: android.content.res.Resources,
): String = res.getString(homeVisibilityLabelRes(hidden, pinned))

// ── Last.fm (issue #255) ─────────────────────────────────────────────────────

/**
 * Manage surface for the Last.fm source. Last.fm has no public playlist
 * API, so there is nothing to import and nothing to list — the entire
 * source is the app-managed "Recommended by Last.fm" mix. This screen
 * hosts its toggle, an honest explainer of what the playlist is and where
 * it lands, and the connect hint when Last.fm isn't connected.
 */
@Composable
private fun LastFmManageContent(
    state: LastFmRecommendationState,
    onToggle: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier.padding(horizontal = 16.dp),
    ) {
        Text(
            text = stringResource(R.string.sync_lastfm_recommendations_header),
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            fontWeight = FontWeight.SemiBold,
            letterSpacing = 0.5.sp,
            modifier = Modifier.padding(top = 12.dp, bottom = 4.dp),
        )

        // The toggle row mirrors the other manage rows' shape so all three
        // manage screens read as siblings.
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .tvFocusRingAround(above = 0.dp)
                .clickable(enabled = state.connected) { onToggle(!state.enabled) }
                .padding(vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = stringResource(R.string.sync_lastfm_recommended_title),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Text(
                    text = when {
                        !state.connected ->
                            stringResource(R.string.sync_lastfm_connect_to_enable)
                        !state.enabled ->
                            stringResource(R.string.sync_lastfm_recommended_disabled_desc)
                        else ->
                            pluralStringResource(
                                R.plurals.sync_lastfm_synced_tracks,
                                state.trackCount ?: 0,
                                state.trackCount ?: 0,
                            )
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            com.stash.core.ui.components.StashSwitch(
                checked = state.connected && state.enabled,
                onCheckedChange = onToggle,
                enabled = state.connected,
            )
        }

        Text(
            text = stringResource(R.string.sync_lastfm_explainer),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(top = 4.dp),
        )
        Text(
            text = stringResource(R.string.sync_lastfm_find_it_hint),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            fontWeight = FontWeight.SemiBold,
            modifier = Modifier.padding(top = 8.dp),
        )

        Spacer(Modifier.height(80.dp))
    }
}
