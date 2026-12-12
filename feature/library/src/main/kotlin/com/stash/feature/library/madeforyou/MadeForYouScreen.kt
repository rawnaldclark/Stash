package com.stash.feature.library.madeforyou

import android.os.Build
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.ArrowForward
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Remove
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Shuffle
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.BlurredEdgeTreatment
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.stash.core.ui.icons.BotMood
import com.stash.core.ui.icons.StashBotFace
import androidx.compose.ui.unit.sp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil3.compose.AsyncImage
import coil3.request.ImageRequest
import coil3.request.crossfade
import com.stash.core.data.madeforyou.Pick
import com.stash.core.data.madeforyou.Version
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private const val KOFI = "https://ko-fi.com/rawnald"

/** This screen is dark in every theme, like the full-art player: the listener's covers are its colour. */
private val Ink = Color(0xFF050508)
private val Paper = Color.White
private fun paper(alpha: Float) = Color.White.copy(alpha = alpha)
private val Sheet = Color(0xFF101016)
private val Soft = paper(0.72f)

private val CHANGES = listOf("Longer", "More new songs", "Only songs I have", "Slower at the end")

/**
 * Playlists curated by Claude Opus from the listener's own listening: say what you want (or let it choose), build it
 * around artists and playlists, then change the result by saying so. The design is round 3 of the 2026-12-08
 * mockups, in the full-art player's language.
 */
@Composable
fun MadeForYouScreen(onBack: () -> Unit, onOpenHome: () -> Unit = onBack, viewModel: MadeForYouViewModel = hiltViewModel()) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    // From the playlist or the making screen, back returns to what was asked before it leaves.
    val inner = (state.stage == Stage.Result && !state.opened) || state.stage == Stage.Building
    val offered = state.stage == Stage.Offer && state.offerFrom != null
    val back = {
        when {
            state.picking -> viewModel.closePicker()
            state.claim?.direct == true -> viewModel.leaveOffer()
            state.claim != null -> viewModel.closeClaim()
            offered -> viewModel.leaveOffer()
            inner -> viewModel.backToAsk()
            else -> onBack()
        }
    }
    BackHandler(enabled = state.picking || state.claim != null || inner || offered, onBack = back)
    LaunchedEffect(state.message) { if (state.message != null) { delay(6_000); viewModel.dismissMessage() } }

    Box(Modifier.fillMaxSize().clipToBounds().background(Ink)) {
        val covers = when (state.stage) {
            Stage.Result -> state.version?.picks.orEmpty().mapNotNull { it.art }.distinct().take(2)
            // While it is made, the colour follows what was just chosen (every few songs, so it does not flicker).
            Stage.Building -> state.making.pile.let { l -> listOfNotNull(l.getOrNull((l.size - 1) / 5 * 5)?.art).ifEmpty { state.read?.covers.orEmpty().take(1) } }
            else -> state.read?.covers.orEmpty().take(3)
        }
        Backdrop(covers)
        AnimatedContent(
            targetState = state.stage, label = "stage", modifier = Modifier.fillMaxSize(),
            transitionSpec = { fadeIn(tween(com.stash.core.ui.theme.StashMotion.SCREEN_SWAP_MS)) togetherWith fadeOut(tween(com.stash.core.ui.theme.StashMotion.DUR_SHORT_MS)) },
        ) { stage ->
            when (stage) {
                Stage.Loading -> Box(Modifier.fillMaxSize())
                Stage.Offer -> Offer(state, viewModel)
                Stage.First -> First(onGotIt = viewModel::gotIt, onNotNow = onBack)
                Stage.Ask -> Ask(state, viewModel)
                Stage.Building -> Making(state)
                Stage.Result -> Playlist(state, viewModel, onOpenHome)
            }
        }
        // The top line sits over everything; on the playlist a fade keeps it readable over the list.
        if (state.stage == Stage.Result) {
            Box(Modifier.fillMaxWidth().height(112.dp).background(Brush.verticalGradient(0f to Ink.copy(alpha = 0.82f), 0.55f to Ink.copy(alpha = 0.5f), 1f to Color.Transparent)))
        }
        Row(Modifier.fillMaxWidth().statusBarsPadding().padding(start = 8.dp, end = 20.dp, top = 6.dp).height(48.dp), verticalAlignment = Alignment.CenterVertically) {
            if (state.stage == Stage.Building) IconBtn(Icons.Filled.Close, "Stop", onClick = back) else IconBtn(Icons.AutoMirrored.Filled.ArrowBack, "Back", onClick = back)
            Spacer(Modifier.weight(1f))
            state.allowance?.takeIf { state.stage == Stage.Ask || state.stage == Stage.Result }?.let { a ->
                val words = when {
                    a.free && state.stage == Stage.Ask -> "${a.left} of ${a.of} free this week"
                    a.free -> "${a.left} free left"
                    state.stage == Stage.Ask -> "${a.left} left this month"
                    else -> "${a.left} left"
                }
                Text(words, style = MaterialTheme.typography.bodySmall, color = Soft, modifier = Modifier.semantics { contentDescription = "${a.left} ${if (a.free) "free " else ""}playlists left this ${if (a.free) "week" else "month"}" })
            }
            // A supporter this phone doesn't know yet signs in here, in sight on every phone (under Surprise it hid behind the tray).
            if (state.free && state.stage == Stage.Ask) {
                Spacer(Modifier.width(10.dp))
                Text(
                    "Supporter sign-in", style = MaterialTheme.typography.labelLarge, color = Paper, maxLines = 1,
                    modifier = Modifier.clip(RoundedCornerShape(18.dp)).background(paper(0.14f))
                        .clickable(role = Role.Button, onClickLabel = "Sign in as a supporter", onClick = viewModel::signInAsSupporter)
                        .padding(horizontal = 14.dp, vertical = 10.dp),
                )
            }
        }
        state.message?.let { m ->
            Text(
                m, style = MaterialTheme.typography.bodyMedium, color = Ink,
                modifier = Modifier.align(Alignment.TopCenter).statusBarsPadding().padding(top = 62.dp, start = 20.dp, end = 20.dp)
                    .clip(RoundedCornerShape(16.dp)).background(Paper).clickable(onClick = viewModel::dismissMessage).padding(horizontal = 16.dp, vertical = 12.dp),
            )
        }
        if (state.picking) Picker(state, viewModel)
    }
}

