package com.stash.feature.settings.account

import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import android.os.PersistableBundle
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.SaveAlt
import androidx.compose.material.icons.outlined.Visibility
import androidx.compose.material.icons.outlined.VisibilityOff
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.autofill.ContentType
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.contentType
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.stash.core.data.weblink.account.AccountCrypto
import com.stash.core.data.weblink.account.AccountProblem
import com.stash.core.data.weblink.account.AccountRules
import com.stash.core.data.weblink.account.AccountState
import com.stash.core.data.weblink.mirror.FirstMergeChoice
import com.stash.core.data.weblink.mirror.LikesQuestion
import com.stash.core.ui.components.buttons.IconButton
import com.stash.core.ui.components.buttons.TextButton
import com.stash.feature.settings.R
import java.text.NumberFormat

/**
 * The account flow, full screen (design D15; mockups `Main.dc.html` and `SignIn.dc.html`): welcome, the four sign-up steps,
 * "You're in"; sign in, opening, the likes question, welcome back; and the "new password" and "new recovery code" screens
 * the account page opens. One white pill per screen; every other way out is quiet.
 *
 * Reached from Your Stash ([com.stash.feature.settings.weblink.YourStashScreen]) through the app's `AccountRoute`, which
 * exists only while the accounts build flag is on.
 *
 * @param onClose leave the flow (Back from its first screen, "Not now", a finished action).
 * @param onSeeYourStash "See Your Stash": leave the flow for the account page.
 */
