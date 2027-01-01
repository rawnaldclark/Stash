package com.stash.feature.settings.account

import com.stash.core.ui.components.StashAlertDialog
import com.stash.core.ui.components.buttons.TextButton
import com.stash.core.ui.components.tvFocusRing
import com.stash.core.ui.components.tvInnerButtons
import com.stash.feature.settings.components.settingsTarget
import com.stash.feature.settings.components.SettingsKey
import android.app.KeyguardManager
import android.content.Context
import android.content.ContextWrapper
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricPrompt
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.Logout
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.Computer
import androidx.compose.material.icons.outlined.Favorite
import androidx.compose.material.icons.outlined.Key
import androidx.compose.material.icons.outlined.Language
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.PhoneAndroid
import androidx.compose.material.icons.outlined.Tune
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.autofill.ContentType
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.contentType
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.stash.core.data.repository.MusicRepository
import com.stash.core.data.weblink.LinkedDevice
import com.stash.core.data.weblink.WebLinkConfig
import com.stash.core.data.weblink.account.AccountProblem
import com.stash.core.data.weblink.account.AccountRepository
import com.stash.core.data.weblink.account.AccountResult
import com.stash.core.data.weblink.account.AccountState
import com.stash.core.data.weblink.account.LocalAccount
import com.stash.core.data.weblink.mirror.MirrorEngine
import com.stash.core.data.weblink.mirror.MirrorStatus
import com.stash.core.ui.components.StashSwitch
import com.stash.core.ui.theme.StashBackground
import com.stash.core.ui.theme.StashTheme
import com.stash.feature.settings.R
import com.stash.feature.settings.components.SettingsGroupCard
import com.stash.feature.settings.components.SettingsNavRow
import com.stash.feature.settings.components.SettingsRowPadH
import com.stash.feature.settings.components.SettingsRowPadV
import com.stash.feature.settings.components.SettingsSectionLabel
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

/*
 * Your Stash with an account (mockup `Account.dc.html`; signed out: the web board's invitation card). Built from the Settings
 * page's own cards and rows, so it sits in the page it lives on in both themes; the listener's covers (the ring, the
 * invitation's wall) are what makes it theirs.
 */

/**
 * What the account part of Your Stash reads and does. With the accounts flag off ([enabled] false) it reads nothing and
 * calls nothing: the page is exactly what it was.
 */
