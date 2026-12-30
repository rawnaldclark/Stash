package com.stash.feature.nowplaying.ui

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.provider.Settings
import android.util.Log
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.offset
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material3.Icon
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.withStyle
import com.stash.core.media.output.BluetoothRate
import com.stash.core.media.output.SignalPathExplainer
import com.stash.core.ui.components.buttons.TextButton
import com.stash.feature.nowplaying.R
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import com.stash.core.ui.components.StashModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.stash.core.data.db.dao.CloudDao
import com.stash.core.model.CloudRef
import com.stash.core.model.Track
import com.stash.core.media.output.HiResOutputController
import com.stash.core.media.output.SignalQuality
import com.stash.core.media.output.SignalVerdict
import com.stash.core.media.output.withService
import com.stash.core.ui.theme.StashTheme
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.StateFlow

/** Exposes the live signal path to Now Playing. */
@HiltViewModel
class SignalPathViewModel @Inject constructor(
    controller: HiResOutputController,
    private val cloud: CloudDao,
) : ViewModel() {
    val verdict: StateFlow<SignalVerdict?> = controller.signalPath

    /**
     * Where [track] lives when it is a cloud song, for the head of the Source line: "Google Drive ·
     * a@gmail.com". Null for any other song (a download linked to the copy Stash saved in Drive
     * included: that one plays its own file, and has no cloud address).
     *
     * The playing track is rebuilt from the media session and holds the address only while it
     * streams; a downloaded cloud song plays its file, so its row is read instead.
     */
    suspend fun cloudSource(track: Track): String? = try {
        val uri = track.cloudUri ?: track.id.takeIf { it > 0 }?.let { cloud.getTrack(it)?.cloudUri }
        CloudRef.parse(uri)?.let { ref ->
            val account = cloud.getAccount(ref.accountId)
            listOfNotNull(ref.provider.displayName, account?.email?.takeIf { it.isNotBlank() } ?: account?.displayName).joinToString(" · ")
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        // Only a label: a database hiccup mustn't take the sheet down with it.
        Log.w("SignalPath", "cloud source not read: ${e.javaClass.simpleName}")
        null
    }
}

object SignalPathBadge {
    /**
     * Short badge for the quality line: "Bit-perfect", "Hi-Res", or null when there's nothing to boast.
     *
     * Resampling is told only inside this sheet (headline "Resampled to 48 kHz by Android", and the
     * Android row), never on the quality line.
     */
    fun SignalVerdict.badge(resources: android.content.res.Resources): String? = when (quality) {
        SignalQuality.BIT_PERFECT -> resources.getString(R.string.signal_badge_bit_perfect)
        SignalQuality.RESAMPLED -> null
        SignalQuality.LOSSLESS -> if (headline.startsWith("Hi-Res")) resources.getString(R.string.signal_badge_hires) else null
        SignalQuality.ENHANCED, SignalQuality.LOSSY -> null
    }
}

private fun SignalQuality.color(): Color = when (this) {
    SignalQuality.BIT_PERFECT -> Color(0xFF6EE7B7)
    SignalQuality.LOSSLESS -> Color(0xFF93C5FD)
    SignalQuality.ENHANCED -> Color(0xFFC4B5FD)
    SignalQuality.RESAMPLED -> Color(0xFFFCD34D)
    SignalQuality.LOSSY -> Color(0xFF9CA3AF)
}

/**
 * "What happens to this song on the way to your ears": source → Stash →
 * output → Android → device, each stage marked when it costs fidelity. The
 * honest answer the hi-fi players give (Roon calls it the signal path), so a
 * listener can see whether their 24/96 FLAC is reaching the DAC as 24/96 —
 * and what to change when it isn't.
 *
 * @param service the streaming service the song is coming from ("Qobuz",
 *   "Tidal") or the cloud account it lives in ("Google Drive · a@gmail.com"),
 *   named at the head of the Source line; null for a downloaded or local file,
 *   whose source isn't stored.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SignalPathSheet(
    onDismiss: () -> Unit,
    onOpenSettings: (() -> Unit)?,
    service: String? = null,
    viewModel: SignalPathViewModel = hiltViewModel(),
    /** Opens Android's Developer options, where Bluetooth's sample rate is set; null offers no link. */
    onOpenDeveloperOptions: (() -> Unit)? = null,
) {
    val verdict by viewModel.verdict.collectAsStateWithLifecycle()
    // Read again on every return to the app: the listener may have just turned Developer options on.
    val context = androidx.compose.ui.platform.LocalContext.current
    var developerOptionsOn by remember { mutableStateOf(developerOptionsEnabled(context)) }
    androidx.lifecycle.compose.LifecycleResumeEffect(context) {
        developerOptionsOn = developerOptionsEnabled(context)
        onPauseOrDispose { }
    }
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    StashModalBottomSheet(
        tvScrolls = true,
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = StashTheme.extendedColors.elevatedSurface,
        // Its bars follow the sheet, not Material's grey content colour: no white strip in dark.
        properties = com.stash.core.ui.components.sheetBarsFollow(StashTheme.extendedColors.elevatedSurface),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 24.dp)
                .padding(bottom = 36.dp),
        ) {
            Text(
                text = stringResource(R.string.signal_path_title),
                style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
                modifier = Modifier.align(Alignment.CenterHorizontally),
            )
            Spacer(modifier = Modifier.height(16.dp))
            val v = verdict?.withService(service)
            if (v == null) {
                Text(
                    text = stringResource(R.string.signal_path_empty),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                return@Column
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(10.dp).background(v.quality.color(), CircleShape))
                Spacer(Modifier.width(10.dp))
                Text(
                    text = v.headline,
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface,
                )
            }
            Spacer(modifier = Modifier.height(16.dp))
            val unalteredDesc = stringResource(R.string.signal_state_unaltered)
            val altersDesc = stringResource(R.string.signal_state_alters)
            v.stages.forEach { stage ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 6.dp)
                        .semantics { stateDescription = if (stage.ok) unalteredDesc else altersDesc },
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Box(
                        Modifier
                            .padding(top = 6.dp)
                            .size(8.dp)
                            .background(
                                if (stage.ok) MaterialTheme.colorScheme.primary
                                else SignalQuality.RESAMPLED.color(),
                                CircleShape,
                            ),
                    )
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = stage.title,
                            style = MaterialTheme.typography.labelMedium,
                            color = StashTheme.extendedColors.textTertiary,
                        )
                        Text(
                            text = stage.detail,
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                        v.bluetooth?.let { bt ->
                            when (stage.title) {
                                SignalPathExplainer.ANDROID_TITLE ->
                                    BluetoothRateLines(bt, developerOptionsOn, onOpenDeveloperOptions)
                                SignalPathExplainer.BLUETOOTH_TITLE ->
                                    HintText(AnnotatedString(stringResource(R.string.signal_bt_never_bit_perfect)))
                            }
                        }
                    }
                }
            }
            if (onOpenSettings != null && v.quality == SignalQuality.RESAMPLED) {
                Spacer(modifier = Modifier.height(8.dp))
                TextButton(onClick = onOpenSettings, modifier = Modifier.align(Alignment.End)) {
                    Text(stringResource(R.string.signal_hires_output_settings))
                }
            }
        }
    }
}

