package com.stash.feature.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Extension
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.material.icons.rounded.GraphicEq
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.Palette
import androidx.compose.material.icons.rounded.Person
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.onFocusChanged
import com.stash.core.ui.components.isTv
import com.stash.feature.settings.components.SettingsFocusRequest
import com.stash.feature.settings.components.SettingsGroupCard
import com.stash.feature.settings.components.SettingsNavRow
import com.stash.feature.settings.components.SettingsSearchField
import com.stash.feature.settings.components.SupportBanner
import com.stash.core.ui.components.bottomChromePadding
import com.stash.feature.settings.addons.title

/**
 * The Settings hub — the host for `composable<SettingsRoute>`.
 *
 * This is the hub of the hub-and-spoke Settings redesign: a pinned Support
 * banner, a cross-settings search pill, and seven category rows. Each row shows a
 * current-state subtitle (derived purely by [settingsHubSummaries]) plus a thin
 * leading icon and a trailing chevron, and navigates to one of the seven category
 * "spoke" screens (built in later tasks) via the `onOpen*` callbacks.
 *
 * Pure host: it owns no navigation itself — the caller wires every `onOpen*`
 * and [onOpenUrl]. It shares the existing [SettingsViewModel] so the
 * subtitles reflect live playback/quality/account/library/appearance/version
 * state.
 */