@HiltViewModel
class AccountPageViewModel @Inject constructor(
    private val accounts: AccountRepository,
    engine: MirrorEngine,
    music: MusicRepository,
    config: WebLinkConfig,
) : ViewModel() {
    val enabled: Boolean = config.accounts

    val state: StateFlow<AccountState> = accounts.state
    val mirror: StateFlow<MirrorStatus> = engine.status

    val covers: StateFlow<List<String>> = music.getAllAlbums()
        .map { albums -> albums.mapNotNull { it.artPath?.takeIf(String::isNotBlank) ?: it.artUrl?.takeIf(String::isNotBlank) }.distinct().take(32) }
        .catch { emit(emptyList()) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    private val _busy = MutableStateFlow(false)
    val busy: StateFlow<Boolean> = _busy.asStateFlow()

    private val _problem = MutableStateFlow<AccountProblem?>(null)

    /** Why the last action stopped; null once shown. */
    val problem: StateFlow<AccountProblem?> = _problem.asStateFlow()

    /** The problem came from typing the password to delete the account (its words differ). */
    var problemIsPassword = false
        private set

    private val _deleted = MutableStateFlow(false)

    /**
     * This phone just deleted its account: the page says so once in its own words ([deletedShown] after), never in the old
     * link's ("Unlinked from …", which the repository keeps quiet while the phone ends its own link).
     */
    val deleted: StateFlow<Boolean> = _deleted.asStateFlow()

    init {
        if (enabled) viewModelScope.launch { accounts.load() }
    }

    /** The page came back: read the account again (signed in only; signed out there is nothing to ask the server). */
    fun refresh() {
        if (!enabled) return
        viewModelScope.launch {
            accounts.load()
            if (accounts.state.value is AccountState.SignedIn) accounts.refresh()
        }
    }

    fun setSharing(on: Boolean) = act { accounts.setSharing(on) }

    fun signOut() = act { accounts.signOut() }

    fun deleteAccount(password: String) = act(password = true, onOk = { _deleted.value = true }) { accounts.deleteAccount(password) }

    fun deletedShown() {
        _deleted.value = false
    }

    fun passwordNoticeShown() {
        viewModelScope.launch { accounts.passwordNoticeShown() }
    }

    fun problemShown() {
        _problem.value = null
    }

    private fun act(password: Boolean = false, onOk: () -> Unit = {}, block: suspend () -> AccountResult) {
        if (_busy.value) return
        _busy.value = true
        viewModelScope.launch {
            try {
                when (val r = block()) {
                    is AccountResult.Failed -> {
                        problemIsPassword = password
                        _problem.value = r.problem
                    }
                    AccountResult.Ok -> onOk()
                }
            } finally {
                _busy.value = false
            }
        }
    }
}

// ------------------------------------------------------------------------------------------------ signed out

/**
 * The invitation, signed out: the listener's covers, what an account is for, the two ways in, and that it is optional.
 * Always dark, like every cover card in the app.
 *
 * The wall shows whole across the card's top ([INVITE_WALL_WINDOW]) and, dimmed, to the right of the headline; every word
 * sits on the card's ground ([InvitationScrim], as the web board's card lays a left-to-right fade behind its words). The
 * scrim is placed from the headline's measured bounds, so it follows the words at any width or font size.
 */
@Composable
internal fun AccountInvitation(covers: List<String>, onCreate: () -> Unit, onSignIn: () -> Unit) {
    val shape = RoundedCornerShape(24.dp)
    Box(Modifier.fillMaxWidth().clip(shape).border(1.dp, StashTheme.extendedColors.glassBorderBright, shape)) {
        AccountGroundInline {
            // The card's own coordinates, kept for the headline to measure itself against (not state: read in placement only).
            val card = remember { arrayOfNulls<LayoutCoordinates>(1) }
            // The headline's bounds in the card; null until it is first placed.
            var headline by remember { mutableStateOf<Rect?>(null) }
            Box(Modifier.fillMaxWidth().onPlaced { card[0] = it }) {
                CoverWall(covers, Modifier.matchParentSize(), shift = 5, fade = false)
                InvitationScrim(headline, Modifier.matchParentSize())
                Column(
                    Modifier.fillMaxWidth().padding(start = 20.dp, end = 20.dp, bottom = 20.dp, top = INVITE_WALL_WINDOW),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Text(
                        stringResource(R.string.account_welcome_title),
                        modifier = Modifier
                            .semantics { heading() }
                            .onPlaced { placed ->
                                // A parent's onPlaced runs before its children's, so the card's coordinates are current.
                                val c = card[0]
                                if (c != null && c.isAttached && placed.isAttached) headline = c.localBoundingBoxOf(placed, clipBounds = false)
                            },
                        color = MaterialTheme.colorScheme.onBackground,
                        style = MaterialTheme.typography.headlineMedium,
                    )
                    LeadText(stringResource(R.string.account_welcome_lead))
                    Spacer(Modifier.height(2.dp))
                    WhitePill(stringResource(R.string.account_create_action), onClick = onCreate)
                    GlassPill(stringResource(R.string.account_have_account_action), onClick = onSignIn, height = 48.dp)
                    NoteText(stringResource(R.string.account_optional_note))
                }
            }
        }
    }
}

/** The clear band of wall above the invitation's headline: the covers are the first thing the card shows. */
private val INVITE_WALL_WINDOW = 148.dp

/** How far above the headline the scrim behind it fades in. */
private val INVITE_FEATHER = 84.dp

/**
 * The invitation's scrim, in the card's ground, drawn from [headline]'s bounds:
 * - left to right behind the headline: solid to just past its right end, gone [INVITE_SIDE_FADE] further on, so the wall
 *   shows beside the words; its top fades in over [INVITE_FEATHER] (an offscreen layer and a DstIn mask);
 * - bottom up, from a quarter of the way down the headline to just under it: solid from there down, so the lead, the
 *   buttons and the note sit on plain ground whatever is on the covers behind them.
 * Both ramps are smoothsteps (flat at each end), so neither shows where it starts or stops. Before the headline is first
 * placed (one frame) the whole card is ground: never covers behind words without their scrim.
 */
@Composable
private fun InvitationScrim(headline: Rect?, modifier: Modifier) {
    val ground = StashBackground
    Box(
        modifier
            .graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }
            .drawBehind {
                val h = headline
                if (h == null) {
                    drawRect(ground)
                    return@drawBehind
                }
                // Left to right behind the headline (clamped: solid left of its start, clear right of its end)...
                drawRect(
                    Brush.horizontalGradient(
                        *smoothRamp(ground, from = 1f, to = 0f),
                        startX = h.right + INVITE_SIDE_SOLID.toPx(),
                        endX = h.right + INVITE_SIDE_SOLID.toPx() + INVITE_SIDE_FADE.toPx(),
                    ),
                )
                // ...faded in from above, so its top is never a line.
                drawRect(
                    Brush.verticalGradient(*smoothRamp(Color.Black, from = 0f, to = 1f), startY = h.top - INVITE_FEATHER.toPx(), endY = h.top),
                    blendMode = BlendMode.DstIn,
                )
                // Bottom up: everything from the headline's foot down is plain ground.
                drawRect(
                    Brush.verticalGradient(
                        *smoothRamp(ground, from = 0f, to = 1f),
                        startY = h.top + h.height * 0.25f,
                        endY = h.bottom + 6.dp.toPx(),
                    ),
                )
            },
    )
}