/** The listener's covers, blurred until only their colour is left, fading to black down the screen. */
@Composable
private fun Backdrop(covers: List<String>) {
    Box(Modifier.fillMaxSize()) {
        // Blur needs Android 12; below it the covers would show sharp, so the screen keeps to its dark ground.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            covers.getOrNull(0)?.let { Blurred(it, Modifier.size(440.dp).offset(x = (-120).dp, y = (-140).dp), 0.95f) }
            covers.getOrNull(1)?.let { Blurred(it, Modifier.align(Alignment.TopEnd).size(380.dp).offset(x = 140.dp, y = 60.dp), 0.8f) }
            covers.getOrNull(2)?.let { Blurred(it, Modifier.size(360.dp).offset(x = (-100).dp, y = 300.dp), 0.55f) }
        } else {
            Box(Modifier.fillMaxSize().background(Brush.verticalGradient(0f to Color(0xFF2B1D3F), 0.6f to Ink)))
        }
        Box(Modifier.fillMaxSize().background(Brush.verticalGradient(0f to Ink.copy(alpha = 0.28f), 0.42f to Ink.copy(alpha = 0.58f), 0.8f to Ink)))
    }
}

@Composable
private fun Blurred(model: String, modifier: Modifier, alpha: Float) {
    val context = LocalContext.current
    // The blur throws the detail away, so a small decode is all it needs.
    val request = remember(context, model) { ImageRequest.Builder(context).data(model).size(160).crossfade(900).build() }
    // The image's own alpha, not a layer's: a layer would cut the blur off at the image's edge.
    AsyncImage(model = request, contentDescription = null, contentScale = ContentScale.Crop, alpha = alpha, modifier = modifier.blur(72.dp, BlurredEdgeTreatment.Unbounded))
}

// ── Not a supporter yet ─────────────────────────────────────────────────────────────────────────

@Composable
private fun Offer(state: MadeForYouUiState, vm: MadeForYouViewModel) {
    val uri = LocalUriHandler.current
    val claim = state.claim
    Column(Modifier.fillMaxSize().statusBarsPadding().imePadding().verticalScroll(rememberScrollState()).padding(start = 24.dp, end = 24.dp, top = 76.dp)) {
        val body = MaterialTheme.typography.bodyLarge.copy(lineHeight = 25.sp)
        if (state.offer == OfferWhy.Gate) {
            BotKick("Stash Bot · for supporters")
            Text("Playlists made from how you listen", style = huge(), color = Paper, modifier = Modifier.padding(top = 14.dp).semantics { heading() })
            Text(
                "Say what you want to hear, or let it choose. Opus reads your likes, plays, skips and playlists, builds from them, and finds new songs that fit.",
                style = body, color = paper(0.9f), modifier = Modifier.padding(top = 16.dp),
            )
            Text("Supporters get about 40 playlists a month.", style = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.SemiBold), color = Paper, modifier = Modifier.padding(top = 14.dp))
        } else {
            // Round 5 of the mockups (2026-12-09): what a listener who is not a supporter sees at the two limits.
            val change = state.offer == OfferWhy.Change
            Fan(if (change) state.version?.picks.orEmpty().mapNotNull { it.art }.distinct().take(3) else state.read?.covers.orEmpty().take(3))
            if (change) {
                Kick("For supporters")
                Text("Change it until it's right.", style = huge(), color = Paper, modifier = Modifier.padding(top = 14.dp).semantics { heading() })
                Text("Longer, slower at the end, more songs you haven't heard, none of one artist. Say it, and the playlist is remade around what you kept.", style = body, color = paper(0.9f), modifier = Modifier.padding(top = 16.dp))
            } else {
                val of = state.allowance?.of?.takeIf { it > 0 } ?: 3
                val word = listOf("", "one", "two", "three", "four", "five", "six").getOrNull(of) ?: of.toString()
                Kick("$of of $of made this week")
                Text("That's this week's $word.", style = huge(), color = Paper, modifier = Modifier.padding(top = 14.dp).semantics { heading() })
                Text(
                    "${word.replaceFirstChar(Char::uppercase)} more on ${MadeForYouViewModel.resetDay(state.allowance)}. The ones you made are in your Library, and they play as often as you like.",
                    style = body, color = paper(0.9f), modifier = Modifier.padding(top = 16.dp),
                )
            }
            Box(Modifier.padding(top = 26.dp, bottom = 22.dp).fillMaxWidth().height(1.dp).background(paper(0.14f)))
            Kick("Supporting Stash")
            Text("About 40 playlists a month", style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Bold, fontSize = 21.sp, lineHeight = 27.sp), color = Paper, modifier = Modifier.padding(top = 10.dp))
            Text("Made by Claude Opus 5.5, which reads more into what you play, and you can ask for changes after.", style = MaterialTheme.typography.bodyMedium.copy(fontSize = 15.sp, lineHeight = 23.sp), color = paper(0.8f), modifier = Modifier.padding(top = 8.dp))
        }
        Spacer(Modifier.height(28.dp))
        if (claim == null) {
            Cta("Support Stash") { uri.openUri(KOFI) }
            TextLink("I already support Stash", onClick = vm::openClaim)
        } else {
            Field(
                value = claim.email, onChange = vm::setEmail, hint = "The email you used on Ko-fi",
                keyboard = KeyboardOptions(keyboardType = KeyboardType.Email, imeAction = ImeAction.Done), onDone = vm::sendCode,
            )
            if (claim.sent) {
                Spacer(Modifier.height(10.dp))
                Field(
                    value = claim.code, onChange = vm::setCode, hint = "The 6-digit code from the email",
                    keyboard = KeyboardOptions(keyboardType = KeyboardType.NumberPassword, imeAction = ImeAction.Done), onDone = vm::verifyCode,
                )
            }
            claim.note?.takeIf { it.isNotBlank() }?.let { Text(it, style = MaterialTheme.typography.bodyMedium, color = paper(0.9f), modifier = Modifier.padding(top = 12.dp)) }
            Spacer(Modifier.height(18.dp))
            if (claim.sent) Cta("Unlock", busy = claim.busy, enabled = claim.code.length == 6, onClick = vm::verifyCode)
            else Cta("Email me a code", busy = claim.busy, enabled = claim.email.isNotBlank(), onClick = vm::sendCode)
            if (claim.sent) TextLink("Send a new code", onClick = vm::sendCode)
        }
        Spacer(Modifier.navigationBarsPadding().height(24.dp))
    }
}

/** Three covers in a fan, over an offer. */
@Composable
private fun Fan(covers: List<String>) {
    if (covers.isEmpty()) return
    Box(Modifier.fillMaxWidth().height(176.dp).padding(bottom = 14.dp), contentAlignment = Alignment.Center) {
        covers.getOrNull(1)?.let { Sleeve(it, 124.dp, Modifier.offset(x = (-88).dp, y = 8.dp).rotate(-9f)) }
        covers.getOrNull(2)?.let { Sleeve(it, 124.dp, Modifier.offset(x = 88.dp, y = 8.dp).rotate(8f)) }
        Sleeve(covers[0], 144.dp)
    }
}