@Composable
fun SettingsHubScreen(
    onOpenPlayback: () -> Unit,
    onOpenAudioQuality: () -> Unit,
    onOpenAccounts: () -> Unit,
    onOpenLibraryStorage: () -> Unit,
    onOpenAppearance: () -> Unit,
    onOpenAbout: () -> Unit,
    onOpenUrl: (String) -> Unit,
    onOpenLosslessSources: () -> Unit,
    onOpenEqualizer: () -> Unit,
    /** Settings › Add-ons: the play order, each add-on's page, Add from a link (add-ons phase 4 §2.1). */
    onOpenAddons: () -> Unit,
    /** Library & Storage › Your Stash, for a search hit; null when the link is switched off in this build. */
    onOpenYourStash: (() -> Unit)? = null,
    onOpenHomeLayout: () -> Unit,
    modifier: Modifier = Modifier,
    viewModel: SettingsViewModel = hiltViewModel(),
    supportCard: SupportCardViewModel = hiltViewModel(),
    accountVm: com.stash.feature.settings.account.AccountPageViewModel = hiltViewModel(),
) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val streamingEnabled by viewModel.streamingEnabled.collectAsStateWithLifecycle()
    val streamOnCellular by viewModel.streamOnCellular.collectAsStateWithLifecycle()

    // This module has no BuildConfig; read the version name from the package
    // manager exactly as the legacy SettingsScreen does, with the same fallback.
    val context = LocalContext.current
    val versionName = remember(context) {
        runCatching {
            context.packageManager.getPackageInfo(context.packageName, 0).versionName
        }.getOrNull() ?: "0.3.5-beta.1"
    }

    val listenBrainz by viewModel.listenBrainzState.collectAsStateWithLifecycle()
    val cloud: com.stash.feature.settings.cloud.CloudStorageViewModel = hiltViewModel()
    val cloudAccounts by cloud.accounts.collectAsStateWithLifecycle()
    val soundCloud: SoundCloudAccountViewModel = hiltViewModel()
    val soundCloudSession by soundCloud.session.collectAsStateWithLifecycle()
    val otherAccounts = buildList {
        if (soundCloudSession != null) add("SoundCloud")
        if (listenBrainz is com.stash.feature.settings.components.ListenBrainzState.Connected) add("ListenBrainz")
        cloudAccounts.map { it.account.provider.displayName }.distinct().forEach(::add)
    }
    val smallerDownloads by viewModel.smallerDownloads.collectAsStateWithLifecycle()
    val summaries = settingsHubSummaries(uiState, versionName, streamingEnabled, streamOnCellular, otherAccounts, context.resources, smallerDownloads)
    val addonsHub: com.stash.feature.settings.addons.AddonsHubViewModel = hiltViewModel()
    val addonRows by addonsHub.rows.collectAsStateWithLifecycle()

    var searchQuery by remember { mutableStateOf("") }
    val hiddenInSearch = hiddenCloudSettings(
        available = cloud.available,
        connected = cloudAccounts.isNotEmpty(),
        driveSignedIn = cloudAccounts.any { it.signedIn && it.account.provider == com.stash.core.model.CloudProvider.GOOGLE_DRIVE },
    )
    val searchIndex = remember(context, hiddenInSearch) {
        searchableIndex(
            settingsSearchIndex(context),
            yourStash = onOpenYourStash != null,
            hidden = hiddenInSearch,
        )
    }
    val pageTitles = remember(context) {
        mapOf(
            SettingsPage.PLAYBACK to context.getString(R.string.settings_playback_title),
            SettingsPage.AUDIO to context.getString(R.string.settings_audio_quality_title),
            SettingsPage.LOSSLESS_SOURCES to context.getString(R.string.settings_audio_quality_title) +
                " › " + context.getString(R.string.settings_lossless_sources_title),
            SettingsPage.EQUALIZER to context.getString(R.string.settings_audio_quality_title) +
                " › " + context.getString(R.string.settings_equalizer_title),
            SettingsPage.ADDONS to context.getString(R.string.settings_addons_title),
            SettingsPage.ACCOUNTS to context.getString(R.string.settings_accounts_sync_title),
            SettingsPage.LIBRARY to context.getString(R.string.settings_library_storage_title),
            SettingsPage.YOUR_STASH to context.getString(R.string.settings_your_stash_title),
            SettingsPage.APPEARANCE to context.getString(R.string.settings_appearance_title),
            SettingsPage.HOME_LAYOUT to context.getString(R.string.settings_appearance_title) +
                " › " + context.getString(R.string.settings_home_layout_section),
            SettingsPage.ABOUT to context.getString(R.string.settings_about_title),
        )
    }
    val searchResults = remember(searchQuery, searchIndex) {
        searchSettings(searchQuery, searchIndex) { pageTitles.getValue(it) }
    }
    fun open(page: SettingsPage) = when (page) {
        SettingsPage.PLAYBACK -> onOpenPlayback()
        SettingsPage.AUDIO -> onOpenAudioQuality()
        SettingsPage.LOSSLESS_SOURCES -> onOpenLosslessSources()
        SettingsPage.EQUALIZER -> onOpenEqualizer()
        SettingsPage.ADDONS -> onOpenAddons()
        SettingsPage.ACCOUNTS -> onOpenAccounts()
        SettingsPage.LIBRARY -> onOpenLibraryStorage()
        SettingsPage.YOUR_STASH -> onOpenYourStash?.invoke()
        SettingsPage.APPEARANCE -> onOpenAppearance()
        SettingsPage.HOME_LAYOUT -> onOpenHomeLayout()
        SettingsPage.ABOUT -> onOpenAbout()
    }
    fun iconOf(page: SettingsPage) = when (page) {
        SettingsPage.PLAYBACK -> Icons.Rounded.PlayArrow
        SettingsPage.AUDIO, SettingsPage.LOSSLESS_SOURCES, SettingsPage.EQUALIZER -> Icons.Rounded.GraphicEq
        SettingsPage.ADDONS -> Icons.Rounded.Extension
        SettingsPage.ACCOUNTS -> Icons.Rounded.Person
        SettingsPage.LIBRARY, SettingsPage.YOUR_STASH -> Icons.Rounded.FolderOpen
        SettingsPage.APPEARANCE, SettingsPage.HOME_LAYOUT -> Icons.Rounded.Palette
        SettingsPage.ABOUT -> Icons.Rounded.Info
    }

    // Consume any pending deep-link focus from Home banners ("fix lossless" /
    // Last.fm nudge) once on entry and drill into the relevant spoke. The
    // monolith satisfied this by scrolling a single screen; in hub-and-spoke we
    // navigate to the category that owns the control instead.
    androidx.compose.runtime.LaunchedEffect(Unit) {
        // Back at the hub: a result's setting that no page showed is not asked for again.
        SettingsFocusRequest.clear()
        when (viewModel.consumeDeepLinkFocus()) {
            com.stash.core.data.navigation.SettingsFocus.LOSSLESS -> onOpenAudioQuality()
            com.stash.core.data.navigation.SettingsFocus.LASTFM -> onOpenAccounts()
            null -> Unit
        }
    }

    // On a TV the page opens on one of its rows: on the field, the keyboard would come up over the page. The field can be
    // walked to from there.
    val tv = isTv()
    var pageFocused by remember { mutableStateOf(false) }
    Column(
        modifier = modifier
            .then(if (tv) Modifier.onFocusChanged { pageFocused = it.hasFocus } else Modifier)
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 16.dp)
            // Edge to edge under the glass mini player + tab bar.
            .padding(bottom = bottomChromePadding()),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        // No "Settings" title: the tab bar already says where you are.
        // Your Stash first (owner 12-02: signing in was buried in Library & Storage): who is signed in, or the way in.
        if (onOpenYourStash != null && searchQuery.isBlank()) {
            YourStashTopRow(accountVm, onOpenYourStash)
        }
        val support by supportCard.state.collectAsStateWithLifecycle()
        SupportBanner(state = support, onOpenUrl = onOpenUrl)
        SettingsSearchField(
            value = searchQuery,
            onValueChange = { searchQuery = it },
            modifier = if (tv && !pageFocused) Modifier.focusProperties { canFocus = false } else Modifier,
        )
        if (searchQuery.isNotBlank()) {
            if (searchResults.isEmpty()) {
                Text(
                    text = stringResource(R.string.settings_search_no_results, searchQuery),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 4.dp),
                )
            } else {
                SettingsGroupCard(
                    rows = searchResults.map { result ->
                        {
                            SettingsNavRow(
                                title = result.title,
                                subtitle = pageTitles.getValue(result.page),
                                leadingIcon = iconOf(result.page),
                                onClick = {
                                    searchQuery = ""
                                    // The page opens scrolled to this setting, with a short highlight.
                                    SettingsFocusRequest.request(result.key)
                                    open(result.page)
                                },
                            )
                        }
                    },
                )
            }
            return@Column
        }
        SettingsGroupCard(
            rows = listOf(
                {
                    SettingsNavRow(
                        title = stringResource(R.string.settings_playback_title),
                        subtitle = summaries.playback,
                        leadingIcon = Icons.Rounded.PlayArrow,
                        onClick = onOpenPlayback,
                    )
                },
                {
                    SettingsNavRow(
                        title = stringResource(R.string.settings_audio_quality_title),
                        subtitle = summaries.audioQuality,
                        leadingIcon = Icons.Rounded.GraphicEq,
                        onClick = onOpenAudioQuality,
                    )
                },
                {
                    // What is on, in the order it is asked: "Tidal, Hi-Fi Relay".
                    val names = addonRows.map { it.title() }
                    SettingsNavRow(
                        title = stringResource(R.string.settings_addons_title),
                        subtitle = if (names.isEmpty()) stringResource(R.string.settings_addons_hub_empty) else names.joinToString(", "),
                        leadingIcon = Icons.Rounded.Extension,
                        onClick = onOpenAddons,
                    )
                },
                {
                    SettingsNavRow(
                        title = stringResource(R.string.settings_accounts_sync_title),
                        subtitle = summaries.accounts,
                        leadingIcon = Icons.Rounded.Person,
                        onClick = onOpenAccounts,
                    )
                },
                {
                    SettingsNavRow(
                        title = stringResource(R.string.settings_library_storage_title),
                        subtitle = summaries.libraryStorage,
                        leadingIcon = Icons.Rounded.FolderOpen,
                        onClick = onOpenLibraryStorage,
                    )
                },
                {
                    SettingsNavRow(
                        title = stringResource(R.string.settings_appearance_title),
                        subtitle = summaries.appearance,
                        leadingIcon = Icons.Rounded.Palette,
                        onClick = onOpenAppearance,
                    )
                },
                {
                    SettingsNavRow(
                        title = stringResource(R.string.settings_about_title),
                        subtitle = summaries.about,
                        leadingIcon = Icons.Rounded.Info,
                        onClick = onOpenAbout,
                    )
                },
            ),
        )
    }
}