/** [color] from alpha [from] to alpha [to] on a smoothstep, as gradient stops (flat at both ends: no visible start or stop). */
private fun smoothRamp(color: Color, from: Float, to: Float): Array<Pair<Float, Color>> = Array(SMOOTH_STOPS) { i ->
    val t = i / (SMOOTH_STOPS - 1f)
    val s = t * t * (3f - 2f * t)
    t to color.copy(alpha = from + (to - from) * s)
}

private const val SMOOTH_STOPS = 7

/** Solid ground this far past the headline's right end, then the side fade. */
private val INVITE_SIDE_SOLID = 16.dp

/** How far the side fade runs before the wall shows through clear. */
private val INVITE_SIDE_FADE = 120.dp

/**
 * This phone is one of an account's devices without the account's key: it never signed in (added by a code), or ([oldKey])
 * its key is from before a "sign out everywhere". Say so, and offer to sign in, which takes the account's current key.
 */
@Composable
internal fun AccountMemberCard(name: String, oldKey: Boolean, covers: List<String>, onSignIn: () -> Unit) {
    SettingsGroupCard(
        rows = listOf {
            Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                    CoverRing(covers, 56.dp, ringColor = MaterialTheme.colorScheme.onSurface)
                    Text(stringResource(R.string.account_member_title, name), style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurface)
                }
                Text(
                    stringResource(if (oldKey) R.string.account_member_old_key_body else R.string.account_member_body),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                PageButton(stringResource(R.string.account_sign_in_action), onClick = onSignIn)
            }
        },
    )
}

/**
 * The account's file can't be read just now (a passing Keystore error): neither the invitation nor the account, only that,
 * and a way to read it again. Nothing on the page acts on the account meanwhile.
 */
@Composable
internal fun AccountUnreadableCard(busy: Boolean, onRetry: () -> Unit) {
    SettingsGroupCard(
        rows = listOf {
            Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(stringResource(R.string.account_unreadable_title), style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurface)
                Text(stringResource(R.string.account_unreadable_body), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                PageButton(stringResource(R.string.account_try_again), onClick = onRetry, enabled = !busy)
            }
        },
    )
}

// ------------------------------------------------------------------------------------------------ signed in

