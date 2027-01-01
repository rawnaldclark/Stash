package com.stash.feature.library.madeforyou

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.stringArrayResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.stash.feature.library.R
import com.stash.feature.library.record.Cta
import com.stash.feature.library.record.Ink
import com.stash.feature.library.record.Kick
import com.stash.feature.library.record.Paper
import com.stash.feature.library.record.Soft
import com.stash.feature.library.record.TextLink
import com.stash.feature.library.record.paper
import com.stash.feature.library.record.question
import com.stash.core.ui.components.tvFocusRing
import com.stash.core.ui.components.tvReadsOn

private const val KOFI = "https://ko-fi.com/rawnald"

// ── Not a supporter yet, or the week's free ones are used ───────────────────────────────────────

@Composable
internal fun OfferPane(state: MadeForYouUiState, vm: BotActions, words: Dp, scroll: ScrollState) {
    val uri = LocalUriHandler.current
    val claim = state.claim
    Column(Modifier.fillMaxSize().verticalScroll(scroll).padding(horizontal = 20.dp)) {
        Spacer(Modifier.height(words))
        val body = MaterialTheme.typography.bodyLarge.copy(lineHeight = 25.sp)
        if (state.offer == OfferWhy.Gate) {
            Kick(stringResource(R.string.madeforyou_offer_kick_supporters))
            Text(stringResource(R.string.madeforyou_offer_title), style = question(), color = Paper, modifier = Modifier.padding(top = 4.dp).semantics { heading() })
            Text(
                stringResource(R.string.madeforyou_offer_body),
                style = body, color = paper(0.9f), modifier = Modifier.padding(top = 16.dp),
            )
            Text(stringResource(R.string.madeforyou_offer_note), style = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.SemiBold), color = Paper, modifier = Modifier.padding(top = 14.dp))
        } else {
            val of = state.allowance?.of?.takeIf { it > 0 } ?: 3
            val word = stringArrayResource(R.array.madeforyou_limit_numbers).getOrNull(of - 1) ?: of.toString()
            // "Used", not "made": many changes can use up the week before the last playlist.
            Kick(stringResource(R.string.madeforyou_limit_kick, of, of))
            Text(stringResource(R.string.madeforyou_limit_title, word), style = question(), color = Paper, modifier = Modifier.padding(top = 4.dp).semantics { heading() })
            Text(
                stringResource(R.string.madeforyou_limit_body, word.replaceFirstChar(Char::uppercase), BotSession.resetDay(state.allowance, LocalResources.current)),
                style = body, color = paper(0.9f), modifier = Modifier.padding(top = 16.dp),
            )
            Box(Modifier.padding(top = 26.dp, bottom = 22.dp).fillMaxWidth().height(1.dp).background(paper(0.14f)))
            Kick(stringResource(R.string.madeforyou_supporting_kick))
            Text(stringResource(R.string.madeforyou_supporting_title), style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Bold, fontSize = 21.sp, lineHeight = 27.sp), color = Paper, modifier = Modifier.padding(top = 10.dp))
            Text(stringResource(R.string.madeforyou_supporting_body), style = MaterialTheme.typography.bodyMedium.copy(fontSize = 15.sp, lineHeight = 23.sp), color = paper(0.8f), modifier = Modifier.padding(top = 8.dp))
        }
        Spacer(Modifier.height(28.dp))
        if (claim == null) {
            Cta(stringResource(R.string.madeforyou_support_cta)) { runCatching { uri.openUri(KOFI) } }
            TextLink(stringResource(R.string.madeforyou_already_support), onClick = vm::openClaim)
        } else {
            Field(
                value = claim.email, onChange = vm::setEmail, hint = stringResource(R.string.madeforyou_claim_email_hint),
                keyboard = KeyboardOptions(keyboardType = KeyboardType.Email, imeAction = ImeAction.Done), onDone = vm::sendCode,
            )
            if (claim.sent) {
                Spacer(Modifier.height(10.dp))
                Field(
                    value = claim.code, onChange = vm::setCode, hint = stringResource(R.string.madeforyou_claim_code_hint),
                    keyboard = KeyboardOptions(keyboardType = KeyboardType.NumberPassword, imeAction = ImeAction.Done), onDone = vm::verifyCode,
                )
            }
            claim.note?.takeIf { it.isNotBlank() }?.let { Text(it, style = MaterialTheme.typography.bodyMedium, color = paper(0.9f), modifier = Modifier.padding(top = 12.dp)) }
            Spacer(Modifier.height(18.dp))
            if (claim.sent) Cta(stringResource(R.string.madeforyou_claim_unlock), busy = claim.busy, enabled = claim.code.length == 6, onClick = vm::verifyCode)
            else Cta(stringResource(R.string.madeforyou_claim_send_code), busy = claim.busy, enabled = claim.email.isNotBlank(), onClick = vm::sendCode)
            if (claim.sent) TextLink(stringResource(R.string.madeforyou_claim_resend), onClick = vm::sendCode)
        }
        Spacer(Modifier.navigationBarsPadding().height(24.dp))
    }
}