@Composable
fun AccountFlowScreen(
    onClose: () -> Unit,
    onSeeYourStash: () -> Unit,
    viewModel: AccountFlowViewModel = hiltViewModel(),
) {
    if (!viewModel.enabled) {
        LaunchedEffect(Unit) { onClose() }
        return
    }
    val covers by viewModel.covers.collectAsStateWithLifecycle()
    val state by viewModel.state.collectAsStateWithLifecycle()
    val mirror by viewModel.mirror.collectAsStateWithLifecycle()
    val context = LocalContext.current
    var confirmLeaveLink by rememberSaveable { mutableStateOf(false) }

    val finished = viewModel.finished
    LaunchedEffect(finished) {
        when (finished) {
            null -> Unit
            AccountFlowViewModel.Finished.SEE_YOUR_STASH -> onSeeYourStash()
            AccountFlowViewModel.Finished.PASSWORD_CHANGED -> {
                Toast.makeText(context, R.string.account_password_changed, Toast.LENGTH_LONG).show()
                onClose()
            }
            AccountFlowViewModel.Finished.SIGNED_OUT_EVERYWHERE -> {
                Toast.makeText(context, R.string.account_everywhere_done, Toast.LENGTH_LONG).show()
                onClose()
            }
            AccountFlowViewModel.Finished.CLOSE -> onClose()
        }
    }

    // The screen lock, when the flow's action needs a fresh pass (a new password from the page, sign out everywhere): on
    // arrival without one, and again at the button if it went stale. Refused, or impossible to show: the flow closes.
    val lockAsk = viewModel.lockAsk
    val lockTitle = stringResource(R.string.account_lock_title)
    val lockSubtitle = stringResource(if (viewModel.lockForEverywhere) R.string.account_lock_subtitle_everywhere else R.string.account_lock_subtitle_password)
    LaunchedEffect(lockAsk) {
        if (lockAsk != null) confirmScreenLock(context, lockTitle, lockSubtitle, onPassed = viewModel::lockPassed, onRefused = viewModel::lockRefused)
    }

    val screen = viewModel.screen
    val back: (() -> Unit)? = when (screen) {
        AccountScreen.WELCOME -> viewModel::close
        AccountScreen.NAME -> ({ viewModel.go(AccountScreen.WELCOME) })
        AccountScreen.PASSWORD -> ({ viewModel.go(AccountScreen.NAME) })
        AccountScreen.SHARE -> if (state is AccountState.SignedIn) viewModel::close else ({ viewModel.go(AccountScreen.PASSWORD) })
        // The account exists once its code is on screen: there is no going back to its name, password or choice from
        // here, only out. The code step then waits on Your Stash ("Finish setting up").
        AccountScreen.CODE -> viewModel::close
        AccountScreen.SIGN_IN -> ({ viewModel.go(AccountScreen.WELCOME) })
        AccountScreen.NEW_CODE -> if (viewModel.afterEverywhere) viewModel::leaveAfterEverywhere else viewModel::close
        // After the recovery code a new password is owed: Back leaves the flow, and Your Stash asks again.
        AccountScreen.NEW_PASSWORD -> viewModel::close
        AccountScreen.LIKES -> viewModel::close
        // "Opening" can always be left: the sign-in stops waiting, whatever Argon2id is doing.
        AccountScreen.OPENING -> viewModel::cancelOpening
        AccountScreen.DONE, AccountScreen.WELCOME_BACK -> viewModel::seeYourStash
    }
    BackHandler(enabled = true) { if (!viewModel.busy || screen == AccountScreen.OPENING) back?.invoke() }

    AccountGround {
        AnimatedContent(
            targetState = screen,
            transitionSpec = { fadeIn(tween(ACCOUNT_STEP_MS)) togetherWith fadeOut(tween(ACCOUNT_STEP_MS)) },
            label = "account screen",
        ) { shown ->
            Box(Modifier.fillMaxSize()) {
                // A recovery code, a password or a sign-in on screen: no screenshots, recordings or recent-apps thumbnail.
                if (shown in SECRET_SCREENS) SecureWindow()
                when (shown) {
                    AccountScreen.WELCOME -> CoverWall(covers)
                    AccountScreen.SIGN_IN -> CoverWall(covers, low = true, shift = 11)
                    AccountScreen.DONE, AccountScreen.WELCOME_BACK, AccountScreen.OPENING -> CoverGlow(covers, strength = 0.6f)
                    AccountScreen.PASSWORD, AccountScreen.NEW_PASSWORD -> CoverGlow(covers, shift = 2)
                    AccountScreen.SHARE, AccountScreen.LIKES -> CoverGlow(covers, strength = 0.55f, shift = 4)
                    AccountScreen.CODE, AccountScreen.NEW_CODE -> CoverGlow(covers, strength = 0.5f)
                    AccountScreen.NAME -> CoverGlow(covers)
                }
                Column(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.systemBars).imePadding()) {
                    when (shown) {
                        AccountScreen.WELCOME -> Welcome(viewModel)
                        AccountScreen.NAME -> NameStep(viewModel, covers, back)
                        AccountScreen.PASSWORD -> PasswordStep(viewModel, covers, back)
                        AccountScreen.SHARE -> ShareStep(viewModel, covers, back)
                        AccountScreen.CODE -> CodeStep(viewModel, covers, back, step = 4)
                        AccountScreen.DONE -> Done(
                            covers,
                            title = stringResource(R.string.account_done_title, viewModel.shownName),
                            lead = stringResource(R.string.account_done_lead),
                            note = stringResource(R.string.account_expiry_note),
                            onSee = viewModel::seeYourStash,
                        )
                        AccountScreen.SIGN_IN -> SignIn(
                            viewModel, back,
                            onSignIn = { if ((state as? AccountState.SignedOut)?.linked == true) confirmLeaveLink = true else viewModel.signIn() },
                        )
                        AccountScreen.OPENING -> Opening(covers, onCancel = viewModel::cancelOpening)
                        AccountScreen.LIKES -> LikesQuestionStep(viewModel, covers, mirror.question)
                        AccountScreen.WELCOME_BACK -> Done(
                            covers,
                            title = stringResource(R.string.account_welcome_back_title, viewModel.shownName),
                            lead = stringResource(R.string.account_welcome_back_lead),
                            note = null,
                            onSee = viewModel::seeYourStash,
                        )
                        AccountScreen.NEW_PASSWORD -> NewPassword(viewModel, covers, back)
                        AccountScreen.NEW_CODE -> CodeStep(viewModel, covers, back, step = null)
                    }
                }
            }
        }
    }

    if (confirmLeaveLink) {
        AlertDialog(
            onDismissRequest = { confirmLeaveLink = false },
            containerColor = MaterialTheme.colorScheme.surface,
            shape = MaterialTheme.shapes.large,
            title = { Text(stringResource(R.string.account_sign_in_leaves_link_title), style = MaterialTheme.typography.titleLarge) },
            text = { Text(stringResource(R.string.account_sign_in_leaves_link_body), style = MaterialTheme.typography.bodyMedium) },
            confirmButton = {
                TextButton(onClick = { confirmLeaveLink = false; viewModel.signIn() }) { Text(stringResource(R.string.account_sign_in_action)) }
            },
            dismissButton = { TextButton(onClick = { confirmLeaveLink = false }) { Text(stringResource(R.string.settings_cancel)) } },
        )
    }
}

