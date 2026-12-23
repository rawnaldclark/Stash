package com.stash.feature.settings.tidal

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.MusicNote
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.stash.core.media.tidal.TidalAppSetup
import com.stash.feature.settings.R
import com.stash.feature.settings.account.AccountGround
import com.stash.feature.settings.account.CoverWall
import com.stash.feature.settings.account.FlowBar
import com.stash.feature.settings.account.LeadText
import com.stash.feature.settings.account.NoteText
import com.stash.feature.settings.account.QuietLink
import com.stash.feature.settings.account.TitleText
import com.stash.feature.settings.account.WhitePill

/**
 * Playing streams in the phone's own Tidal app, set up on one page (the picked mockup, 12-19): the listener's covers, two steps
 * that tick off by themselves, and one button that always does the next one. No Tidal sign-in: that stays in the Tidal app.
 */
@Composable
fun TidalAppScreen(onBack: () -> Unit, viewModel: TidalAppViewModel = hiltViewModel()) {
    val setup by viewModel.setup.collectAsStateWithLifecycle()
    val covers by viewModel.covers.collectAsStateWithLifecycle()
    val context = LocalContext.current
    var asked by rememberSaveable { mutableStateOf(false) }
    // Back from the store, or from Android's access screen.
    LifecycleResumeEffect(Unit) {
        viewModel.refresh()
        onPauseOrDispose { }
    }
    fun open(intent: Intent, flags: Int = Intent.FLAG_ACTIVITY_NEW_TASK) = runCatching { context.startActivity(intent.addFlags(flags)) }.isSuccess
    // Android's settings start afresh: left open, they come back at the page they were left on, so the second tap on Allow
    // control, which the note below asks for, showed App info and no switch.
    fun openSettings(intent: Intent) = open(intent, Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)

    AccountGround {
        Box(Modifier.fillMaxSize()) {
            CoverWall(covers, shift = 3)
            TidalAppContent(
                setup = setup,
                // Android 13+ greys the switch out for an app that didn't come from a store, until its App info allows it.
                showBlockedHelp = asked && !setup.access && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU,
                onBack = onBack,
                onGetTidal = {
                    open(Intent(Intent.ACTION_VIEW, Uri.parse("market://details?id=com.aspiro.tidal"))) ||
                        open(Intent(Intent.ACTION_VIEW, Uri.parse("https://tidal.com/download")))
                },
                onAllow = {
                    asked = true
                    openSettings(viewModel.accessScreen()) || openSettings(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
                },
                onAppInfo = { openSettings(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", context.packageName, null))) },
                onStart = {
                    viewModel.setEnabled(true)
                    onBack()
                },
                onStop = { viewModel.setEnabled(false) },
            )
        }
    }
}

@Composable
internal fun TidalAppContent(
    setup: TidalAppSetup,
    showBlockedHelp: Boolean,
    onBack: () -> Unit,
    onGetTidal: () -> Unit,
    onAllow: () -> Unit,
    onAppInfo: () -> Unit,
    onStart: () -> Unit,
    onStop: () -> Unit,
) {
    Column(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.systemBars)) {
        FlowBar(onBack)
        // The words sit at the bottom, over the wall's fade; on a short screen they scroll and the button stays.
        Column(
            Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState(), reverseScrolling = true).padding(horizontal = 24.dp),
            verticalArrangement = Arrangement.Bottom,
        ) {
            TitleText(stringResource(if (setup.ready) R.string.tidal_app_title_on else R.string.tidal_app_title))
            Spacer(Modifier.height(8.dp))
            LeadText(stringResource(if (setup.ready) R.string.tidal_app_lead_on else R.string.tidal_app_lead))
            Spacer(Modifier.height(16.dp))
            Step(
                icon = Icons.Rounded.MusicNote,
                title = stringResource(R.string.tidal_app_step_app),
                line = stringResource(if (setup.installed) R.string.tidal_app_step_app_found else R.string.tidal_app_step_app_missing),
                done = setup.installed,
                current = !setup.installed,
            )
            Step(
                icon = Icons.Rounded.PlayArrow,
                title = stringResource(R.string.tidal_app_step_control),
                line = stringResource(if (setup.access) R.string.tidal_app_step_control_done else R.string.tidal_app_step_control_line),
                done = setup.access,
                current = setup.installed && !setup.access,
            )
            if (showBlockedHelp) {
                NoteText(stringResource(R.string.tidal_app_blocked), Modifier.padding(top = 8.dp))
                QuietLink(stringResource(R.string.tidal_app_open_info), onAppInfo)
            }
        }
        Column(
            Modifier.fillMaxWidth().padding(start = 24.dp, end = 24.dp, top = 16.dp, bottom = 12.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            when {
                !setup.installed -> WhitePill(stringResource(R.string.tidal_app_get), onGetTidal)
                !setup.access -> WhitePill(stringResource(R.string.tidal_app_allow), onAllow)
                !setup.enabled -> WhitePill(stringResource(R.string.tidal_app_start), onStart)
                else -> {
                    WhitePill(stringResource(R.string.tidal_app_done), onBack)
                    QuietLink(stringResource(R.string.tidal_app_stop), onStop)
                }
            }
        }
    }
}

@Composable
private fun Step(icon: ImageVector, title: String, line: String, done: Boolean, current: Boolean) {
    val ground by animateColorAsState(if (done) Color.White else Color.Transparent, label = "step")
    val state = stringResource(if (done) R.string.tidal_app_cd_done else R.string.tidal_app_cd_todo)
    Row(
        Modifier
            .fillMaxWidth()
            .padding(vertical = 10.dp)
            .alpha(if (done || current) 1f else 0.5f)
            .semantics(mergeDescendants = true) { stateDescription = state },
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Box(
            Modifier
                .size(38.dp)
                .background(ground, CircleShape)
                .border(1.5.dp, if (done || current) Color.White else Color.White.copy(alpha = 0.3f), CircleShape),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                if (done) Icons.Rounded.Check else icon,
                contentDescription = null,
                tint = if (done) Color.Black else Color.White,
                modifier = Modifier.size(20.dp),
            )
        }
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onBackground)
            Text(line, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}