// ── Before the first one ────────────────────────────────────────────────────────────────────────

@Composable
private fun First(onGotIt: () -> Unit, onNotNow: () -> Unit) {
    Column(Modifier.fillMaxSize().statusBarsPadding().padding(start = 24.dp, end = 24.dp, top = 76.dp)) {
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState())) {
            Kick("Before your first one")
            Text("What leaves your phone", style = huge(), color = Paper, modifier = Modifier.padding(top = 14.dp).semantics { heading() })
            Text(
                "To make a playlist yours, Stash sends a short summary of your listening to an AI service, with what you ask for.",
                style = MaterialTheme.typography.bodyLarge.copy(lineHeight = 25.sp), color = paper(0.9f), modifier = Modifier.padding(top = 16.dp),
            )
            Spacer(Modifier.height(22.dp))
            Sent("Artists and songs you play most, with counts", yes = true)
            Sent("What you liked, skipped and played lately", yes = true)
            Sent("Songs from a playlist you pick to build around", yes = true)
            Sent("The words you type", yes = true)
            Box(Modifier.padding(vertical = 6.dp).fillMaxWidth().height(1.dp).background(paper(0.14f)))
            Sent("Never your name, account, logins, files or where you are", yes = false)
            Text("Stash keeps none of it after the playlist is made.", style = MaterialTheme.typography.bodySmall, color = Soft, modifier = Modifier.padding(top = 14.dp, bottom = 16.dp))
        }
        Cta("Got it", onClick = onGotIt)
        TextLink("Not now", onClick = onNotNow)
        Spacer(Modifier.navigationBarsPadding().height(12.dp))
    }
}

@Composable
private fun Sent(text: String, yes: Boolean) {
    Row(Modifier.padding(vertical = 11.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(26.dp).clip(CircleShape).background(if (yes) Paper else paper(0.14f)), contentAlignment = Alignment.Center) {
            Icon(if (yes) Icons.Filled.Check else Icons.Filled.Close, contentDescription = if (yes) "Sent" else "Never sent", tint = if (yes) Ink else Paper, modifier = Modifier.size(15.dp))
        }
        Text(text, style = MaterialTheme.typography.bodyLarge, color = Paper, modifier = Modifier.padding(start = 14.dp))
    }
}

// ── What do you want to hear? ───────────────────────────────────────────────────────────────────

@Composable
private fun Ask(state: MadeForYouUiState, vm: MadeForYouViewModel) {
    Column(Modifier.fillMaxSize().statusBarsPadding().imePadding()) {
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(start = 24.dp, end = 24.dp, top = 76.dp)) {
            // A free playlist is not Opus's, so nothing on a free listener's screens says it is.
            BotKick(if (state.free) "Stash Bot" else "Stash Bot · Claude Opus 5.5")
            Text("What do you want to hear?", style = huge(), color = Paper, modifier = Modifier.padding(top = 14.dp).semantics { heading() })
            val style = MaterialTheme.typography.titleLarge.copy(fontSize = 21.sp, lineHeight = 30.sp, fontWeight = FontWeight.Medium)
            BasicTextField(
                value = state.ask, onValueChange = vm::setAsk, textStyle = style.copy(color = Paper), cursorBrush = SolidColor(Paper),
                keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences, imeAction = ImeAction.Done),
                keyboardActions = KeyboardActions(onDone = { vm.make() }),
                modifier = Modifier.fillMaxWidth().padding(top = 14.dp).heightIn(min = 64.dp).semantics { contentDescription = "Say what you want to hear" },
                decorationBox = { inner ->
                    Box {
                        if (state.ask.isEmpty()) Text("Say it in your own words", style = style, color = paper(0.5f))
                        inner()
                    }
                },
            )
            Spacer(Modifier.height(18.dp))
            Surprise(state.read?.covers.orEmpty(), enabled = state.canMake) { vm.make(surprise = true) }
            if (state.read?.thin == true) {
                Text("Play and like a little more first: there isn't enough listening yet to make one from.", style = MaterialTheme.typography.bodyMedium, color = paper(0.9f), modifier = Modifier.padding(top = 14.dp))
            }
            Spacer(Modifier.height(20.dp))
        }
        Column(
            Modifier.fillMaxWidth().clip(RoundedCornerShape(topStart = 32.dp, topEnd = 32.dp)).background(Color(0xEB0C0C12))
                .border(1.dp, paper(0.12f), RoundedCornerShape(topStart = 32.dp, topEnd = 32.dp)).padding(start = 20.dp, end = 20.dp, top = 10.dp).navigationBarsPadding(),
        ) {
            TrayRow("Build it around") {
                Row(
                    Modifier.clip(RoundedCornerShape(24.dp)).clickable(role = Role.Button, onClickLabel = "Choose artists and playlists", onClick = vm::openPicker).padding(start = 8.dp),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Row(horizontalArrangement = Arrangement.spacedBy((-8).dp)) {
                        state.around.take(3).forEach { SourceImage(it, 30.dp, Modifier.border(2.dp, Color(0xFF14141C), CircleShape)) }
                    }
                    val words = when (state.around.size) { 0 -> "Anything"; 1 -> state.around[0].name; else -> "${state.around[0].name} +${state.around.size - 1}" }
                    Text(words, style = MaterialTheme.typography.titleSmall.copy(fontSize = 16.sp), color = Paper, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.widthIn(max = 140.dp))
                    Box(Modifier.size(38.dp).clip(CircleShape).background(paper(0.12f)), contentAlignment = Alignment.Center) {
                        Icon(Icons.Filled.Add, contentDescription = null, tint = Paper, modifier = Modifier.size(18.dp))
                    }
                }
            }
            Hair()
            TrayRow("Length") {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Stepper(Icons.Filled.Remove, "Fewer songs", onStep = vm::fewer)
                    Text(
                        "${state.count} songs", style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold, fontSize = 19.sp), color = Paper,
                        textAlign = TextAlign.Center, modifier = Modifier.width(104.dp),
                    )
                    Stepper(Icons.Filled.Add, "More songs", onStep = vm::more)
                }
            }
            Hair()
            TrayRow("Songs") {
                Row(Modifier.clip(RoundedCornerShape(22.dp)).background(paper(0.10f)).padding(3.dp)) {
                    Balance.entries.forEach { b ->
                        val on = b == state.balance
                        Box(
                            Modifier.height(44.dp).clip(RoundedCornerShape(22.dp)).background(if (on) Paper else Color.Transparent)
                                .clickable(role = Role.RadioButton) { vm.setBalance(b) }.semantics { selected = on }.padding(horizontal = 16.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(b.label, style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold, fontSize = 14.sp), color = if (on) Ink else Soft)
                        }
                    }
                }
            }
            Spacer(Modifier.height(16.dp))
            Cta("Make it", enabled = state.canMake) { vm.make() }
            Text(
                if (state.free) "About ${span(state.count)}" else "About ${span(state.count)} · curated by Claude Opus 5.5", style = MaterialTheme.typography.bodySmall, color = Soft,
                textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth().padding(top = 12.dp, bottom = 14.dp),
            )
        }
    }
}