/**
 * The flow's screens that show a recovery code (the sign-up's, a new one) or take a password (the sign-up's, a new one) or a
 * sign-in: their window is kept secure ([SecureWindow]) while they are composed.
 */
internal val SECRET_SCREENS = setOf(AccountScreen.PASSWORD, AccountScreen.NEW_PASSWORD, AccountScreen.SIGN_IN, AccountScreen.CODE, AccountScreen.NEW_CODE)

/** What an [AccountProblem] says, in the listener's language. [byCode]: a refused sign-in was with the recovery code. */
@Composable
internal fun problemText(problem: AccountProblem, byCode: Boolean = false, passwordOnly: Boolean = false): String = when (problem) {
    AccountProblem.Offline -> stringResource(R.string.account_problem_offline)
    AccountProblem.Denied -> stringResource(
        when {
            passwordOnly -> R.string.account_problem_denied_password
            byCode -> R.string.account_problem_denied_code
            else -> R.string.account_problem_denied
        },
    )
    is AccountProblem.Wait -> {
        val minutes = ((problem.seconds + 59) / 60).toInt().coerceAtLeast(1)
        pluralStringResource(R.plurals.account_problem_wait_minutes, minutes, minutes)
    }
    AccountProblem.Busy -> stringResource(R.string.account_problem_busy)
    AccountProblem.Taken, AccountProblem.TakenMaybeYours -> stringResource(R.string.account_name_taken)
    AccountProblem.TooSlow -> stringResource(R.string.account_problem_too_slow)
    AccountProblem.Full -> stringResource(R.string.account_problem_full)
    AccountProblem.HalfSignedOut -> stringResource(R.string.account_problem_half_signed_out)
    AccountProblem.CantOpen -> stringResource(R.string.account_problem_cant_open)
    AccountProblem.UpdateApp -> stringResource(R.string.account_problem_update)
    AccountProblem.NoMemory -> stringResource(R.string.account_problem_memory)
    AccountProblem.NotACode -> stringResource(R.string.account_problem_not_a_code)
    AccountProblem.HasAccount -> stringResource(R.string.account_problem_has_account)
    AccountProblem.NotSignedIn -> stringResource(R.string.account_problem_not_signed_in)
    AccountProblem.OldKey -> stringResource(R.string.account_problem_old_key)
    AccountProblem.EverywhereUnfinished -> stringResource(R.string.account_problem_everywhere_unfinished)
    AccountProblem.StillWorking -> stringResource(R.string.account_problem_still_working)
    AccountProblem.NotAllowed, AccountProblem.Unfinished -> stringResource(R.string.account_problem_unfinished)
}

// ------------------------------------------------------------------------------------------------ layout

/**
 * A screen's middle: scrolls when the keyboard or a small phone leaves no room, so the dock below it never moves off screen.
 * What scrolls under the bar or the dock fades out ([fadingEdges]) rather than being cut by a straight line.
 */
@Composable
private fun ColumnScope.Middle(centered: Boolean = false, top: Int = 28, content: @Composable ColumnScope.() -> Unit) {
    val scroll = rememberScrollState()
    var viewport by remember { mutableIntStateOf(0) }
    Column(
        modifier = Modifier
            .weight(1f)
            .fillMaxWidth()
            .onSizeChanged { viewport = it.height }
            .fadingEdges(scroll)
            .verticalScroll(scroll)
            .padding(start = 24.dp, end = 24.dp, top = top.dp),
        horizontalAlignment = if (centered) Alignment.CenterHorizontally else Alignment.Start,
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        CompositionLocalProvider(LocalMiddleHeight provides viewport) { this@Column.content() }
    }
}

/** The height of the [Middle] a field sits in: it shrinks as the keyboard rises, which is when [FieldGroup] acts. */
private val LocalMiddleHeight = compositionLocalOf { 0 }

/** How far a scrolling middle's content fades at an edge, and the room [FieldGroup] keeps under a hint for it. */
private val EDGE_FADE = 24.dp

/**
 * Fades a scrolling middle's content out over [EDGE_FADE] at each edge that has more to scroll to. The fade grows over the
 * first [EDGE_FADE] of scrolling, so a screen at rest shows everything at full strength. One offscreen layer, masked DstIn:
 * the covers' glow behind it is never touched.
 */
