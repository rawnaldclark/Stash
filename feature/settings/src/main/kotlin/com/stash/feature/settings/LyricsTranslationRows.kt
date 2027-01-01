package com.stash.feature.settings

import android.text.format.Formatter
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.stash.core.data.prefs.LyricsPreference
import com.stash.core.ui.components.PickOneSheet
import com.stash.core.ui.components.buttons.TextButton
import com.stash.data.lyrics.translate.LyricsTranslator
import com.stash.data.lyrics.translate.translationLanguageName
import com.stash.feature.settings.components.SettingsKey
import com.stash.feature.settings.components.SettingsRowPadH
import com.stash.feature.settings.components.SettingsRowPadV
import com.stash.feature.settings.components.SettingsToggleRow
import com.stash.feature.settings.components.SettingsValueRow
import com.stash.feature.settings.components.settingsTarget
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import java.text.Collator
import java.util.Locale
import javax.inject.Inject

/** Settings › Playback › Lyrics' translation rows. */
internal data class LyricsTranslationSettings(
    /** False on phones that can't translate: there are no rows then. */
    val available: Boolean = false,
    val on: Boolean = false,
    /** The language picked, or null to follow the phone's. */
    val into: String? = null,
    /** The phone's own, as the translator names it. */
    val phoneLanguage: String = "en",
    val targets: List<String> = emptyList(),
    /** What is downloaded, as "es-en", with its size. */
    val downloaded: Map<String, Long> = emptyMap(),
)

@HiltViewModel
class LyricsTranslationSettingsViewModel @Inject constructor(
    private val translator: LyricsTranslator,
    private val preference: LyricsPreference,
) : ViewModel() {
    internal val state: StateFlow<LyricsTranslationSettings> = combine(
        translator.available,
        preference.translateLyrics,
        preference.translateInto,
        flow { emit(translator.targetFor(Locale.getDefault()) to translator.targets()) },
        translator.stored,
    ) { available, on, into, (phone, targets), downloaded ->
        LyricsTranslationSettings(available, on, into, phone, targets, downloaded)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), LyricsTranslationSettings())

    fun turn(on: Boolean) {
        viewModelScope.launch { preference.setTranslateLyrics(on) }
    }

    fun setInto(language: String?) {
        viewModelScope.launch { preference.setTranslateInto(language) }
    }

    fun remove(pair: String) {
        viewModelScope.launch { translator.delete(pair) }
    }
}

/** The rows for the Lyrics card: the switch, the language, and each downloaded translator with its size. */
internal fun lyricsTranslationRows(
    state: LyricsTranslationSettings,
    onTurn: (Boolean) -> Unit,
    onPickLanguage: () -> Unit,
    onRemove: (String) -> Unit,
): List<@Composable () -> Unit> = buildList {
    if (!state.available) return@buildList
    add {
        SettingsToggleRow(
            title = stringResource(R.string.settings_lyrics_translate_title),
            modifier = Modifier.settingsTarget(SettingsKey.LYRICS_TRANSLATE),
            subtitle = stringResource(R.string.settings_lyrics_translate_desc),
            checked = state.on,
            onCheckedChange = onTurn,
        )
    }
    // Only once it is in use: most people never open these two.
    if (state.on) {
        add {
            val locale = LocalConfiguration.current.locales[0]
            SettingsValueRow(
                title = stringResource(R.string.settings_lyrics_translate_into),
                value = translationLanguageName(state.into ?: state.phoneLanguage, locale),
                onClick = onPickLanguage,
            )
        }
    }
    state.downloaded.entries.sortedBy { it.key }.forEach { (pair, bytes) ->
        add { DownloadedTranslatorRow(pair, bytes, onRemove = { onRemove(pair) }) }
    }
}

@Composable
private fun DownloadedTranslatorRow(pair: String, bytes: Long, onRemove: () -> Unit) {
    val locale = LocalConfiguration.current.locales[0]
    val (from, to) = pair.split('-', limit = 2).map { translationLanguageName(it, locale) }
    Row(
        modifier = Modifier.fillMaxWidth().padding(start = SettingsRowPadH),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f).padding(vertical = SettingsRowPadV)) {
            Text(
                text = stringResource(R.string.settings_lyrics_translate_pair, from, to),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Text(
                text = stringResource(R.string.settings_lyrics_translate_pair_size, Formatter.formatShortFileSize(LocalContext.current, bytes)),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        TextButton(onClick = onRemove) { Text(stringResource(R.string.settings_lyrics_translate_remove)) }
    }
}

/** "Translate into": the phone's language first, then every language there is, by name. */
@Composable
internal fun LyricsTranslationLanguageSheet(state: LyricsTranslationSettings, onPick: (String?) -> Unit, onDismiss: () -> Unit) {
    val locale = LocalConfiguration.current.locales[0]
    val phone = stringResource(R.string.settings_lyrics_translate_phone, translationLanguageName(state.phoneLanguage, locale))
    val order = Collator.getInstance(locale)
    val choices = listOf(FOLLOW_PHONE to phone) +
        state.targets.map { it to translationLanguageName(it, locale) }.sortedWith { a, b -> order.compare(a.second, b.second) }
    PickOneSheet(
        title = stringResource(R.string.settings_lyrics_translate_into),
        choices = choices,
        selected = state.into ?: FOLLOW_PHONE,
        onPick = { onPick(it.takeIf { picked -> picked != FOLLOW_PHONE }) },
        onDismiss = onDismiss,
    )
}

private const val FOLLOW_PHONE = ""