@Composable
private fun Surprise(covers: List<String>, enabled: Boolean, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().height(84.dp).clip(RoundedCornerShape(24.dp)).background(paper(0.10f)).border(1.dp, paper(0.16f), RoundedCornerShape(24.dp))
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick).padding(start = 14.dp, end = 18.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(width = 84.dp, height = 60.dp)) {
            Sleeve(covers.getOrNull(1), 52.dp, Modifier.offset(x = 0.dp, y = 6.dp).rotate(-9f), corner = 6.dp)
            Sleeve(covers.getOrNull(2), 52.dp, Modifier.offset(x = 32.dp, y = 6.dp).rotate(8f), corner = 6.dp)
            Sleeve(covers.getOrNull(0), 52.dp, Modifier.offset(x = 16.dp, y = 2.dp), corner = 6.dp)
        }
        Column(Modifier.padding(start = 16.dp)) {
            Text("Surprise me", style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold, fontSize = 19.sp), color = Paper)
            Text("It reads everything you play, like and skip, then decides.", style = MaterialTheme.typography.bodySmall.copy(lineHeight = 18.sp), color = Soft)
        }
    }
}

@Composable
private fun TrayRow(label: String, content: @Composable () -> Unit) {
    Row(Modifier.fillMaxWidth().height(64.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(label, style = MaterialTheme.typography.bodyLarge.copy(fontSize = 15.sp), color = Soft)
        Spacer(Modifier.weight(1f))
        content()
    }
}

@Composable
private fun Hair() = Box(Modifier.fillMaxWidth().height(1.dp).background(paper(0.09f)))

/** A round − or +. Holding it keeps stepping, so 10 to 50 is not forty taps. */
@Composable
private fun Stepper(icon: ImageVector, label: String, onStep: () -> Unit) {
    val step by rememberUpdatedState(onStep)
    val scope = rememberCoroutineScope()
    // Whether the hold already stepped: its release must not count as one more tap.
    val held = remember { booleanArrayOf(false) }
    Box(
        Modifier.size(44.dp).clip(CircleShape).background(paper(0.12f))
            .pointerInput(Unit) {
                awaitEachGesture {
                    awaitFirstDown(requireUnconsumed = false)
                    held[0] = false
                    val repeat = scope.launch { delay(420); while (true) { held[0] = true; step(); delay(70) } }
                    waitForUpOrCancellation()
                    repeat.cancel()
                }
            }
            .clickable(role = Role.Button, onClickLabel = label) { if (!held[0]) step() }
            .semantics { contentDescription = label },
        contentAlignment = Alignment.Center,
    ) {
        Icon(icon, contentDescription = null, tint = Paper, modifier = Modifier.size(18.dp))
    }
}

// ── Artists and playlists to build around ───────────────────────────────────────────────────────

@Composable
private fun Picker(state: MadeForYouUiState, vm: MadeForYouViewModel) {
    Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.55f)).clickable(interactionSource = remember { MutableInteractionSource() }, indication = null, onClickLabel = "Close", onClick = vm::closePicker))
    Box(Modifier.fillMaxSize().statusBarsPadding().imePadding(), contentAlignment = Alignment.BottomCenter) {
        Column(
            Modifier.fillMaxWidth().fillMaxHeight(0.86f).clip(RoundedCornerShape(topStart = 32.dp, topEnd = 32.dp)).background(Sheet)
                .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) { }.navigationBarsPadding(),
        ) {
            Box(Modifier.padding(top = 10.dp, bottom = 14.dp).align(Alignment.CenterHorizontally).size(width = 40.dp, height = 4.dp).clip(CircleShape).background(paper(0.3f)))
            Row(
                Modifier.padding(horizontal = 20.dp).fillMaxWidth().height(54.dp).clip(RoundedCornerShape(27.dp)).background(paper(0.09f)).padding(horizontal = 18.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(Icons.Filled.Search, contentDescription = null, tint = Soft, modifier = Modifier.size(20.dp))
                val style = MaterialTheme.typography.bodyLarge.copy(fontSize = 17.sp)
                val hint = if (state.tab == 0) "Any artist" else "One of your playlists"
                BasicTextField(
                    value = state.query, onValueChange = vm::setQuery, singleLine = true, textStyle = style.copy(color = Paper), cursorBrush = SolidColor(Paper),
                    keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Words, imeAction = ImeAction.Search),
                    modifier = Modifier.weight(1f).padding(start = 12.dp).semantics { contentDescription = hint },
                    decorationBox = { inner ->
                        Box {
                            if (state.query.isEmpty()) Text(hint, style = style, color = paper(0.5f))
                            inner()
                        }
                    },
                )
            }
            Row(Modifier.padding(start = 24.dp, top = 18.dp, bottom = 6.dp), horizontalArrangement = Arrangement.spacedBy(22.dp)) {
                listOf("Artists", "Your playlists").forEachIndexed { i, name ->
                    val on = state.tab == i
                    Column(Modifier.clickable(interactionSource = remember { MutableInteractionSource() }, indication = null, role = Role.Tab) { vm.setTab(i) }.semantics { selected = on }.heightIn(min = 44.dp), verticalArrangement = Arrangement.Center) {
                        Text(name, style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold, fontSize = 17.sp), color = if (on) Paper else paper(0.5f))
                        Box(Modifier.padding(top = 6.dp).height(2.dp).width(24.dp).background(if (on) Paper else Color.Transparent))
                    }
                }
            }
            LazyColumn(Modifier.weight(1f), contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)) {
                state.typed?.let { t -> item(key = "typed") { PickRow(t, on = state.around.any { it.key == t.key }) { vm.toggle(t) } } }
                items(state.rows, key = { it.key }) { s -> PickRow(s, on = state.around.any { it.key == s.key }) { vm.toggle(s) } }
                if (state.rows.isEmpty() && state.typed == null) {
                    item { Text(if (state.tab == 0) "No artists here yet." else "No playlists by that name.", style = MaterialTheme.typography.bodyMedium, color = Soft, modifier = Modifier.padding(16.dp)) }
                }
            }
            Box(Modifier.padding(start = 20.dp, end = 20.dp, top = 10.dp, bottom = 18.dp)) { Cta("Done", onClick = vm::closePicker) }
        }
    }
}