private fun Modifier.fadingEdges(scroll: ScrollState): Modifier = this
    .graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }
    .drawWithContent {
        drawContent()
        val fade = EDGE_FADE.toPx()
        val above = (scroll.value / fade).coerceIn(0f, 1f)
        val below = ((scroll.maxValue - scroll.value) / fade).coerceIn(0f, 1f)
        if (above > 0f) {
            drawRect(
                Brush.verticalGradient(0f to Color.Black.copy(alpha = 1f - above), 1f to Color.Black, startY = 0f, endY = fade),
                size = Size(size.width, fade),
                blendMode = BlendMode.DstIn,
            )
        }
        if (below > 0f) {
            drawRect(
                Brush.verticalGradient(0f to Color.Black, 1f to Color.Black.copy(alpha = 1f - below), startY = size.height - fade, endY = size.height),
                topLeft = Offset(0f, size.height - fade),
                size = Size(size.width, fade),
                blendMode = BlendMode.DstIn,
            )
        }
    }

/**
 * A field and what it says under itself (its rule, "Looks good", a password's length marks), kept in view together while
 * the field has focus. Compose keeps only the focused line in view when the keyboard comes up, which left the hint under
 * the dock: this brings the whole group, and [EDGE_FADE] under it, into view whenever the middle's height (the keyboard, the
 * dock) or the group's own height (a hint growing a line) changes. In order: the field, its hint, then the dock's pill.
 */
@Composable
private fun FieldGroup(centered: Boolean, content: @Composable ColumnScope.() -> Unit) {
    val requester = remember { BringIntoViewRequester() }
    var focused by remember { mutableStateOf(false) }
    var size by remember { mutableStateOf(IntSize.Zero) }
    val middle = LocalMiddleHeight.current
    val margin = with(LocalDensity.current) { EDGE_FADE.toPx() }
    LaunchedEffect(focused, middle, size) {
        if (focused && size.height > 0) requester.bringIntoView(Rect(0f, 0f, size.width.toFloat(), size.height + margin))
    }
    Column(
        Modifier
            .fillMaxWidth()
            .bringIntoViewRequester(requester)
            .onFocusChanged { focused = it.hasFocus }
            .onSizeChanged { size = it },
        horizontalAlignment = if (centered) Alignment.CenterHorizontally else Alignment.Start,
        verticalArrangement = Arrangement.spacedBy(14.dp),
        content = content,
    )
}