// ── Off until it is turned on ───────────────────────────────────────────────────────────────────

/**
 * The question Stash Bot opens with while it is off, with everything a request holds ([ListeningSummary], PlaylistRequest):
 * a new kind of thing sent needs a line here. How long Anthropic keeps a request is from its privacy center (December 2026).
 */
@Composable
internal fun TurnOnStashBot(busy: Boolean, words: Dp, scroll: ScrollState, onTurnOn: () -> Unit, onNotNow: () -> Unit) {
    Column(Modifier.fillMaxSize().tvReadsOn(scroll).padding(horizontal = 20.dp)) {
        Column(Modifier.weight(1f).fadeEdges(top = 0.dp, bottom = 26.dp).verticalScroll(scroll)) {
            Spacer(Modifier.height(words))
            Kick(stringResource(R.string.madeforyou_turn_on_kick))
            Text(stringResource(R.string.madeforyou_turn_on_title), style = question(), color = Paper, modifier = Modifier.padding(top = 4.dp).semantics { heading() })
            Text(
                stringResource(R.string.madeforyou_turn_on_body),
                style = MaterialTheme.typography.bodyLarge.copy(fontSize = 15.sp, lineHeight = 21.sp, letterSpacing = 0.sp), color = paper(0.9f), modifier = Modifier.padding(top = 8.dp),
            )
            Spacer(Modifier.height(6.dp))
            Sent(stringResource(R.string.madeforyou_sent_1), yes = true)
            Sent(stringResource(R.string.madeforyou_sent_2), yes = true)
            Sent(stringResource(R.string.madeforyou_sent_3), yes = true)
            Sent(stringResource(R.string.madeforyou_sent_4), yes = true)
            Box(Modifier.padding(vertical = 6.dp).fillMaxWidth().height(1.dp).background(paper(0.14f)))
            Sent(stringResource(R.string.madeforyou_sent_never), yes = false)
            Text(
                stringResource(R.string.madeforyou_turn_on_privacy),
                style = MaterialTheme.typography.bodySmall.copy(lineHeight = 18.sp), color = Soft, modifier = Modifier.padding(top = 8.dp, bottom = 26.dp),
            )
        }
        Cta(stringResource(R.string.madeforyou_turn_on_cta), busy = busy, onClick = onTurnOn)
        TextLink(stringResource(R.string.madeforyou_not_now), onClick = onNotNow)
        Spacer(Modifier.navigationBarsPadding().height(12.dp))
    }
}

@Composable
private fun Sent(text: String, yes: Boolean) {
    Row(Modifier.padding(vertical = 5.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(26.dp).clip(CircleShape).background(if (yes) Paper else paper(0.14f)), contentAlignment = Alignment.Center) {
            Icon(if (yes) Icons.Filled.Check else Icons.Filled.Close, contentDescription = stringResource(if (yes) R.string.madeforyou_cd_sent else R.string.madeforyou_cd_never_sent), tint = if (yes) Ink else Paper, modifier = Modifier.size(15.dp))
        }
        Text(text, style = MaterialTheme.typography.bodyLarge.copy(fontSize = 15.sp, lineHeight = 20.sp, letterSpacing = 0.sp), color = Paper, modifier = Modifier.padding(start = 14.dp))
    }
}

@Composable
private fun Field(value: String, onChange: (String) -> Unit, hint: String, keyboard: KeyboardOptions, onDone: () -> Unit) {
    val style: TextStyle = MaterialTheme.typography.bodyLarge
    BasicTextField(
        value = value, onValueChange = onChange, singleLine = true, textStyle = style.copy(color = Paper), cursorBrush = SolidColor(Paper),
        keyboardOptions = keyboard, keyboardActions = KeyboardActions(onDone = { onDone() }),
        modifier = Modifier.fillMaxWidth().tvFocusRing(RoundedCornerShape(18.dp)).clip(RoundedCornerShape(18.dp)).background(paper(0.12f)).padding(horizontal = 18.dp, vertical = 18.dp).semantics { contentDescription = hint },
        decorationBox = { inner ->
            Box {
                if (value.isEmpty()) Text(hint, style = style, color = paper(0.6f))
                inner()
            }
        },
    )
}
