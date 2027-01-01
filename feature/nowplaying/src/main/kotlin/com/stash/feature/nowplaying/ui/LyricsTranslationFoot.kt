package com.stash.feature.nowplaying.ui

import android.text.format.Formatter
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import com.stash.core.ui.components.PickOneSheet
import com.stash.core.ui.components.buttons.TextButton
import com.stash.core.ui.components.tvFocusRing
import com.stash.core.ui.components.tvFocusRingAround
import com.stash.core.ui.theme.SpaceGrotesk
import com.stash.data.lyrics.translate.LyricsTranslation
import com.stash.data.lyrics.translate.TranslationProblem
import com.stash.data.lyrics.translate.translationLanguageName
import com.stash.feature.nowplaying.R
import kotlinx.coroutines.delay
import java.text.Collator

/*
 * The translation in Now Playing's lyrics: the words under each line ([translationOf], [LyricsLook.translationStyle]),
 * drawn by the three renderers, and [LyricsTranslationFoot], the one line at the foot of the page that says how far it is.
 */

/** What the foot's taps do. */
internal class LyricsTranslationActions(
    val onDownload: (from: String, to: String) -> Unit,
    val onCancelDownload: (from: String, to: String) -> Unit,
    val onRetry: (LyricsTranslation.Failed) -> Unit,
    val onChooseLanguage: (from: String) -> Unit,
    /** The reader has seen what turning the switch on led to. */
    val onAnswered: () -> Unit,
)

/** The translated lines to draw, by the original; empty while there are none. */
internal fun translatedLines(translation: LyricsTranslation): Map<String, String> =
    (translation as? LyricsTranslation.Translated)?.lines.orEmpty()

/** The translation to show under a line, if it has one. */
internal fun Map<String, String>.translationOf(line: String): String? = if (isEmpty()) null else this[line.trim()]

/** A translation under its line: the same face, lighter and about two thirds of the size. */
internal fun LyricsLook.translationStyle(line: String): TextStyle = TextStyle(
    fontFamily = SpaceGrotesk,
    fontWeight = FontWeight.Medium,
    fontSize = fontSize * TRANSLATION_FIT,
    lineHeight = 1.3.em,
    // On the side its line is on, whichever way the translation itself is written.
    textAlign = if (readsRightToLeft(line)) TextAlign.Right else TextAlign.Left,
)

internal fun readsRightToLeft(line: String): Boolean = line.firstOrNull(Char::isLetter)?.let(::isRtlChar) == true

/**
 * How far the translation is, in one line at the foot of the lyrics, with what there is to do about it: get the language,
 * stop getting it, try again, or say which language it really is. Asks by itself only right after "Translate lyrics" was
 * turned on ([justAsked]); for a later song the line waits to be tapped.
 */