/** The bottom of a screen: the pill, and what goes under it. Always on screen. */
@Composable
private fun Dock(content: @Composable ColumnScope.() -> Unit) {
    Column(
        Modifier.fillMaxWidth().padding(start = 24.dp, end = 24.dp, top = 16.dp, bottom = 22.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(10.dp),
        content = content,
    )
}

/** A problem under the pill's screen, in the theme's error colour, announced when it appears. */
@Composable
private fun ProblemLine(vm: AccountFlowViewModel, byCode: Boolean = false) {
    val p = vm.problem ?: return
    FieldSay(problemText(p, byCode), SayTone.BAD, centered = true)
}

// ------------------------------------------------------------------------------------------------ welcome

@Composable
private fun ColumnScope.Welcome(vm: AccountFlowViewModel) {
    Spacer(Modifier.weight(1f))
    Column(Modifier.padding(horizontal = 24.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Wordmark(height = 44.dp)
        HeroText(stringResource(R.string.account_welcome_title))
        LeadText(stringResource(R.string.account_welcome_lead))
    }
    Dock {
        WhitePill(stringResource(R.string.account_create_action), onClick = { vm.go(AccountScreen.NAME) })
        GlassPill(stringResource(R.string.account_have_account_action), onClick = { vm.go(AccountScreen.SIGN_IN) })
        NoteText(stringResource(R.string.account_optional_note), align = TextAlign.Center)
        QuietLink(stringResource(R.string.account_not_now), onClick = vm::close)
    }
}

// ------------------------------------------------------------------------------------------------ the four steps

@Composable
private fun ColumnScope.NameStep(vm: AccountFlowViewModel, covers: List<String>, back: (() -> Unit)?) {
    FlowBar(back, step = 1)
    val taken = vm.takenName != null && vm.takenName == vm.name
    // With the keyboard up the ring steps aside (it shrinks away, never cut off), so the title, the field, what it says and
    // Continue fit above the keyboard on a phone; a smaller one scrolls, its edges faded.
    val keyboardUp = WindowInsets.ime.getBottom(LocalDensity.current) > 0
    Middle(centered = true, top = 18) {
        AnimatedVisibility(visible = !keyboardUp, enter = fadeIn() + expandVertically(), exit = fadeOut() + shrinkVertically()) {
            CoverRing(covers, 112.dp, ring = 3.dp)
        }
        TitleText(stringResource(R.string.account_name_title), Modifier.padding(top = 10.dp), align = TextAlign.Center)
        LeadText(stringResource(R.string.account_name_lead), align = TextAlign.Center)
        FieldGroup(centered = true) {
            BigField(
                label = stringResource(R.string.account_name_label),
                value = vm.name,
                onValueChange = vm::typeName,
                modifier = Modifier.padding(top = 14.dp).semantics { contentType = ContentType.NewUsername },
                placeholder = stringResource(R.string.account_name_placeholder),
                centered = true,
                keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.None, autoCorrectEnabled = false, keyboardType = KeyboardType.Ascii, imeAction = ImeAction.Next),
                keyboardActions = KeyboardActions(onNext = { if (vm.nameOk) vm.go(AccountScreen.PASSWORD) }),
            )
            // Whether a name is free is only known once the account is made (the server never says which names exist), so a
            // well-formed name is not called "yours" as the mockup has it: "Looks good", as the web says, and a taken name is
            // said when the server says so.
            val shape = AccountRules.isName(vm.name)
            FieldSay(
                stringResource(if (taken) R.string.account_name_taken else if (shape) R.string.account_name_good else R.string.account_name_rule),
                if (taken) SayTone.BAD else if (shape) SayTone.GOOD else SayTone.PLAIN,
                centered = true,
            )
        }
    }
    Dock {
        WhitePill(stringResource(R.string.account_continue), onClick = { vm.go(AccountScreen.PASSWORD) }, enabled = vm.nameOk)
        // A sign-up for this name went unanswered a moment ago: the account that took it is most likely the listener's own.
        if (taken && vm.takenMaybeMine) QuietLink(stringResource(R.string.account_name_taken_sign_in), onClick = { vm.go(AccountScreen.SIGN_IN) })
    }
}

/**
 * A password field with its eye, its length marks and what it says: shared by step 2 and "new password". One [FieldGroup],
 * so the rules stay in view above Continue while typing.
 */
@Composable
private fun PasswordField(vm: AccountFlowViewModel, onDone: () -> Unit) = FieldGroup(centered = true) {
    var peek by rememberSaveable { mutableStateOf(false) }
    val length = AccountRules.passwordLength(vm.password)
    val problem = vm.passwordProblem()
    BigField(
        label = stringResource(R.string.account_password_label),
        value = vm.password,
        onValueChange = vm::typePassword,
        modifier = Modifier.padding(top = 14.dp).semantics { contentType = ContentType.NewPassword },
        centered = true,
        visualTransformation = if (peek) VisualTransformation.None else PasswordVisualTransformation(),
        keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.None, autoCorrectEnabled = false, keyboardType = KeyboardType.Password, imeAction = ImeAction.Done),
        keyboardActions = KeyboardActions(onDone = { if (problem == null) onDone() }),
        trailing = {
            IconButton(onClick = { peek = !peek }, modifier = Modifier.size(48.dp)) {
                Icon(
                    if (peek) Icons.Outlined.VisibilityOff else Icons.Outlined.Visibility,
                    contentDescription = stringResource(if (peek) R.string.account_password_hide else R.string.account_password_show),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(22.dp),
                )
            }
        },
    )
    LengthMeter(filled = length.coerceAtMost(AccountRules.PASSWORD_MIN), total = AccountRules.PASSWORD_MIN)
    val (text, tone) = when (problem) {
        null -> stringResource(R.string.account_password_good) to SayTone.GOOD
        is AccountRules.PasswordProblem.TooShort ->
            (if (length == 0) stringResource(R.string.account_password_rule) else pluralStringResource(R.plurals.account_password_more, problem.left, problem.left)) to SayTone.PLAIN
        AccountRules.PasswordProblem.IsTheName -> stringResource(R.string.account_password_is_name) to SayTone.BAD
        AccountRules.PasswordProblem.TooCommon -> stringResource(R.string.account_password_common) to SayTone.BAD
    }
    FieldSay(text, tone, centered = true)
}

