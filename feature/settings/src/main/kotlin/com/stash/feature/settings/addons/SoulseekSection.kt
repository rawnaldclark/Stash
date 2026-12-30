package com.stash.feature.settings.addons

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.stash.core.data.weblink.account.AccountRepository
import com.stash.core.data.weblink.account.AccountState
import com.stash.data.download.lossless.soulseek.SoulseekAccountState
import com.stash.data.download.lossless.soulseek.SoulseekClient
import com.stash.data.download.lossless.soulseek.SoulseekCredentialStore
import com.stash.feature.settings.R
import com.stash.feature.settings.components.SettingsGroupCard
import com.stash.feature.settings.components.SettingsNavRow
import com.stash.feature.settings.components.SettingsSectionLabel
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

data class SoulseekSignIn(
    val open: Boolean = false,
    val busy: Boolean = false,
    val error: String? = null,
    /** The Stash account's username, filled in as a starting point; empty without a Stash account. */
    val suggestedName: String = "",
    /** Outcome of a password change: null until one finishes. */
    val passwordChanged: Boolean? = null,
)

@HiltViewModel
class SoulseekViewModel @Inject constructor(
    private val client: SoulseekClient,
    private val store: SoulseekCredentialStore,
    private val accounts: AccountRepository,
) : ViewModel() {
    val account = store.state.stateIn(
        viewModelScope,
        SharingStarted.WhileSubscribed(5_000),
        SoulseekAccountState(username = null),
    )
    private val _signIn = MutableStateFlow(SoulseekSignIn())
    val signIn = _signIn.asStateFlow()

    fun open() {
        viewModelScope.launch {
            accounts.load() // reads this phone only, no network
            val stashName = when (val account = accounts.state.value) {
                is AccountState.SignedIn -> account.name
                is AccountState.Member -> account.name
                else -> ""
            }
            _signIn.value = SoulseekSignIn(open = true, suggestedName = stashName)
        }
    }
    fun dismiss() { if (!_signIn.value.busy) _signIn.value = SoulseekSignIn() }
    fun changePassword(newPassword: String) {
        if (_signIn.value.busy || newPassword.isEmpty()) return
        _signIn.value = _signIn.value.copy(busy = true, passwordChanged = null)
        viewModelScope.launch {
            val changed = client.changePassword(newPassword)
            _signIn.value = _signIn.value.copy(busy = false, passwordChanged = changed)
        }
    }

    fun signOut() {
        viewModelScope.launch {
            client.signOut()
            _signIn.value = SoulseekSignIn()
        }
    }

    fun submit(username: String, password: String) {
        if (_signIn.value.busy || username.isBlank() || password.isEmpty()) return
        _signIn.value = _signIn.value.copy(busy = true, error = null)
        viewModelScope.launch {
            val error = client.signIn(username.trim(), password)
            _signIn.value = if (error == null) SoulseekSignIn() else _signIn.value.copy(busy = false, error = error)
        }
    }
}

/**
 * Settings > Add-ons: while signed out, a row to sign in. Once signed in Soulseek is a row of the
 * play order (dragged and switched like Tidal), and tapping it opens the sign-out dialog here.
 */
@Composable
internal fun SoulseekSection(viewModel: SoulseekViewModel = hiltViewModel()) {
    val account by viewModel.account.collectAsStateWithLifecycle()
    val signIn by viewModel.signIn.collectAsStateWithLifecycle()
    val name = account.username

    if (name == null) {
        SettingsSectionLabel(stringResource(R.string.settings_soulseek_section))
        SettingsGroupCard(
            rows = listOf<@Composable () -> Unit>(
                {
                    SettingsNavRow(
                        title = stringResource(R.string.settings_soulseek_title),
                        subtitle = stringResource(R.string.settings_soulseek_signed_out),
                        onClick = viewModel::open,
                    )
                },
            ),
        )
    }

    if (!signIn.open) return

    if (name != null) {
        var newPassword by remember { mutableStateOf("") }
        var repeated by remember { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = viewModel::dismiss,
            title = { Text(stringResource(R.string.settings_soulseek_title)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(stringResource(R.string.settings_soulseek_signed_in, name))
                    Text(stringResource(R.string.settings_soulseek_forgot_note), style = MaterialTheme.typography.bodySmall)
                    OutlinedTextField(
                        value = newPassword,
                        onValueChange = { newPassword = it },
                        label = { Text(stringResource(R.string.settings_soulseek_new_password)) },
                        singleLine = true,
                        visualTransformation = PasswordVisualTransformation(),
                    )
                    OutlinedTextField(
                        value = repeated,
                        onValueChange = { repeated = it },
                        label = { Text(stringResource(R.string.settings_soulseek_repeat_password)) },
                        singleLine = true,
                        visualTransformation = PasswordVisualTransformation(),
                    )
                    TextButton(
                        onClick = { viewModel.changePassword(newPassword) },
                        enabled = !signIn.busy && newPassword.isNotEmpty() && newPassword == repeated,
                    ) {
                        Text(stringResource(R.string.settings_soulseek_change_password))
                    }
                    signIn.passwordChanged?.let { changed ->
                        Text(
                            text = stringResource(
                                if (changed) {
                                    R.string.settings_soulseek_password_changed
                                } else {
                                    R.string.settings_soulseek_password_unconfirmed
                                },
                            ),
                            color = if (changed) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error,
                        )
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = viewModel::dismiss, enabled = !signIn.busy) {
                    Text(stringResource(R.string.settings_soulseek_close))
                }
            },
            dismissButton = {
                TextButton(onClick = viewModel::signOut, enabled = !signIn.busy) {
                    Text(stringResource(R.string.settings_soulseek_sign_out))
                }
            },
        )
        return
    }

    var username by rememberSaveable { mutableStateOf(signIn.suggestedName) }
    // Not saveable: a password is not written to the saved instance state.
    var password by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = viewModel::dismiss,
        title = { Text(stringResource(R.string.settings_soulseek_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = username,
                    onValueChange = { username = it },
                    label = { Text(stringResource(R.string.settings_soulseek_username)) },
                    singleLine = true,
                )
                OutlinedTextField(
                    value = password,
                    onValueChange = { password = it },
                    label = { Text(stringResource(R.string.settings_soulseek_password)) },
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                )
                if (signIn.suggestedName.isNotEmpty()) {
                    Text(
                        stringResource(R.string.settings_soulseek_prefill_note),
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                Text(stringResource(R.string.settings_soulseek_note), style = MaterialTheme.typography.bodySmall)
                signIn.error?.let {
                    val message = if (it == "INVALIDPASS") {
                        stringResource(R.string.settings_soulseek_wrong_password)
                    } else {
                        it
                    }
                    Text(message, color = MaterialTheme.colorScheme.error)
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { viewModel.submit(username, password) }, enabled = !signIn.busy) {
                Text(
                    stringResource(
                        if (signIn.busy) R.string.settings_soulseek_signing_in else R.string.settings_soulseek_sign_in,
                    ),
                )
            }
        },
        dismissButton = {
            TextButton(onClick = viewModel::dismiss, enabled = !signIn.busy) {
                Text(stringResource(R.string.settings_soulseek_cancel))
            }
        },
    )
}