@Composable
internal fun LyricsTranslationFoot(
    translation: LyricsTranslation,
    justAsked: Boolean,
    /** The languages lyrics can be translated from. */
    sources: List<String>,
    actions: LyricsTranslationActions,
    ink: Color,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val locale = LocalConfiguration.current.locales[0]
    fun name(language: String) = translationLanguageName(language, locale)
    fun size(bytes: Long) = Formatter.formatShortFileSize(context, bytes)

    var asking by remember { mutableStateOf<LyricsTranslation.NeedsDownload?>(null) }
    var choosing by remember { mutableStateOf(false) }

    LaunchedEffect(justAsked, translation) {
        if (!justAsked) return@LaunchedEffect
        when (translation) {
            LyricsTranslation.None -> return@LaunchedEffect
            is LyricsTranslation.NeedsDownload -> asking = translation
            LyricsTranslation.UnknownLanguage -> choosing = true
            // Turned on for a song that needs none: say so for a moment, or the switch seems to do nothing.
            is LyricsTranslation.SameLanguage -> delay(SAME_LANGUAGE_MS)
            else -> Unit
        }
        actions.onAnswered()
    }

    asking?.let { needed ->
        AlertDialog(
            onDismissRequest = { asking = null },
            title = { Text(stringResource(R.string.np_translate_ask_title, name(needed.from))) },
            text = {
                Column {
                    Text(stringResource(R.string.np_translate_ask_body, name(needed.from), name(needed.to), size(needed.bytes)))
                    TextButton(
                        onClick = { asking = null; choosing = true },
                        contentPadding = androidx.compose.foundation.layout.PaddingValues(vertical = 8.dp),
                        modifier = Modifier.tvFocusRingAround(corner = 20.dp, above = 0.dp),
                    ) { Text(stringResource(R.string.np_translate_other_language)) }
                }
            },
            confirmButton = {
                TextButton(onClick = { asking = null; actions.onDownload(needed.from, needed.to) }) {
                    Text(stringResource(R.string.np_translate_download))
                }
            },
            dismissButton = { TextButton(onClick = { asking = null }) { Text(stringResource(R.string.np_translate_not_now)) } },
        )
    }
    if (choosing) {
        val choices = remember(sources, locale) { languageChoices(sources, locale) }
        PickOneSheet(
            title = stringResource(R.string.np_translate_choose_title),
            choices = choices,
            selected = (translation as? LyricsTranslation.Translated)?.from ?: (translation as? LyricsTranslation.NeedsDownload)?.from,
            onPick = actions.onChooseLanguage,
            onDismiss = { choosing = false },
        )
    }

    when (translation) {
        LyricsTranslation.None -> Unit
        is LyricsTranslation.SameLanguage ->
            if (justAsked) FootLine(stringResource(R.string.np_translate_same, name(translation.language)), ink, modifier)
        LyricsTranslation.UnknownLanguage ->
            FootLine(stringResource(R.string.np_translate_unknown), ink, modifier) { choosing = true }
        is LyricsTranslation.NoModel ->
            FootLine(stringResource(R.string.np_translate_no_model, name(translation.from), name(translation.to)), ink, modifier) { choosing = true }
        is LyricsTranslation.NeedsDownload ->
            FootButton(stringResource(R.string.np_translate_offer, name(translation.from), size(translation.bytes)), ink, modifier) { asking = translation }
        is LyricsTranslation.Downloading -> Row(modifier, verticalAlignment = Alignment.CenterVertically) {
            FootLine(
                stringResource(R.string.np_translate_getting, name(translation.from), size(translation.doneBytes), size(translation.totalBytes)),
                ink, announce = false,
            )
            FootLine(stringResource(R.string.np_translate_cancel), ink) { actions.onCancelDownload(translation.from, translation.to) }
        }
        is LyricsTranslation.Translated -> when {
            !translation.complete -> FootLine(stringResource(R.string.np_translate_working, name(translation.from)), ink, modifier)
            else -> FootLine(stringResource(R.string.np_translate_done, name(translation.from)), ink, modifier) { choosing = true }
        }
        is LyricsTranslation.Failed -> {
            val text = when (translation.problem) {
                TranslationProblem.DOWNLOAD -> stringResource(R.string.np_translate_failed_download, name(translation.from))
                TranslationProblem.NO_ROOM -> stringResource(R.string.np_translate_failed_room, name(translation.from))
                TranslationProblem.WEBVIEW -> stringResource(R.string.np_translate_failed_webview)
                TranslationProblem.ENGINE -> stringResource(R.string.np_translate_failed)
            }
            FootLine(text, ink, modifier) { actions.onRetry(translation) }
        }
    }
}

/** The languages by their names in [locale], in its order. */
private fun languageChoices(languages: List<String>, locale: java.util.Locale): List<Pair<String, String>> {
    val order = Collator.getInstance(locale)
    return languages.map { it to translationLanguageName(it, locale) }.sortedWith { a, b -> order.compare(a.second, b.second) }
}

/** The foot's quiet line, underlined where a tap does something (as the credit's links are). */
@Composable
private fun FootLine(text: String, ink: Color, modifier: Modifier = Modifier, announce: Boolean = true, onClick: (() -> Unit)? = null) {
    Text(
        text = text,
        style = MaterialTheme.typography.labelMedium,
        color = ink.copy(alpha = 0.7f),
        textDecoration = if (onClick != null) TextDecoration.Underline else null,
        modifier = modifier
            .then(if (onClick != null) Modifier.clickable(role = Role.Button, onClick = onClick) else Modifier)
            .padding(horizontal = LYRICS_SIDE_PAD_DP.dp, vertical = 12.dp)
            .then(if (announce) Modifier.semantics { liveRegion = LiveRegionMode.Polite } else Modifier),
    )
}

/** The foot's one offer. */
@Composable
private fun FootButton(text: String, ink: Color, modifier: Modifier = Modifier, onClick: () -> Unit) {
    Text(
        text = text,
        style = MaterialTheme.typography.labelLarge,
        color = ink,
        modifier = modifier
            .padding(horizontal = LYRICS_SIDE_PAD_DP.dp, vertical = 8.dp)
            .tvFocusRing(CircleShape, ink)
            .clip(CircleShape)
            .clickable(role = Role.Button, onClick = onClick)
            .background(ink.copy(alpha = 0.14f))
            .defaultMinSize(minHeight = 40.dp)
            .padding(horizontal = 16.dp, vertical = 10.dp),
    )
}

/** A translation's size against its line. */
private const val TRANSLATION_FIT = 0.64f

/** How far a translation stands back from its line. */
internal const val TRANSLATION_ALPHA = 0.8f

/** How long "already in English" stays after the switch is turned on. */
private const val SAME_LANGUAGE_MS = 5_000L