/** The ring of four covers, the Stash name, and how many devices are in sync. */
@Composable
internal fun AccountHeader(name: String, deviceCount: Int, syncing: Boolean, covers: List<String>) {
    Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        CoverRing(covers, 76.dp, ringColor = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.92f))
        Spacer(Modifier.width(16.dp))
        Column(Modifier.weight(1f)) {
            Text(
                name,
                modifier = Modifier.semantics { heading() },
                style = MaterialTheme.typography.headlineMedium,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Row(Modifier.padding(top = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(8.dp).background(if (syncing) StashTheme.extendedColors.warning else StashTheme.extendedColors.success, CircleShape))
                Spacer(Modifier.width(8.dp))
                val devices = pluralStringResource(R.plurals.account_devices_count, deviceCount, deviceCount)
                Text(
                    stringResource(if (syncing) R.string.account_status_syncing else R.string.account_status_in_sync, devices),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

/** What still needs the listener on this phone: shown above everything else, each one a row into the flow. */
@Composable
internal fun AccountNotices(
    state: AccountState.SignedIn,
    likesQuestion: Boolean,
    onOpen: (String) -> Unit,
    onPasswordNoticeShown: () -> Unit,
) {
    val rows = mutableListOf<@Composable () -> Unit>()
    if (state.everywhereUnfinished) {
        // Its answer never came: running it again sends the same new key (the flow asks for the screen lock first).
        rows += {
            SettingsNavRow(
                title = stringResource(R.string.account_everywhere_unfinished_title),
                subtitle = stringResource(R.string.account_everywhere_unfinished_subtitle),
                leadingIcon = Icons.AutoMirrored.Outlined.Logout,
                onClick = { onOpen(AccountStart.EVERYWHERE) },
            )
        }
    }
    if (state.mustSetPassword) {
        rows += {
            SettingsNavRow(
                title = stringResource(R.string.account_set_password_first_title),
                subtitle = stringResource(R.string.account_set_password_first_subtitle),
                leadingIcon = Icons.Outlined.Lock,
                onClick = { onOpen(AccountStart.PASSWORD) },
            )
        }
    }
    if (state.setup != null) {
        rows += {
            SettingsNavRow(
                title = stringResource(R.string.account_finish_setup_title),
                subtitle = stringResource(if (state.setup == LocalAccount.SETUP_RECOVERY) R.string.account_finish_setup_code else R.string.account_finish_setup_choice),
                leadingIcon = Icons.Outlined.Tune,
                onClick = { onOpen(AccountStart.SETUP) },
            )
        }
    }
    if (likesQuestion) {
        rows += {
            SettingsNavRow(
                title = stringResource(R.string.account_likes_waiting_title),
                subtitle = stringResource(R.string.account_likes_waiting_subtitle),
                leadingIcon = Icons.Outlined.Favorite,
                onClick = { onOpen(AccountStart.LIKES) },
            )
        }
    }
    if (state.passwordChangedElsewhere) {
        rows += {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = SettingsRowPadH, vertical = SettingsRowPadV),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(Icons.Outlined.Key, contentDescription = null, modifier = Modifier.size(18.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                Spacer(Modifier.width(12.dp))
                Text(
                    stringResource(R.string.account_password_changed_elsewhere),
                    modifier = Modifier.weight(1f),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                TextButton(onClick = onPasswordNoticeShown) { Text(stringResource(R.string.settings_ok)) }
            }
        }
    }
    if (rows.isNotEmpty()) SettingsGroupCard(rows = rows)
}

/** Devices: this phone, the others each with Sign out, and Add a device (the code scanner). */
@Composable
internal fun AccountDevices(
    devices: List<Pair<LinkedDevice, String>>,
    busy: Boolean,
    onSignOut: (LinkedDevice) -> Unit,
    onRename: (LinkedDevice) -> Unit,
    onAdd: () -> Unit,
) {
    SettingsSectionLabel(stringResource(R.string.settings_your_stash_section_devices), modifier = Modifier.settingsTarget(SettingsKey.YS_DEVICES))
    if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
    val rows = mutableListOf<@Composable () -> Unit>()
    for ((d, seen) in devices) {
        rows += {
            Row(
                Modifier
                    .fillMaxWidth()
                    .heightIn(min = 64.dp)
                    .tvInnerButtons()
                    .clickable(enabled = !busy, role = Role.Button) { onRename(d) }
                    .padding(horizontal = SettingsRowPadH, vertical = SettingsRowPadV),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(
                    when (d.type) {
                        "phone" -> Icons.Outlined.PhoneAndroid
                        "web" -> Icons.Outlined.Language
                        else -> Icons.Outlined.Computer
                    },
                    contentDescription = null,
                    modifier = Modifier.size(18.dp),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Text(d.name, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurface, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(seen, style = MaterialTheme.typography.bodySmall, color = StashTheme.extendedColors.textTertiary)
                }
                if (!d.isMe) {
                    val describe = stringResource(R.string.account_device_sign_out_title, d.name)
                    TextButton(
                        onClick = { onSignOut(d) },
                        enabled = !busy,
                        modifier = Modifier.heightIn(min = 48.dp).semantics { contentDescription = describe },
                    ) { Text(stringResource(R.string.account_device_sign_out)) }
                }
            }
        }
    }
    rows += {
        SettingsNavRow(
            title = stringResource(R.string.account_add_device_title),
            subtitle = stringResource(R.string.account_add_device_subtitle),
            leadingIcon = Icons.Outlined.Add,
            onClick = { if (!busy) onAdd() },
        )
    }
    SettingsGroupCard(rows = rows)
}

/** Your listening: the one switch. (Export and Delete what Stash has come with the listening record, phase A3.) */
@Composable
internal fun AccountListening(sharing: Boolean?, busy: Boolean, onChange: (Boolean) -> Unit) {
    SettingsSectionLabel(stringResource(R.string.account_section_listening))
    val title = stringResource(R.string.account_share_on_title)
    SettingsGroupCard(
        rows = listOf {
            Row(
                Modifier
                    .fillMaxWidth()
                    .heightIn(min = 64.dp)
                    .clickable(enabled = !busy, role = Role.Switch) { onChange(sharing != true) }
                    .padding(horizontal = SettingsRowPadH, vertical = SettingsRowPadV),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Text(title, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurface)
                    Text(
                        stringResource(
                            when (sharing) {
                                true -> R.string.account_sharing_on
                                false -> R.string.account_sharing_off
                                null -> R.string.account_sharing_choose
                            },
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = StashTheme.extendedColors.textTertiary,
                    )
                }
                Spacer(Modifier.width(12.dp))
                // The row is the switch for a screen reader (one thing to press, with its state); the thumb only shows it.
                StashSwitch(checked = sharing == true, onCheckedChange = null, enabled = !busy)
            }
        },
    )
}

/** Signing in: change password, the recovery code, sign out everywhere. */
@Composable
internal fun AccountSigningIn(hasRecoveryCode: Boolean, busy: Boolean, onChangePassword: () -> Unit, onRecoveryCode: () -> Unit, onEverywhere: () -> Unit) {
    SettingsSectionLabel(stringResource(R.string.account_section_signing_in))
    SettingsGroupCard(
        rows = listOf(
            {
                SettingsNavRow(
                    title = stringResource(R.string.account_change_password_title),
                    subtitle = stringResource(R.string.account_change_password_subtitle),
                    leadingIcon = Icons.Outlined.Lock,
                    onClick = { if (!busy) onChangePassword() },
                )
            },
            {
                SettingsNavRow(
                    title = stringResource(R.string.account_recovery_code_label),
                    subtitle = stringResource(if (hasRecoveryCode) R.string.account_recovery_row_saved else R.string.account_recovery_row_none),
                    leadingIcon = Icons.Outlined.Key,
                    onClick = { if (!busy) onRecoveryCode() },
                )
            },
            {
                SettingsNavRow(
                    title = stringResource(R.string.account_everywhere_action),
                    subtitle = stringResource(R.string.account_everywhere_subtitle),
                    leadingIcon = Icons.AutoMirrored.Outlined.Logout,
                    onClick = { if (!busy) onEverywhere() },
                )
            },
        ),
    )
}

/** The page's end: sign out of this phone, delete the account, and the 4-month line. */
@Composable
internal fun AccountFooter(busy: Boolean, onSignOut: () -> Unit, onDelete: () -> Unit) {
    Column(Modifier.fillMaxWidth().padding(top = 4.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(6.dp)) {
        PageButton(stringResource(R.string.account_sign_out_phone), onClick = onSignOut, enabled = !busy)
        TextButton(
            onClick = onDelete,
            enabled = !busy,
            modifier = Modifier.heightIn(min = 48.dp),
            colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
        ) { Text(stringResource(R.string.account_delete_action)) }
        Text(
            stringResource(R.string.account_page_note),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = androidx.compose.ui.text.style.TextAlign.Center,
            modifier = Modifier.padding(horizontal = 12.dp),
        )
    }
}

/** The page's own pill: glass in the page's theme (the white pill belongs to the dark account screens). */
@Composable
private fun PageButton(text: String, onClick: () -> Unit, enabled: Boolean = true) {
    val shape = RoundedCornerShape(28.dp)
    Box(
        Modifier
            .fillMaxWidth()
            .height(56.dp)
            .tvFocusRing(shape)
            .clip(shape)
            .background(StashTheme.extendedColors.glassBackgroundHover)
            .border(1.dp, StashTheme.extendedColors.glassBorderBright, shape)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Text(text, style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurface.copy(alpha = if (enabled) 1f else 0.45f))
    }
}

/** "Delete your account?": the password is the confirmation (the server wants its proof). */
@Composable
internal fun DeleteAccountDialog(busy: Boolean, onDelete: (String) -> Unit, onDismiss: () -> Unit) {
    // Plain synchronous state, set in onValueChange: a value sent round a flow drops characters while typing.
    var password by remember { mutableStateOf("") }
    StashAlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        containerColor = MaterialTheme.colorScheme.surface,
        shape = MaterialTheme.shapes.large,
        title = { Text(stringResource(R.string.account_delete_title), style = MaterialTheme.typography.titleLarge) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(stringResource(R.string.account_delete_body), style = MaterialTheme.typography.bodyMedium)
                OutlinedTextField(
                    value = password,
                    onValueChange = { password = it.take(256) },
                    singleLine = true,
                    label = { Text(stringResource(R.string.account_password_label)) },
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false, imeAction = ImeAction.Done),
                    keyboardActions = KeyboardActions(onDone = { if (password.isNotEmpty() && !busy) onDelete(password) }),
                    modifier = Modifier.semantics { contentType = ContentType.Password },
                )
                if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
            }
        },
        confirmButton = {
            TextButton(
                onClick = { onDelete(password) },
                enabled = password.isNotEmpty() && !busy,
                colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
            ) { Text(stringResource(R.string.account_delete_action)) }
        },
        dismissButton = { TextButton(onClick = onDismiss, enabled = !busy) { Text(stringResource(R.string.settings_cancel)) } },
    )
}

// ------------------------------------------------------------------------------------------------ the screen lock

/**
 * Asks for the phone's screen lock (fingerprint, face, or its PIN, pattern or password) before a new password is set
 * without the old one, and before "sign out everywhere" (design §4.4). [onPassed] runs once it is passed, [onRefused] when
 * the listener backs out of it, it fails for good, or it can't be shown at all (no FragmentActivity to show it in: never
 * taken as passed). A phone with no screen lock set has nothing to ask: it goes straight on, since whoever holds it could
 * add a lock first anyway. The caller records the pass ([ScreenLockPass]); this only asks.
 */
internal fun confirmScreenLock(context: Context, title: String, subtitle: String, onPassed: () -> Unit, onRefused: () -> Unit) {
    val activity = context.findFragmentActivity()
    if (activity == null) {
        onRefused()
        return
    }
    val allowed = BiometricManager.Authenticators.BIOMETRIC_WEAK or BiometricManager.Authenticators.DEVICE_CREDENTIAL
    val ready = BiometricManager.from(context).canAuthenticate(allowed) == BiometricManager.BIOMETRIC_SUCCESS
    // No PIN, pattern or password at all: nothing to ask. A lock that is set is always asked for, even when the biometric
    // library can't tell what it can use: the prompt then fails, which is a refusal.
    val locked = context.getSystemService(KeyguardManager::class.java)?.isDeviceSecure ?: true
    if (!ready && !locked) {
        onPassed()
        return
    }
    val prompt = BiometricPrompt(
        activity,
        ContextCompat.getMainExecutor(context),
        object : BiometricPrompt.AuthenticationCallback() {
            override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) = onPassed()

            // Backed out, too many tries, no way to ask: refused. (A single wrong finger is onAuthenticationFailed: the
            // sheet stays up for another try.)
            override fun onAuthenticationError(errorCode: Int, errString: CharSequence) = onRefused()
        },
    )
    try {
        // With the device credential allowed there is no Cancel button to name: the system's own sheet has its way out.
        prompt.authenticate(BiometricPrompt.PromptInfo.Builder().setTitle(title).setSubtitle(subtitle).setAllowedAuthenticators(allowed).build())
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        // A combination this Android version refuses, an activity going away: not passed.
        onRefused()
    }
}

private fun Context.findFragmentActivity(): FragmentActivity? {
    var c: Context? = this
    while (c is ContextWrapper) {
        if (c is FragmentActivity) return c
        c = c.baseContext
    }
    return null
}

/** Icons for the page's rows, named once. */
internal val AccountIcon: ImageVector get() = Icons.Outlined.Key