/**
 * The first row of Settings: Your Stash. Signed in, the Stash name beside the ring of the listener's covers; signed out, the
 * way in. Either way it opens Your Stash, where the account is (its invitation, or its devices and sign-in). With accounts
 * off in this build it is the plain Your Stash row.
 */
@Composable
private fun YourStashTopRow(
    accountVm: com.stash.feature.settings.account.AccountPageViewModel,
    onOpen: () -> Unit,
) {
    val state by accountVm.state.collectAsStateWithLifecycle()
    val covers by accountVm.covers.collectAsStateWithLifecycle()
    val on = accountVm.enabled
    val (title, subtitle) = if (!on) {
        stringResource(R.string.settings_your_stash_title) to stringResource(R.string.settings_your_stash_nav_subtitle)
    } else when (val s = state) {
        is com.stash.core.data.weblink.account.AccountState.SignedIn ->
            s.name to stringResource(R.string.settings_hub_stash_signed_in_subtitle)
        is com.stash.core.data.weblink.account.AccountState.Member ->
            s.name to stringResource(R.string.settings_hub_stash_member_subtitle)
        com.stash.core.data.weblink.account.AccountState.Unreadable ->
            stringResource(R.string.settings_your_stash_title) to stringResource(R.string.settings_hub_stash_unreadable_subtitle)
        else -> stringResource(R.string.settings_hub_stash_sign_in_title) to stringResource(R.string.settings_hub_stash_sign_in_subtitle)
    }
    SettingsGroupCard(
        rows = listOf(
            {
                SettingsNavRow(
                    title = title,
                    subtitle = subtitle,
                    leadingContent = {
                        com.stash.feature.settings.account.CoverRing(
                            covers,
                            44.dp,
                            ringColor = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.92f),
                        )
                    },
                    onClick = onOpen,
                )
            },
        ),
    )
}