@Composable
private fun ColumnScope.PasswordStep(vm: AccountFlowViewModel, covers: List<String>, back: (() -> Unit)?) {
    FlowBar(back, step = 2)
    Middle(centered = true, top = 18) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            CoverRing(covers, 44.dp)
            Text(vm.name, color = MaterialTheme.colorScheme.onBackground, style = MaterialTheme.typography.titleMedium)
        }
        TitleText(stringResource(R.string.account_password_title), Modifier.padding(top = 18.dp), align = TextAlign.Center)
        LeadText(stringResource(R.string.account_password_lead), align = TextAlign.Center)
        PasswordField(vm, onDone = { vm.go(AccountScreen.SHARE) })
        NoteText(stringResource(R.string.account_password_note), Modifier.padding(top = 14.dp).widthIn(max = 300.dp), align = TextAlign.Center)
    }
    Dock {
        WhitePill(stringResource(R.string.account_continue), onClick = { vm.go(AccountScreen.SHARE) }, enabled = vm.passwordProblem() == null)
    }
}

@Composable
private fun ColumnScope.ShareStep(vm: AccountFlowViewModel, covers: List<String>, back: (() -> Unit)?) {
    FlowBar(back, step = 3)
    Middle(top = 20) {
        TitleText(stringResource(R.string.account_share_title))
        LeadText(stringResource(R.string.account_share_lead))
        // Two equal tiles, nothing chosen until the listener picks one (design D5): `null` marks neither.
        ChoiceTile(
            title = stringResource(R.string.account_share_on_title),
            body = stringResource(R.string.account_share_on_body),
            selected = vm.sharing?.let { it },
            covers = covers,
            onClick = { vm.pickSharing(true) },
            modifier = Modifier.padding(top = 8.dp),
        )
        ChoiceTile(
            title = stringResource(R.string.account_private_title),
            body = stringResource(R.string.account_private_body),
            selected = vm.sharing?.let { !it },
            covers = covers,
            onClick = { vm.pickSharing(false) },
            hush = true,
            lock = Icons.Outlined.Lock,
        )
    }
    Dock {
        ProblemLine(vm)
        // The account is made here (a few seconds of Argon2id): the pill keeps its place and spins.
        val making = stringResource(R.string.account_making)
        WhitePill(
            stringResource(R.string.account_continue),
            onClick = vm::saveSharing,
            modifier = if (vm.busy) Modifier.semantics { contentDescription = making } else Modifier,
            enabled = vm.sharing != null,
            busy = vm.busy,
        )
        NoteText(stringResource(R.string.account_share_note), align = TextAlign.Center)
    }
}

/** The recovery card with Save and Copy: step 4 of a sign-up ([step] 4), or a new code from the account page ([step] null). */
@Composable
private fun ColumnScope.CodeStep(vm: AccountFlowViewModel, covers: List<String>, back: (() -> Unit)?, step: Int?) {
    val context = LocalContext.current
    val name = vm.shownName
    val code = vm.recoveryCode
    val text = AccountCrypto.recoveryText(code)
    val fileText = stringResource(R.string.account_recovery_file_text, name, text)
    val save = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) { uri ->
        if (uri != null) {
            runCatching { context.contentResolver.openOutputStream(uri)?.use { it.write(fileText.toByteArray()) } }
        }
    }
    val fileName = stringResource(R.string.account_recovery_file_name, name)
    val copied = stringResource(R.string.account_recovery_copied)
    val label = stringResource(R.string.account_recovery_code_label)
    // Step 4 has no Back arrow: the account exists now (the system's Back leaves, and the step waits on Your Stash).
    // Nor has the code after "sign out everywhere": that is done, and can't be gone back on.
    FlowBar(if (step != null || vm.afterEverywhere) null else back, step = step)
    Middle(top = 20) {
        TitleText(stringResource(if (step != null) R.string.account_recovery_title else R.string.account_new_code_title))
        LeadText(
            stringResource(
                when {
                    step != null -> R.string.account_recovery_lead
                    vm.afterEverywhere -> R.string.account_new_code_everywhere_lead
                    else -> R.string.account_new_code_lead
                },
            ),
        )
        RecoveryCard(name, AccountCrypto.recoveryGroups(code), covers, Modifier.padding(top = 8.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            GlassChip(stringResource(R.string.account_recovery_save), Icons.Outlined.SaveAlt) { runCatching { save.launch(fileName) } }
            GlassChip(stringResource(R.string.account_recovery_copy), Icons.Outlined.ContentCopy) {
                copySecret(context, label, text)
                // Android 13 and later show their own "copied" chip.
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) Toast.makeText(context, copied, Toast.LENGTH_SHORT).show()
            }
        }
        if (vm.skipAsked) Caution(stringResource(R.string.account_recovery_skip_warning))
    }
    Dock {
        ProblemLine(vm)
        // The code becomes the account's only here, on "I've saved it": never before the listener has seen it.
        WhitePill(stringResource(R.string.account_recovery_saved_action), onClick = vm::saveCode, busy = vm.busy)
        if (step != null || vm.afterEverywhere) {
            QuietLink(
                stringResource(if (vm.skipAsked) R.string.account_recovery_skip_anyway else R.string.account_recovery_skip),
                onClick = vm::skipCode,
                enabled = !vm.busy,
            )
        }
    }
}