@Composable
private fun PickRow(source: Source, on: Boolean, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().height(68.dp).clip(RoundedCornerShape(16.dp)).clickable(role = Role.Checkbox, onClick = onClick).semantics { selected = on }.padding(horizontal = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        SourceImage(source, 50.dp)
        Column(Modifier.weight(1f).padding(horizontal = 14.dp)) {
            Text(source.name, style = MaterialTheme.typography.titleSmall.copy(fontSize = 16.sp), color = Paper, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (source.sub.isNotBlank()) Text(source.sub, style = MaterialTheme.typography.bodySmall, color = paper(0.66f), maxLines = 1)
        }
        Box(Modifier.size(28.dp).clip(CircleShape).background(if (on) Paper else Color.Transparent).border(2.dp, if (on) Paper else paper(0.32f), CircleShape), contentAlignment = Alignment.Center) {
            if (on) Icon(Icons.Filled.Check, contentDescription = null, tint = Ink, modifier = Modifier.size(16.dp))
        }
    }
}

/** An artist as a circle, a playlist as a rounded square; with no picture, its first letter. */
@Composable
private fun SourceImage(source: Source, size: Dp, modifier: Modifier = Modifier) {
    val shape = if (source.playlistId == null) CircleShape else RoundedCornerShape(size / 6)
    Box(modifier.size(size).clip(shape).background(paper(0.14f)), contentAlignment = Alignment.Center) {
        if (source.image != null) AsyncImage(model = source.image, contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
        else Text(source.name.take(1).uppercase(), style = MaterialTheme.typography.titleSmall.copy(fontSize = (size.value * 0.4f).sp), color = Paper)
    }
}

// ── Making it ───────────────────────────────────────────────────────────────────────────────────

/**
 * The playlist being made, as it happens: what is being thought is written out, each song drops onto the pile the
 * moment it is chosen and holds up, and a slot fills for it. Round 4 of the 2026-12-08 mockups.
 */
@Composable
private fun Making(state: MadeForYouUiState) {
    val making = state.making
    val landed = making.pile
    val count = making.count
    // What was thought arrives in bursts; it is written out at a reader's pace, faster when it falls behind.
    val target by rememberUpdatedState(making.thinking.length)
    var written by remember { mutableIntStateOf(0) }
    LaunchedEffect(Unit) {
        while (true) {
            val behind = target - written
            written = if (behind > 0) written + (behind / 40).coerceIn(1, 6) else target
            delay(22)
        }
    }
    val (before, now) = thoughts(making.thinking.take(written.coerceIn(0, making.thinking.length)))
    val blink by rememberInfiniteTransition(label = "caret").animateFloat(1f, 0f, infiniteRepeatable(tween(520, easing = LinearEasing), RepeatMode.Reverse), label = "blink")
    val phase = when {
        making.refilling -> "Swapping a few"
        landed.isEmpty() -> "Reading your Stash"
        else -> "Choosing"
    }

    Column(Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding()) {
        Column(Modifier.fillMaxWidth().padding(start = 24.dp, end = 24.dp, top = 66.dp)) {
            BotKick(phase, Modifier.semantics { heading() }, mood = if (count > 0 && landed.size >= count) BotMood.Done else BotMood.Thinking, size = 44.dp)
            Text(before, style = MaterialTheme.typography.bodyMedium.copy(fontSize = 14.sp, lineHeight = 20.sp), color = paper(0.5f), maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 12.dp).height(20.dp))
            Text(
                buildAnnotatedString {
                    append(now)
                    withStyle(SpanStyle(color = Paper.copy(alpha = if (blink > 0.5f) 1f else 0f), fontWeight = FontWeight.Light)) { append(" |") }
                },
                style = MaterialTheme.typography.headlineSmall.copy(fontWeight = FontWeight.SemiBold, fontSize = 23.sp, lineHeight = 31.sp, letterSpacing = (-0.3).sp),
                color = Paper, maxLines = 3, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 6.dp).height(93.dp).fillMaxWidth(),
            )
        }

        BoxWithConstraints(Modifier.fillMaxWidth().weight(1f).padding(top = 8.dp), contentAlignment = Alignment.Center) {
            val side = minOf(216.dp, maxHeight - 34.dp, maxWidth - 150.dp).coerceAtLeast(120.dp)
            // What it starts from, until the first song lands.
            val seeds = state.read?.covers.orEmpty().take(3)
            val seedAlpha by animateFloatAsState(if (landed.isEmpty()) 1f else 0f, tween(500), label = "seeds")
            if (seedAlpha > 0f) {
                val small = side * 0.66f
                seeds.getOrNull(1)?.let { Seed(it, small, Modifier.offset(x = -small * 0.5f).graphicsLayer { alpha = seedAlpha; rotationZ = -9f }) }
                seeds.getOrNull(2)?.let { Seed(it, small, Modifier.offset(x = small * 0.5f).graphicsLayer { alpha = seedAlpha; rotationZ = 8f }) }
                seeds.getOrNull(0)?.let { Seed(it, small, Modifier.offset(y = (-6).dp).graphicsLayer { alpha = seedAlpha }) }
            }
            val from = (landed.size - PILE).coerceAtLeast(0)
            for (i in from until landed.size) {
                val pick = landed[i]
                key(pick.key) { Dropped(pick.art, side, i) }
            }
            // The next few, unseen, so their covers are loaded by the time they drop.
            making.next.forEach { pick -> key("next:" + pick.key) { Sleeve(pick.art, side, Modifier.graphicsLayer { alpha = 0f }, corner = 12.dp) } }
        }

        Column(Modifier.fillMaxWidth().padding(horizontal = 28.dp).height(78.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            val last = landed.lastOrNull()
            if (last == null) {
                Text("Starting from what you play most", style = MaterialTheme.typography.bodySmall.copy(fontSize = 13.sp), color = paper(0.6f), modifier = Modifier.padding(top = 6.dp))
            } else {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(last.title, style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold, fontSize = 20.sp, lineHeight = 26.sp), color = Paper, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
                    if (last.isNew) {
                        Text(
                            "NEW", style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold, fontSize = 10.sp, letterSpacing = 1.sp), color = Paper,
                            modifier = Modifier.padding(start = 8.dp).border(1.dp, paper(0.5f), RoundedCornerShape(10.dp)).padding(horizontal = 8.dp, vertical = 3.dp),
                        )
                    }
                }
                Text(last.artist, style = MaterialTheme.typography.bodyMedium.copy(fontSize = 14.sp, lineHeight = 20.sp), color = paper(0.78f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(last.why, style = MaterialTheme.typography.bodySmall.copy(fontSize = 13.sp, lineHeight = 20.sp), color = paper(0.6f), maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }

        Column(Modifier.fillMaxWidth().padding(start = 24.dp, end = 24.dp, top = 18.dp, bottom = 26.dp)) {
            val got = landed.size.coerceAtMost(count)
            val fresh = landed.take(count).count { it.isNew }
            Row(Modifier.fillMaxWidth().padding(bottom = 12.dp).semantics(mergeDescendants = true) {}, verticalAlignment = Alignment.Bottom) {
                Text("$got of $count", style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold, fontSize = 17.sp), color = Paper)
                Spacer(Modifier.weight(1f))
                if (fresh > 0) Text("$fresh new to you", style = MaterialTheme.typography.bodySmall.copy(fontSize = 13.sp), color = Soft)
            }
            // One slot a song, filled as each is chosen.
            for (row in 0 until (count + SLOTS_ACROSS - 1) / SLOTS_ACROSS) {
                Row(Modifier.fillMaxWidth().padding(bottom = 5.dp), horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                    for (col in 0 until SLOTS_ACROSS) {
                        val i = row * SLOTS_ACROSS + col
                        Box(Modifier.weight(1f).aspectRatio(1f).clip(RoundedCornerShape(5.dp)).background(if (i < count) paper(0.09f) else Color.Transparent)) {
                            if (i < got) Slot(landed[i].art)
                        }
                    }
                }
            }
        }
    }
}

/** Covers on the pile at once: the ones under these are hidden anyway. */
private const val PILE = 6
private const val SLOTS_ACROSS = 11
private val TILT = listOf(-7f, 6f, -3f, 9f, 0f, -10f, 4f)
private val NUDGE_X = listOf(-10, 12, 4, -6, 0, 14, -14)
private val NUDGE_Y = listOf(6, -4, 8, 0, -8, 4, 2)

/** One chosen record, dropping onto the pile from above and settling a little askew. */
@Composable
private fun Dropped(model: String?, size: Dp, index: Int) {
    val fall = remember { Animatable(0f) }
    LaunchedEffect(Unit) { fall.animateTo(1f, tween(480, easing = FastOutSlowInEasing)) }
    val tilt = TILT[index % TILT.size]
    Sleeve(
        model, size,
        Modifier.graphicsLayer {
            val left = 1f - fall.value
            alpha = fall.value.coerceIn(0f, 1f)
            translationX = NUDGE_X[index % NUDGE_X.size].dp.toPx()
            translationY = NUDGE_Y[index % NUDGE_Y.size].dp.toPx() - 110.dp.toPx() * left
            rotationZ = tilt * (1f + 1.4f * left)
            scaleX = 1f + 0.1f * left
            scaleY = 1f + 0.1f * left
        },
        corner = 12.dp,
    )
}

/** One of the covers the making starts from, dimmed so the chosen ones read as the event. */
@Composable
private fun Seed(model: String, size: Dp, modifier: Modifier) {
    val shape = RoundedCornerShape(12.dp)
    Box(modifier.shadow(18.dp, shape).size(size).clip(shape).background(Color(0xFF1B1B24))) {
        AsyncImage(model = model, contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
        Box(Modifier.fillMaxSize().background(Ink.copy(alpha = 0.5f)))
    }
}

/** A slot's cover, popping in. */
@Composable
private fun Slot(model: String?) {
    val context = LocalContext.current
    val pop = remember { Animatable(0f) }
    LaunchedEffect(Unit) { pop.animateTo(1f, tween(300)) }
    val request = remember(context, model) { ImageRequest.Builder(context).data(model).size(96).build() }
    Box(Modifier.fillMaxSize().graphicsLayer { alpha = pop.value; scaleX = 0.5f + 0.5f * pop.value; scaleY = 0.5f + 0.5f * pop.value }.background(Color(0xFF2A2A36))) {
        if (model != null) AsyncImage(model = request, contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
    }
}

private val MARKS = Regex("[*#`_>]+")
private val THOUGHT_ENDS = Regex("(?<=[.!?])\\s+|\\s*\\n+\\s*")

/**
 * The thought before the current one, and the current one, out of everything thought so far. A thought is a
 * sentence or a line; one too long for the screen shows its end, since that is where the writing is.
 */
internal fun thoughts(text: String): Pair<String, String> {
    val all = text.takeLast(900).replace(MARKS, "")
    val parts = all.split(THOUGHT_ENDS).map(String::trim).filter(String::isNotEmpty)
    val now = parts.lastOrNull().orEmpty()
    val shown = if (now.length <= LONG_THOUGHT) now else "…" + now.takeLast(LONG_THOUGHT).substringAfter(' ')
    return parts.getOrNull(parts.size - 2).orEmpty() to shown
}

private const val LONG_THOUGHT = 110

// ── The playlist ────────────────────────────────────────────────────────────────────────────────

@Composable
private fun Playlist(state: MadeForYouUiState, vm: MadeForYouViewModel, onOpenHome: () -> Unit) {
    val version = state.version ?: return
    Box(Modifier.fillMaxSize()) {
        LazyColumn(Modifier.fillMaxSize().statusBarsPadding(), contentPadding = PaddingValues(bottom = 190.dp)) {
            item(key = "head") { Head(state, version, vm, onOpenHome) }
            items(version.picks, key = { it.key }) { pick ->
                SongRow(pick, onPlay = { vm.play(from = pick) }, onDrop = { vm.drop(pick) }, modifier = Modifier.animateItem())
            }
        }
        Column(
            Modifier.align(Alignment.BottomCenter).fillMaxWidth().background(Brush.verticalGradient(0f to Color.Transparent, 0.38f to Ink.copy(alpha = 0.92f), 1f to Ink))
                .imePadding().navigationBarsPadding().padding(start = 16.dp, end = 16.dp, top = 46.dp, bottom = 14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            if (state.free) {
                // Changing a playlist is a supporter's: one quiet row says so, and opens what supporting adds.
                Row(Modifier.fillMaxWidth().heightIn(min = 64.dp).clip(RoundedCornerShape(32.dp)).background(Color(0xFF26262E)).padding(start = 20.dp, end = 10.dp, top = 10.dp, bottom = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("Want it longer, or slower?", style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.SemiBold, fontSize = 15.sp), color = Paper)
                        Text("Supporters can ask for changes.", style = MaterialTheme.typography.bodySmall.copy(fontSize = 13.sp), color = Soft)
                    }
                    Box(Modifier.padding(start = 12.dp).height(44.dp).clip(RoundedCornerShape(22.dp)).background(Paper).clickable(role = Role.Button, onClick = vm::seeChange).padding(horizontal = 20.dp), contentAlignment = Alignment.Center) {
                        Text("See how", style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.Bold, fontSize = 15.sp), color = Ink)
                    }
                }
                return@Column
            }
            Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                CHANGES.forEach { c ->
                    Box(Modifier.height(44.dp).clip(RoundedCornerShape(22.dp)).background(Color(0xFF26262E)).clickable(enabled = !state.changing, role = Role.Button) { vm.change(c) }.padding(horizontal = 16.dp), contentAlignment = Alignment.Center) {
                        Text(c, style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold, fontSize = 14.sp), color = Paper, maxLines = 1)
                    }
                }
            }
            Row(Modifier.fillMaxWidth().height(58.dp).clip(RoundedCornerShape(29.dp)).background(Color(0xFF26262E)).padding(start = 20.dp, end = 7.dp), verticalAlignment = Alignment.CenterVertically) {
                val style = MaterialTheme.typography.bodyLarge
                BasicTextField(
                    value = state.draft, onValueChange = vm::setDraft, singleLine = true, enabled = !state.changing, textStyle = style.copy(color = Paper), cursorBrush = SolidColor(Paper),
                    keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences, imeAction = ImeAction.Send),
                    keyboardActions = KeyboardActions(onSend = { vm.change(state.draft) }),
                    modifier = Modifier.weight(1f).semantics { contentDescription = "Ask Stash Bot for a change" },
                    decorationBox = { inner ->
                        Box {
                            if (state.draft.isEmpty()) Text(if (state.changing) "Changing it…" else "Ask Opus for a change", style = style, color = paper(0.62f))
                            inner()
                        }
                    },
                )
                Box(
                    Modifier.size(44.dp).clip(CircleShape).background(Paper).clickable(enabled = !state.changing && state.draft.isNotBlank(), role = Role.Button) { vm.change(state.draft) }
                        .semantics { contentDescription = "Send" },
                    contentAlignment = Alignment.Center,
                ) {
                    if (state.changing) CircularProgressIndicator(Modifier.size(18.dp), color = Ink, strokeWidth = 2.dp)
                    else Icon(Icons.AutoMirrored.Filled.ArrowForward, contentDescription = null, tint = Ink, modifier = Modifier.size(20.dp))
                }
            }
        }
    }
}

