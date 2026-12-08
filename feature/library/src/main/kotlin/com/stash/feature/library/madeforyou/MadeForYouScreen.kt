package com.stash.feature.library.madeforyou

import android.os.Build
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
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
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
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
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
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
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil3.compose.AsyncImage
import coil3.request.ImageRequest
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
    val back = {
        when {
            state.picking -> viewModel.closePicker()
            state.claim != null -> viewModel.closeClaim()
            inner -> viewModel.backToAsk()
            else -> onBack()
        }
    }
    BackHandler(enabled = state.picking || state.claim != null || inner, onBack = back)
    LaunchedEffect(state.message) { if (state.message != null) { delay(6_000); viewModel.dismissMessage() } }

    Box(Modifier.fillMaxSize().clipToBounds().background(Ink)) {
        val covers = if (state.stage == Stage.Result) state.version?.picks.orEmpty().mapNotNull { it.art }.distinct().take(2) else state.read?.covers.orEmpty().take(3)
        Backdrop(covers)
        AnimatedContent(
            targetState = state.stage, label = "stage", modifier = Modifier.fillMaxSize(),
            transitionSpec = { fadeIn(tween(260)) togetherWith fadeOut(tween(180)) },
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
            IconBtn(Icons.AutoMirrored.Filled.ArrowBack, "Back", onClick = back)
            Spacer(Modifier.weight(1f))
            state.allowance?.takeIf { state.stage == Stage.Ask || state.stage == Stage.Result }?.let { a ->
                val words = if (state.stage == Stage.Ask) "${a.left} left this month" else "${a.left} left"
                Text(words, style = MaterialTheme.typography.bodySmall, color = Soft, modifier = Modifier.semantics { contentDescription = "${a.left} playlists left this month" })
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
    val request = remember(context, model) { ImageRequest.Builder(context).data(model).size(160).build() }
    // The image's own alpha, not a layer's: a layer would cut the blur off at the image's edge.
    AsyncImage(model = request, contentDescription = null, contentScale = ContentScale.Crop, alpha = alpha, modifier = modifier.blur(72.dp, BlurredEdgeTreatment.Unbounded))
}

// ── Not a supporter yet ─────────────────────────────────────────────────────────────────────────

@Composable
private fun Offer(state: MadeForYouUiState, vm: MadeForYouViewModel) {
    val uri = LocalUriHandler.current
    val claim = state.claim
    Column(Modifier.fillMaxSize().statusBarsPadding().imePadding().verticalScroll(rememberScrollState()).padding(start = 24.dp, end = 24.dp, top = 76.dp)) {
        Kick("For supporters · Claude Opus 5.5")
        Text("Playlists made from how you listen", style = huge(), color = Paper, modifier = Modifier.padding(top = 14.dp).semantics { heading() })
        Text(
            "Say what you want to hear, or let it choose. Opus reads your likes, plays, skips and playlists, builds from them, and finds new songs that fit.",
            style = MaterialTheme.typography.bodyLarge.copy(lineHeight = 25.sp), color = paper(0.9f), modifier = Modifier.padding(top = 16.dp),
        )
        Text("Supporters get about 40 playlists a month.", style = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.SemiBold), color = Paper, modifier = Modifier.padding(top = 14.dp))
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
            Kick("Claude Opus 5.5 · your Stash")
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
                "About ${span(state.count)} · curated by Claude Opus 5.5", style = MaterialTheme.typography.bodySmall, color = Soft,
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

@Composable
private fun Making(state: MadeForYouUiState) {
    val read = state.read
    val lines = listOf(
        "Reading ${count(read?.liked)} likes",
        "Reading ${count(read?.plays)} plays and what you skipped",
        "Looking at your playlists",
        "Finding songs that fit",
        "Checking each one plays",
    )
    val covers = read?.covers.orEmpty().take(5)
    val turn by rememberInfiniteTransition(label = "pile").animateFloat(0f, 1f, infiniteRepeatable(tween(3_000, easing = LinearEasing), RepeatMode.Restart), label = "t")
    Column(Modifier.fillMaxSize().statusBarsPadding().padding(horizontal = 32.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Spacer(Modifier.weight(0.8f))
        Box(Modifier.size(260.dp), contentAlignment = Alignment.Center) {
            val tilts = listOf(-9f, 7f, -4f, 10f, 0f)
            covers.forEachIndexed { i, cover ->
                // Each record drops in, rests, and lifts away, one after another.
                val phase = (turn + 1f - i * 0.2f) % 1f
                val seen = when { phase < 0.16f -> phase / 0.16f; phase < 0.72f -> 1f; else -> 1f - (phase - 0.72f) / 0.28f }
                val drop = when { phase < 0.16f -> -70f * (1f - phase / 0.16f); phase < 0.72f -> 0f; else -> 26f * (phase - 0.72f) / 0.28f }
                Sleeve(cover, 200.dp, Modifier.graphicsLayer { alpha = seen; translationY = drop.dp.toPx(); rotationZ = tilts[i % tilts.size] }, corner = 12.dp)
            }
        }
        Spacer(Modifier.height(36.dp))
        Kick("Claude Opus 5.5")
        Text(
            "Pulling records for you", style = MaterialTheme.typography.headlineSmall.copy(fontWeight = FontWeight.Bold, fontSize = 26.sp), color = Paper,
            textAlign = TextAlign.Center, modifier = Modifier.padding(top = 12.dp).semantics { heading() },
        )
        AnimatedContent(targetState = lines[state.step.coerceIn(0, lines.lastIndex)], label = "line", transitionSpec = { fadeIn(tween(300)) togetherWith fadeOut(tween(200)) }) { line ->
            Text(line, style = MaterialTheme.typography.bodyLarge.copy(fontSize = 15.sp), color = paper(0.78f), textAlign = TextAlign.Center, modifier = Modifier.padding(top = 10.dp).fillMaxWidth())
        }
        Spacer(Modifier.weight(1f))
    }
}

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
                    modifier = Modifier.weight(1f).semantics { contentDescription = "Ask Opus for a change" },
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
            Kick("Claude Opus 5.5", Modifier.fillMaxWidth().padding(start = 28.dp, top = 10.dp))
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
            } else if (version.did.isBlank() && state.at == 0) {
                Text("Not saved yet", style = MaterialTheme.typography.bodySmall, color = Soft)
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