/** Puts [text] on the clipboard marked as sensitive, so Android 13 and later hide it in the clipboard preview. */
private fun copySecret(context: Context, label: String, text: String) {
    val clip = ClipData.newPlainText(label, text)
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        clip.description.extras = PersistableBundle().apply { putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true) }
    }
    (context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager)?.setPrimaryClip(clip)
}

/** "You're in" and "Welcome back": three covers, a tick, and the way to Your Stash. */
@Composable
private fun ColumnScope.Done(covers: List<String>, title: String, lead: String, note: String?, onSee: () -> Unit) {
    Column(
        Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 30.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(14.dp, Alignment.CenterVertically),
    ) {
        CoverFan(covers, Modifier.padding(bottom = 14.dp))
        TitleText(title, align = TextAlign.Center)
        LeadText(lead, align = TextAlign.Center)
        if (note != null) NoteText(note, align = TextAlign.Center)
    }
    Dock { WhitePill(stringResource(R.string.account_see_your_stash), onClick = onSee) }
}

// ------------------------------------------------------------------------------------------------ sign in

@Composable
private fun ColumnScope.SignIn(vm: AccountFlowViewModel, back: (() -> Unit)?, onSignIn: () -> Unit) {
    val focus = LocalFocusManager.current
    FlowBar(back)
    Middle(top = 120) {
        TitleText(stringResource(R.string.account_sign_in_title))
        BigField(
            label = stringResource(R.string.account_name_label),
            value = vm.name,
            onValueChange = vm::typeName,
            modifier = Modifier.padding(top = 6.dp).semantics { contentType = ContentType.Username },
            placeholder = stringResource(R.string.account_name_placeholder),
            keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.None, autoCorrectEnabled = false, keyboardType = KeyboardType.Ascii, imeAction = ImeAction.Next),
            keyboardActions = KeyboardActions(onNext = { focus.moveFocus(androidx.compose.ui.focus.FocusDirection.Down) }),
        )
        if (!vm.useCode) {
            BigField(
                label = stringResource(R.string.account_password_label),
                value = vm.password,
                onValueChange = vm::typePassword,
                modifier = Modifier.padding(top = 14.dp).semantics { contentType = ContentType.Password },
                visualTransformation = PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.None, autoCorrectEnabled = false, keyboardType = KeyboardType.Password, imeAction = ImeAction.Done),
                keyboardActions = KeyboardActions(onDone = { if (vm.signInReady) onSignIn() }),
            )
        } else {
            FieldGroup(centered = false) {
                BigField(
                    label = stringResource(R.string.account_recovery_code_label),
                    value = vm.code,
                    onValueChange = vm::typeCode,
                    modifier = Modifier.padding(top = 14.dp),
                    placeholder = stringResource(R.string.account_sign_in_code_placeholder),
                    mono = true,
                    // Shown as typed (it is long and copied from paper), but a password field to the keyboard: no suggestions,
                    // and nothing of it learned into the keyboard's dictionary.
                    visualTransformation = VisualTransformation.None,
                    keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Characters, autoCorrectEnabled = false, keyboardType = KeyboardType.Password, imeAction = ImeAction.Done),
                    keyboardActions = KeyboardActions(onDone = { if (vm.signInReady) onSignIn() }),
                )
                FieldSay(stringResource(R.string.account_sign_in_code_note), SayTone.PLAIN)
            }
        }
        QuietLink(
            stringResource(if (vm.useCode) R.string.account_sign_in_use_password else R.string.account_sign_in_use_code),
            onClick = vm::swapSecret,
        )
    }
    Dock {
        ProblemLine(vm, byCode = vm.useCode)
        WhitePill(stringResource(R.string.account_sign_in_action), onClick = onSignIn, enabled = vm.signInReady, busy = vm.busy)
        QuietLink(stringResource(R.string.account_sign_in_create_instead), onClick = { vm.go(AccountScreen.NAME) })
    }
}