@Composable
private fun Head(state: MadeForYouUiState, version: Version, vm: MadeForYouViewModel, onOpenHome: () -> Unit) {
    val covers = version.picks.mapNotNull { it.art }.distinct()
    Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
        // A stack of its records: the first three covers, the first on top.
        Box(Modifier.padding(top = 64.dp).size(width = 310.dp, height = 232.dp)) {
            Sleeve(covers.getOrNull(1), 156.dp, Modifier.offset(x = 0.dp, y = 40.dp).rotate(-9f))
            Sleeve(covers.getOrNull(2), 156.dp, Modifier.offset(x = 154.dp, y = 40.dp).rotate(8f))
            Sleeve(covers.getOrNull(0), 208.dp, Modifier.offset(x = 51.dp, y = 12.dp))
        }
        Text(
            version.name, style = MaterialTheme.typography.headlineLarge.copy(fontWeight = FontWeight.Bold, fontSize = 34.sp, lineHeight = 38.sp, letterSpacing = (-0.9).sp),
            color = Paper, textAlign = TextAlign.Center, modifier = Modifier.padding(start = 24.dp, end = 24.dp, top = 22.dp).semantics { heading() },
        )
        val fresh = version.picks.count { it.isNew }
        Text(
            listOfNotNull(MadeForYouViewModel.songs(version.picks.size), span(version.picks.size), "$fresh new to you".takeIf { fresh > 0 }).joinToString(" · "),
            style = MaterialTheme.typography.bodyMedium, color = paper(0.74f), modifier = Modifier.padding(top = 8.dp),
        )
        if (version.note.isNotBlank()) {
            Text(version.note, style = MaterialTheme.typography.bodyLarge.copy(fontSize = 16.sp, lineHeight = 25.sp), color = paper(0.9f), modifier = Modifier.fillMaxWidth().padding(start = 28.dp, end = 28.dp, top = 22.dp))
            if (!state.madeFree) Kick("Claude Opus 5.5", Modifier.fillMaxWidth().padding(start = 28.dp, top = 10.dp))
        }
        Row(Modifier.padding(top = 26.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(18.dp)) {
            Ghost(if (state.saved) Icons.Filled.Check else Icons.Filled.Add, if (state.saved) "Saved" else "Save", filled = state.saved, busy = state.saving, onClick = vm::keep)
            Box(
                Modifier.shadow(18.dp, CircleShape).size(72.dp).clip(CircleShape).background(Paper).clickable(role = Role.Button) { vm.play() }.semantics { contentDescription = "Play" },
                contentAlignment = Alignment.Center,
            ) { Icon(Icons.Filled.PlayArrow, contentDescription = null, tint = Ink, modifier = Modifier.size(36.dp)) }
            Ghost(Icons.Filled.Shuffle, "Shuffle", filled = false, busy = false) { vm.play(shuffled = true) }
        }
        Row(Modifier.padding(top = 14.dp).heightIn(min = 22.dp), verticalAlignment = Alignment.CenterVertically) {
            if (state.saved) {
                Text("On Home and in your Library. ", style = MaterialTheme.typography.bodySmall, color = Soft)
                Text(
                    "Show me", style = MaterialTheme.typography.bodySmall.copy(fontWeight = FontWeight.SemiBold), color = Paper,
                    modifier = Modifier.clickable(role = Role.Button, onClick = onOpenHome).padding(vertical = 12.dp),
                )
            } else if (state.saving) {
                Text("Saving to your Library", style = MaterialTheme.typography.bodySmall, color = Soft)
            }
        }
        if (version.did.isNotBlank()) {
            Row(Modifier.fillMaxWidth().padding(start = 28.dp, end = 16.dp, bottom = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(version.did, style = MaterialTheme.typography.bodySmall.copy(lineHeight = 18.sp), color = paper(0.86f), modifier = Modifier.weight(1f))
                if (state.at > 0) {
                    Text(
                        "Undo", style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold), color = Paper,
                        modifier = Modifier.clip(RoundedCornerShape(22.dp)).clickable(role = Role.Button, onClick = vm::undo).padding(horizontal = 14.dp, vertical = 13.dp),
                    )
                }
            }
        }
        Spacer(Modifier.height(6.dp))
    }
}