/**
 * The line under the Android step on Bluetooth ([SignalVerdict.bluetooth]). Converted: the two rates, then, when
 * Developer options offer the song's rate, the setting that skips the step and a link to them (or, while they are
 * off, how to turn them on). At the song's own rate: that Android leaves it alone. Nothing here promises bit-perfect:
 * the Bluetooth step below says it never is.
 */
@Composable
private fun BluetoothRateLines(bt: BluetoothRate, developerOptionsOn: Boolean, onOpenDeveloperOptions: (() -> Unit)?) {
    val link = SignalPathExplainer.khz(bt.linkHz)
    val songRate = SignalPathExplainer.khz(bt.songHz)
    if (!bt.converted) {
        HintText(withBoldArgs(stringResource(R.string.signal_bt_matched), listOf(link)))
        return
    }
    val settable = bt.settableHz?.let(SignalPathExplainer::khz)
    val converted = withBoldArgs(stringResource(R.string.signal_bt_converted), listOf(link, songRate))
    HintText(
        if (settable == null) {
            converted
        } else {
            converted + AnnotatedString(" ") + withBoldArgs(stringResource(R.string.signal_bt_set_rate), listOf(settable))
        },
    )
    if (settable == null) return
    if (developerOptionsOn && onOpenDeveloperOptions != null) {
        TextButton(
            onClick = onOpenDeveloperOptions,
            contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 10.dp),
            modifier = Modifier.offset(x = (-10).dp),
        ) {
            Text(
                text = stringResource(R.string.signal_bt_open_developer_options),
                style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold),
            )
            Spacer(Modifier.width(6.dp))
            Icon(
                imageVector = Icons.AutoMirrored.Filled.OpenInNew,
                contentDescription = null,
                modifier = Modifier.size(16.dp),
            )
        }
    } else if (!developerOptionsOn) {
        HintText(AnnotatedString(stringResource(R.string.signal_bt_turn_on_developer_options)))
    }
}

/** A quiet line under a stage's detail; [text]'s bold parts read in the sheet's own ink. */
@Composable
private fun HintText(text: AnnotatedString) {
    Text(
        text = text,
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(top = 6.dp),
    )
}

/**
 * [template] (a string resource with `%1$s`-style placeholders, as stringResource gives it unformatted) with each
 * placeholder replaced by its argument from [args], set in medium weight: "Your Bluetooth runs at **48 kHz**".
 */
@Composable
private fun withBoldArgs(template: String, args: List<String>): AnnotatedString {
    val bold = SpanStyle(fontWeight = FontWeight.Medium, color = MaterialTheme.colorScheme.onSurface)
    return buildAnnotatedString {
        var at = 0
        while (true) {
            val next = args.indices
                .map { i -> i to template.indexOf(placeholder(i), at) }
                .filter { (_, pos) -> pos >= 0 }
                .minByOrNull { (_, pos) -> pos }
                ?: break
            val (i, pos) = next
            append(template.substring(at, pos))
            withStyle(bold) { append(args[i]) }
            at = pos + placeholder(i).length
        }
        append(template.substring(at))
    }
}

/** The `%1$s` of argument [index] (0-based). */
private fun placeholder(index: Int): String = "%" + (index + 1) + "\$s"

/** Developer options are on: Android's own switch, the same one Settings shows. */
internal fun developerOptionsEnabled(context: Context): Boolean =
    Settings.Global.getInt(context.contentResolver, Settings.Global.DEVELOPMENT_SETTINGS_ENABLED, 0) != 0

/** Opens Android's Developer options, where Bluetooth audio's sample rate is set. */
internal fun openDeveloperOptions(context: Context) {
    val intent = Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS)
    if (context !is android.app.Activity) intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    try {
        context.startActivity(intent)
    } catch (e: ActivityNotFoundException) {
        Log.w("SignalPath", "no Developer options screen: ${e.message}")
    } catch (e: SecurityException) {
        Log.w("SignalPath", "Developer options refused: ${e.message}")
    }
}