@Composable
private fun ColumnScope.Opening(covers: List<String>, onCancel: () -> Unit) {
    val opening = stringResource(R.string.account_opening_title)
    Column(
        Modifier.weight(1f).fillMaxWidth().padding(horizontal = 30.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(14.dp, Alignment.CenterVertically),
    ) {
        CoverRing(covers, 112.dp, ring = 3.dp)
        CircularProgressIndicator(
            Modifier.padding(top = 8.dp).size(46.dp).semantics { contentDescription = opening },
            color = Color.White,
            trackColor = Color.White.copy(alpha = 0.18f),
            strokeWidth = 3.dp,
        )
        TitleText(opening, align = TextAlign.Center, small = true)
        LeadText(stringResource(R.string.account_opening_lead), align = TextAlign.Center)
    }
    Dock { QuietLink(stringResource(R.string.settings_cancel), onClick = onCancel) }
}

/** "This phone has likes too": asked once, only when both sides hold different likes. Combine is chosen until changed. */
@Composable
private fun ColumnScope.LikesQuestionStep(vm: AccountFlowViewModel, covers: List<String>, question: LikesQuestion?) {
    val numbers = remember { NumberFormat.getIntegerInstance() }
    val extra = question?.let { (it.here - it.both).coerceAtLeast(0) } ?: 0
    val extraText = numbers.format(extra)
    Middle(top = 56) {
        TitleText(stringResource(R.string.account_likes_title))
        LeadText(stringResource(R.string.account_likes_lead, numbers.format(question?.there ?: 0), extraText))
        ChoiceTile(
            title = stringResource(R.string.account_likes_combine_title),
            body = stringResource(R.string.account_likes_combine_body),
            selected = vm.merge == FirstMergeChoice.COMBINE,
            covers = covers, onClick = { vm.pickMerge(FirstMergeChoice.COMBINE) }, small = true, modifier = Modifier.padding(top = 6.dp),
        )
        ChoiceTile(
            title = stringResource(R.string.account_likes_account_title),
            body = stringResource(R.string.account_likes_account_body, extraText),
            selected = vm.merge == FirstMergeChoice.THEIRS,
            covers = covers, onClick = { vm.pickMerge(FirstMergeChoice.THEIRS) }, small = true, fan = 2,
        )
        ChoiceTile(
            title = stringResource(R.string.account_likes_phone_title),
            body = stringResource(R.string.account_likes_phone_body),
            selected = vm.merge == FirstMergeChoice.MINE,
            covers = covers, onClick = { vm.pickMerge(FirstMergeChoice.MINE) }, small = true, fan = 1, shift = 1,
        )
    }
    Dock {
        WhitePill(stringResource(R.string.account_continue), onClick = { vm.answerLikes(question) }, busy = vm.busy)
        NoteText(stringResource(R.string.account_likes_note), align = TextAlign.Center)
    }
}

// ------------------------------------------------------------------------------------------------ a new password

@Composable
private fun ColumnScope.NewPassword(vm: AccountFlowViewModel, covers: List<String>, back: (() -> Unit)?) {
    FlowBar(back)
    Middle(centered = true, top = 18) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            CoverRing(covers, 44.dp)
            Spacer(Modifier.width(0.dp))
            Text(vm.shownName, color = MaterialTheme.colorScheme.onBackground, style = MaterialTheme.typography.titleMedium)
        }
        TitleText(stringResource(R.string.account_new_password_title), Modifier.padding(top = 18.dp), align = TextAlign.Center)
        LeadText(
            stringResource(
                when (vm.newPasswordFor) {
                    NewPasswordFor.AFTER_CODE -> R.string.account_new_password_after_code_lead
                    NewPasswordFor.CHANGE -> R.string.account_new_password_change_lead
                    NewPasswordFor.EVERYWHERE -> R.string.account_new_password_everywhere_lead
                },
            ),
            align = TextAlign.Center,
        )
        PasswordField(vm, onDone = vm::setNewPassword)
    }
    Dock {
        ProblemLine(vm)
        WhitePill(
            stringResource(if (vm.newPasswordFor == NewPasswordFor.EVERYWHERE) R.string.account_everywhere_action else R.string.account_new_password_action),
            onClick = vm::setNewPassword,
            enabled = vm.passwordProblem() == null,
            busy = vm.busy,
        )
    }
}