@Composable
private fun Ghost(icon: ImageVector, label: String, filled: Boolean, busy: Boolean, onClick: () -> Unit) {
    Row(
        Modifier.size(width = 116.dp, height = 50.dp).clip(RoundedCornerShape(25.dp)).background(if (filled) Paper else paper(0.14f)).clickable(enabled = !busy, role = Role.Button, onClick = onClick),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.Center,
    ) {
        val ink = if (filled) Ink else Paper
        if (busy) CircularProgressIndicator(Modifier.size(18.dp), color = ink, strokeWidth = 2.dp)
        else Icon(icon, contentDescription = null, tint = ink, modifier = Modifier.size(18.dp))
        Text(label, style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold, fontSize = 15.sp), color = ink, modifier = Modifier.padding(start = 8.dp))
    }
}

@Composable
private fun SongRow(pick: Pick, onPlay: () -> Unit, onDrop: () -> Unit, modifier: Modifier = Modifier) {
    Row(modifier.fillMaxWidth().heightIn(min = 66.dp).clickable(onClick = onPlay).padding(start = 20.dp, end = 6.dp, top = 7.dp, bottom = 7.dp), verticalAlignment = Alignment.CenterVertically) {
        Sleeve(pick.art, 48.dp, corner = 6.dp, flat = true)
        Column(Modifier.weight(1f).padding(horizontal = 14.dp)) {
            Text(pick.title, style = MaterialTheme.typography.titleSmall.copy(fontSize = 16.sp), color = Paper, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(pick.artist, style = MaterialTheme.typography.bodySmall.copy(fontSize = 13.sp), color = paper(0.7f), maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (pick.why.isNotBlank()) Text(pick.why, style = MaterialTheme.typography.bodySmall.copy(fontSize = 12.5.sp), color = paper(0.6f), maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        if (pick.isNew) {
            Text(
                "NEW", style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold, fontSize = 10.sp, letterSpacing = 1.sp), color = Paper,
                modifier = Modifier.border(1.dp, paper(0.5f), RoundedCornerShape(10.dp)).padding(horizontal = 8.dp, vertical = 3.dp).semantics { stateDescription = "New to you" },
            )
        }
        Box(Modifier.size(48.dp).clip(CircleShape).clickable(role = Role.Button, onClick = onDrop).semantics { contentDescription = "Take out ${pick.title}" }, contentAlignment = Alignment.Center) {
            Icon(Icons.Filled.Close, contentDescription = null, tint = paper(0.6f), modifier = Modifier.size(18.dp))
        }
    }
}

// ── Shared pieces ───────────────────────────────────────────────────────────────────────────────

/** A cover as a record sleeve: square, slightly rounded, with a shadow unless [flat]. */
@Composable
private fun Sleeve(model: String?, size: Dp, modifier: Modifier = Modifier, corner: Dp = 10.dp, flat: Boolean = false) {
    val shape = RoundedCornerShape(corner)
    Box(modifier.then(if (flat) Modifier else Modifier.shadow(if (size > 100.dp) 22.dp else 8.dp, shape)).size(size).clip(shape).background(Color(0xFF1B1B24))) {
        if (model != null) AsyncImage(model = model, contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
    }
}

@Composable
private fun huge(): TextStyle = MaterialTheme.typography.headlineLarge.copy(fontWeight = FontWeight.Bold, fontSize = 42.sp, lineHeight = 44.sp, letterSpacing = (-1.3).sp)

@Composable
private fun Kick(text: String, modifier: Modifier = Modifier) {
    Text(text.uppercase(), style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold, fontSize = 11.sp, letterSpacing = 2.2.sp), color = Soft, modifier = modifier)
}

/** The kicker with Stash Bot's face beside it, in the colour of the album playing. The text beside it says the name, so the face is decoration. */
@Composable
private fun BotKick(text: String, modifier: Modifier = Modifier, mood: BotMood = BotMood.Idle, size: Dp = 52.dp) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
        StashBotFace(mood = mood, size = size)
        Kick(text, modifier)
    }
}

@Composable
private fun Cta(label: String, enabled: Boolean = true, busy: Boolean = false, onClick: () -> Unit) {
    Box(
        Modifier.fillMaxWidth().height(60.dp).clip(RoundedCornerShape(30.dp)).background(if (enabled) Paper else paper(0.3f)).clickable(enabled = enabled && !busy, role = Role.Button, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        if (busy) CircularProgressIndicator(Modifier.size(20.dp), color = Ink, strokeWidth = 2.dp)
        else Text(label, style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold, fontSize = 18.sp), color = Ink)
    }
}

@Composable
private fun TextLink(label: String, onClick: () -> Unit) {
    Box(Modifier.fillMaxWidth().height(52.dp).clip(RoundedCornerShape(26.dp)).clickable(role = Role.Button, onClick = onClick), contentAlignment = Alignment.Center) {
        Text(label, style = MaterialTheme.typography.titleSmall, color = paper(0.86f))
    }
}

@Composable
private fun Field(value: String, onChange: (String) -> Unit, hint: String, keyboard: KeyboardOptions, onDone: () -> Unit) {
    val style: TextStyle = MaterialTheme.typography.bodyLarge
    BasicTextField(
        value = value, onValueChange = onChange, singleLine = true, textStyle = style.copy(color = Paper), cursorBrush = SolidColor(Paper),
        keyboardOptions = keyboard, keyboardActions = KeyboardActions(onDone = { onDone() }),
        modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(18.dp)).background(paper(0.12f)).padding(horizontal = 18.dp, vertical = 18.dp).semantics { contentDescription = hint },
        decorationBox = { inner ->
            Box {
                if (value.isEmpty()) Text(hint, style = style, color = paper(0.6f))
                inner()
            }
        },
    )
}

@Composable
private fun IconBtn(icon: ImageVector, label: String, onClick: () -> Unit) {
    Box(Modifier.size(48.dp).clip(CircleShape).clickable(role = Role.Button, onClick = onClick).semantics { contentDescription = label }, contentAlignment = Alignment.Center) {
        Icon(icon, contentDescription = null, tint = Paper, modifier = Modifier.size(24.dp))
    }
}

private fun count(n: Int?): String = "%,d".format(n ?: 0)

/** About how long [songs] songs run, at a little under four minutes each. */
private fun span(songs: Int): String {
    val m = (songs * 3.7f).toInt()
    return if (m >= 60) "${m / 60} h ${"%02d".format(m % 60)}" else "$m min"
}
