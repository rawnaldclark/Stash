package com.stash.feature.library.madeforyou

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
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
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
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
import com.stash.core.data.madeforyou.Allowance
import com.stash.core.data.madeforyou.ListeningSummary
import com.stash.core.data.madeforyou.Pick
import com.stash.core.data.madeforyou.Version
import com.stash.core.ui.theme.StashTheme
import java.text.NumberFormat

private const val KOFI = "https://ko-fi.com/rawnald"
private val Violet = Color(0xFF8B5CF6)
/** The page's ink: white on the dark theme, near-black on the light one. Buttons and hairlines are drawn in it. */
private val Ink: Color @Composable get() = MaterialTheme.colorScheme.onBackground
private val Paper: Color @Composable get() = MaterialTheme.colorScheme.background
private val Hairline: Color @Composable get() = Ink.copy(alpha = 0.10f)
private val Glass: Color @Composable get() = Ink.copy(alpha = 0.06f)

/**
 * "Made for you": a supporter says what they want to hear, and Stash has a playlist made from their listening.
 * The design is the combined mockup the owner picked on 2026-12-03 (ask in a sentence, start from a tile or an
 * artist, then change the result by saying so).
 */
@Composable
fun MadeForYouScreen(onBack: () -> Unit, viewModel: MadeForYouViewModel = hiltViewModel()) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    // From the result or the building screen, back returns to what was asked before it leaves.
    val inner = state.stage == Stage.Result || state.stage == Stage.Building
    BackHandler(enabled = inner || state.claim != null) { if (state.claim != null) viewModel.closeClaim() else viewModel.backToAsk() }

    Box(
        Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .background(Brush.verticalGradient(0f to Violet.copy(alpha = 0.22f), 0.45f to Color.Transparent)),
    ) {
        Column(Modifier.fillMaxSize().statusBarsPadding()) {
            TopBar(
                allowance = state.allowance.takeIf { state.stage != Stage.Offer && state.stage != Stage.First },
                onBack = { if (state.claim != null) viewModel.closeClaim() else if (inner) viewModel.backToAsk() else onBack() },
            )
            AnimatedContent(targetState = state.stage, label = "stage", modifier = Modifier.weight(1f)) { stage ->
                when (stage) {
                    Stage.Loading -> Box(Modifier.fillMaxSize())
                    Stage.Offer -> Offer(state, viewModel)
                    Stage.First -> First(onGotIt = viewModel::gotIt, onNotNow = onBack)
                    Stage.Ask -> Ask(state, viewModel)
                    Stage.Building -> Building(state)
                    Stage.Result -> Result(state, viewModel)
                }
            }
        }
    }
}

@Composable
private fun TopBar(allowance: Allowance?, onBack: () -> Unit) {
    Row(Modifier.fillMaxWidth().height(56.dp).padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        RoundIcon(Icons.AutoMirrored.Filled.ArrowBack, "Back", size = 44.dp, plain = true, onClick = onBack)
        Eyebrow("Made for you", Modifier.padding(start = 8.dp).weight(1f))
        if (allowance != null && allowance.of > 0) {
            Row(
                Modifier
                    .padding(end = 12.dp)
                    .clip(RoundedCornerShape(18.dp))
                    .background(Glass)
                    .border(1.dp, Hairline, RoundedCornerShape(18.dp))
                    .padding(horizontal = 12.dp, vertical = 8.dp)
                    .semantics { contentDescription = "${allowance.left} playlists left this month" },
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(Modifier.width(34.dp).height(4.dp).clip(CircleShape).background(Ink.copy(alpha = 0.16f))) {
                    Box(Modifier.fillMaxWidth((allowance.left.toFloat() / allowance.of).coerceIn(0f, 1f)).height(4.dp).background(Violet))
                }
                Text("${allowance.left} left", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onBackground, modifier = Modifier.padding(start = 8.dp))
            }
        }
    }
}

// ── Not a supporter yet ─────────────────────────────────────────────────────────────────────────

@Composable
private fun Offer(state: MadeForYouUiState, vm: MadeForYouViewModel) {
    val uri = LocalUriHandler.current
    val claim = state.claim
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).imePadding().padding(horizontal = 24.dp)) {
        CoverWall(state.read)
        Eyebrow("For supporters", Modifier.padding(top = 28.dp))
        Text(
            "Playlists made from how you listen",
            style = MaterialTheme.typography.headlineLarge.copy(fontWeight = FontWeight.Bold),
            color = MaterialTheme.colorScheme.onBackground,
            modifier = Modifier.padding(top = 10.dp),
        )
        Text(
            "Say what you want to hear. Stash builds it from your likes, plays and skips, and finds new songs that fit.",
            style = MaterialTheme.typography.bodyLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(top = 12.dp),
        )
        Text(
            "Supporters get about 40 playlists a month.",
            style = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.SemiBold),
            color = MaterialTheme.colorScheme.onBackground,
            modifier = Modifier.padding(top = 12.dp),
        )
        state.message?.let { Note(it, Modifier.padding(top = 14.dp)) }
        Spacer(Modifier.height(24.dp))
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
            claim.note?.takeIf { it.isNotBlank() }?.let { Note(it, Modifier.padding(top = 10.dp)) }
            Spacer(Modifier.height(16.dp))
            if (claim.sent) Cta("Unlock", busy = claim.busy, enabled = claim.code.length == 6, onClick = vm::verifyCode)
            else Cta("Email me a code", busy = claim.busy, enabled = claim.email.isNotBlank(), onClick = vm::sendCode)
            if (claim.sent) TextLink("Send a new code", onClick = vm::sendCode)
        }
        Spacer(Modifier.navigationBarsPadding().height(20.dp))
    }
}

/** Covers from the listener's own library, tilted like a wall behind the offer. */
@Composable
private fun CoverWall(read: ListeningSummary.Read?) {
    val covers = read?.let { (it.onRepeat.covers + it.forgotten.covers + it.skipped.covers).distinct().take(6) }.orEmpty()
    Box(Modifier.fillMaxWidth().height(210.dp).clip(RoundedCornerShape(24.dp))) {
        Row(Modifier.fillMaxSize().rotate(-8f).offset(y = (-6).dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            for (col in 0 until 3) {
                Column(Modifier.weight(1f).offset(y = if (col == 1) 26.dp else 0.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    for (row in 0 until 2) {
                        // A small library has fewer than six covers: they repeat instead of leaving holes.
                        Cover(if (covers.isEmpty()) null else covers[(col * 2 + row) % covers.size], Modifier.fillMaxWidth().aspectRatio(1f), corner = 18.dp)
                    }
                }
            }
        }
        Box(Modifier.fillMaxSize().background(Brush.verticalGradient(0.35f to Color.Transparent, 1f to MaterialTheme.colorScheme.background)))
    }
}

// ── Before the first one ────────────────────────────────────────────────────────────────────────

@Composable
private fun First(onGotIt: () -> Unit, onNotNow: () -> Unit) {
    Column(Modifier.fillMaxSize().padding(horizontal = 24.dp)) {
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState())) {
            Text(
                "Before your first one",
                style = MaterialTheme.typography.headlineLarge.copy(fontWeight = FontWeight.Bold),
                color = MaterialTheme.colorScheme.onBackground,
                modifier = Modifier.padding(top = 8.dp),
            )
            Text(
                "To make it yours, Stash sends a short summary of your listening to an AI service, with what you ask for.",
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 12.dp),
            )
            Column(
                Modifier.padding(top = 20.dp).fillMaxWidth().clip(RoundedCornerShape(20.dp)).background(Glass)
                    .border(1.dp, Hairline, RoundedCornerShape(20.dp)).padding(horizontal = 18.dp, vertical = 6.dp),
            ) {
                Sent("Artists and songs you play most, with counts", yes = true)
                Sent("What you liked, skipped and played lately", yes = true)
                Sent("The words you type", yes = true)
                Box(Modifier.fillMaxWidth().height(1.dp).background(Hairline))
                Sent("Never your name, account, logins, files or where you are", yes = false)
            }
            Text(
                "Stash keeps none of it after the playlist is made.",
                style = MaterialTheme.typography.bodySmall,
                color = StashTheme.extendedColors.textTertiary,
                modifier = Modifier.padding(top = 14.dp),
            )
        }
        Cta("Got it", onClick = onGotIt)
        TextLink("Not now", onClick = onNotNow)
        Spacer(Modifier.navigationBarsPadding().height(12.dp))
    }
}

@Composable
private fun Sent(text: String, yes: Boolean) {
    Row(Modifier.padding(vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
        Icon(
            if (yes) Icons.Filled.Check else Icons.Filled.Close, contentDescription = if (yes) "Sent" else "Never sent",
            tint = if (yes) Color(0xFF4ADE80) else Color(0xFFF87171), modifier = Modifier.size(20.dp),
        )
        Text(text, style = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.Medium), color = MaterialTheme.colorScheme.onBackground, modifier = Modifier.padding(start = 12.dp))
    }
}

// ── What do you want to hear? ───────────────────────────────────────────────────────────────────

@Composable
private fun Ask(state: MadeForYouUiState, vm: MadeForYouViewModel) {
    val read = state.read
    Column(Modifier.fillMaxSize().imePadding()) {
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(horizontal = 20.dp)) {
            Text(
                "What do you want to hear?",
                style = MaterialTheme.typography.headlineMedium.copy(fontWeight = FontWeight.Bold),
                color = MaterialTheme.colorScheme.onBackground,
                modifier = Modifier.padding(top = 6.dp),
            )
            val big = MaterialTheme.typography.headlineSmall.copy(fontWeight = FontWeight.SemiBold)
            BasicTextField(
                value = state.asked,
                onValueChange = vm::setAsk,
                textStyle = big.copy(color = MaterialTheme.colorScheme.onBackground),
                cursorBrush = SolidColor(Violet),
                keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences),
                modifier = Modifier.fillMaxWidth().padding(top = 14.dp).heightIn(min = 84.dp).semantics { contentDescription = "Describe the playlist" },
                decorationBox = { inner ->
                    Box {
                        if (state.asked.isEmpty()) Text("Say it, or start from a tile below", style = big, color = StashTheme.extendedColors.textTertiary)
                        inner()
                    }
                },
            )
            state.message?.let { Note(it, Modifier.padding(top = 8.dp)) }
            if (read != null && read.thin) {
                Note("There isn't enough listening on this phone to build from yet. Play and like a few more songs first.", Modifier.padding(top = 8.dp))
            }
            Eyebrow("Start from what you play", Modifier.padding(top = 18.dp, bottom = 10.dp))
            val number = NumberFormat.getIntegerInstance()
            val subs = mapOf(
                Tile.Forgotten to (read?.forgotten?.count?.takeIf { it > 0 }?.let { "${number.format(it)} not heard in months" } ?: "Likes you haven't played lately"),
                Tile.OnRepeat to (read?.onRepeat?.count?.takeIf { it > 0 }?.let { "${number.format(it)} you keep playing" } ?: "What you keep playing"),
                Tile.NewNear to "Found from your artists",
                Tile.Skips to "Leave out what you skip",
            )
            val covers = mapOf(
                Tile.Forgotten to read?.forgotten?.covers.orEmpty(),
                Tile.OnRepeat to read?.onRepeat?.covers.orEmpty(),
                Tile.NewNear to (read?.onRepeat?.covers.orEmpty().reversed() + read?.forgotten?.covers.orEmpty()).distinct().take(4),
                Tile.Skips to read?.skipped?.covers.orEmpty(),
            )
            for (pair in Tile.entries.chunked(2)) {
                Row(Modifier.fillMaxWidth().padding(bottom = 10.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    for (tile in pair) {
                        TileCard(tile.title, subs.getValue(tile), covers.getValue(tile), on = tile in state.tiles, modifier = Modifier.weight(1f)) { vm.flip(tile) }
                    }
                }
            }
            if (state.faces.isNotEmpty()) {
                Eyebrow("Your artists lately", Modifier.padding(top = 10.dp))
                Text(
                    "Tap to lean on one. Tap again to leave it out.",
                    style = MaterialTheme.typography.bodySmall, color = StashTheme.extendedColors.textTertiary, modifier = Modifier.padding(top = 4.dp, bottom = 12.dp),
                )
            }
            Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                state.faces.forEach { face -> FaceChip(face) { vm.cycle(face.name) } }
            }
            Spacer(Modifier.height(20.dp))
        }
        Box(Modifier.padding(horizontal = 20.dp).padding(top = 8.dp, bottom = 16.dp).navigationBarsPadding()) {
            Cta("Make it", enabled = state.canMake, onClick = vm::make)
        }
    }
}

@Composable
private fun TileCard(title: String, sub: String, covers: List<String>, on: Boolean, modifier: Modifier, onClick: () -> Unit) {
    val shape = RoundedCornerShape(16.dp)
    Box(
        modifier
            .height(108.dp)
            .clip(shape)
            .background(Glass)
            .border(if (on) 2.dp else 1.dp, if (on) Ink else Hairline, shape)
            .semantics { selected = on }
            .clickable(role = Role.Button, onClick = onClick),
    ) {
        if (covers.isNotEmpty()) {
            Column(Modifier.fillMaxSize()) {
                for (row in 0 until 2) {
                    Row(Modifier.weight(1f)) {
                        for (col in 0 until 2) Cover(covers.getOrNull((row * 2 + col) % covers.size), Modifier.weight(1f).fillMaxSize(), corner = 0.dp)
                    }
                }
            }
        }
        Box(Modifier.fillMaxSize().background(Brush.verticalGradient(0f to Color.Black.copy(alpha = 0.25f), 1f to Color.Black.copy(alpha = 0.86f))))
        if (on) {
            Box(Modifier.align(Alignment.TopEnd).padding(8.dp).size(24.dp).clip(CircleShape).background(Color.White), contentAlignment = Alignment.Center) {
                Icon(Icons.Filled.Check, contentDescription = null, tint = Color.Black, modifier = Modifier.size(16.dp))
            }
        }
        Column(Modifier.align(Alignment.BottomStart).padding(12.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold), color = Color.White, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(sub, style = MaterialTheme.typography.bodySmall, color = Color.White.copy(alpha = 0.78f), maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
    }
}

@Composable
private fun FaceChip(face: Face, onClick: () -> Unit) {
    val ring = when (face.mode) { 1 -> Ink; 2 -> Color(0xFFF87171); else -> Color.Transparent }
    Column(
        Modifier
            .width(76.dp)
            .clip(RoundedCornerShape(12.dp))
            .semantics { stateDescription = when (face.mode) { 1 -> "Leaning on"; 2 -> "Left out"; else -> "Not picked" } }
            .clickable(role = Role.Button, onClick = onClick),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Box(Modifier.size(72.dp).border(2.dp, ring, CircleShape).padding(4.dp).clip(CircleShape).background(Glass), contentAlignment = Alignment.Center) {
            if (face.image != null) {
                AsyncImage(model = face.image, contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
            } else {
                Text(face.name.take(1).uppercase(), style = MaterialTheme.typography.titleLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            if (face.mode == 2) {
                Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.6f)), contentAlignment = Alignment.Center) {
                    Icon(Icons.Filled.Close, contentDescription = null, tint = Color.White, modifier = Modifier.size(26.dp))
                }
            }
        }
        Text(
            face.name, style = MaterialTheme.typography.labelMedium, maxLines = 1, overflow = TextOverflow.Ellipsis,
            color = if (face.mode == 0) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onBackground,
            modifier = Modifier.padding(top = 6.dp),
        )
    }
}

// ── Making it ───────────────────────────────────────────────────────────────────────────────────

@Composable
private fun Building(state: MadeForYouUiState) {
    val read = state.read
    val number = NumberFormat.getIntegerInstance()
    val lines = listOf(
        read?.let { "Your ${number.format(it.songs)} songs and ${number.format(it.liked)} likes" } ?: "Your songs and likes",
        read?.let { r -> "${number.format(r.plays)} plays" + (r.since?.let { " since $it" } ?: "") } ?: "Your plays",
        "What you skip, and what you play to the end",
        "New songs from artists like yours",
        "Each new one checked: it's a real song",
    )
    val covers = read?.let { (it.onRepeat.covers + it.forgotten.covers).distinct().take(5) }.orEmpty()
    Column(Modifier.fillMaxSize().padding(horizontal = 24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Box(Modifier.padding(top = 36.dp).height(150.dp).fillMaxWidth(), contentAlignment = Alignment.Center) {
            val tilt = listOf(-9f, 7f, -3f, 11f, -6f)
            for (i in 0 until 5) {
                Cover(covers.getOrNull(i), Modifier.offset(x = ((i - 2) * 34).dp).size(112.dp).rotate(tilt[i]), corner = 14.dp)
            }
        }
        Text(
            "Making it from your listening",
            style = MaterialTheme.typography.headlineSmall.copy(fontWeight = FontWeight.Bold),
            color = MaterialTheme.colorScheme.onBackground, textAlign = TextAlign.Center, modifier = Modifier.padding(top = 28.dp, bottom = 18.dp),
        )
        Column(Modifier.widthIn(max = 340.dp).semantics { contentDescription = "Making your playlist" }) {
            lines.forEachIndexed { i, line ->
                val done = i < state.step
                Row(Modifier.padding(vertical = 9.dp), verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.size(22.dp), contentAlignment = Alignment.Center) {
                        when {
                            done -> Icon(Icons.Filled.Check, contentDescription = null, tint = Violet, modifier = Modifier.size(20.dp))
                            i == state.step -> CircularProgressIndicator(Modifier.size(16.dp), color = Violet, strokeWidth = 2.dp)
                            else -> Box(Modifier.size(6.dp).clip(CircleShape).background(Ink.copy(alpha = 0.25f)))
                        }
                    }
                    Text(
                        line, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.padding(start = 12.dp),
                        color = if (i <= state.step) MaterialTheme.colorScheme.onBackground else StashTheme.extendedColors.textTertiary,
                    )
                }
            }
        }
    }
}

// ── The playlist ────────────────────────────────────────────────────────────────────────────────

private val SUGGESTIONS = listOf("More new songs", "Only songs I have", "Calmer at the end", "No live versions", "Fewer songs by the same artist")

@Composable
private fun Result(state: MadeForYouUiState, vm: MadeForYouViewModel) {
    val version = state.version ?: return
    Column(Modifier.fillMaxSize().imePadding()) {
        Header(version, kept = state.kept, onKeep = vm::keep, onPlay = { vm.play() })
        LazyColumn(Modifier.weight(1f).padding(horizontal = 12.dp)) {
            items(version.picks, key = { it.key }) { pick -> SongRow(pick, onPlay = { vm.play(pick) }, onDrop = { vm.drop(pick) }) }
        }
        Column(
            Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.background).navigationBarsPadding().padding(bottom = 14.dp),
        ) {
            Box(Modifier.fillMaxWidth().height(1.dp).background(Hairline))
            Spacer(Modifier.height(10.dp))
            Row(Modifier.padding(horizontal = 16.dp).heightIn(min = 28.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = state.message ?: version.did.ifBlank { "Made from your likes and plays. Change it below." },
                    style = MaterialTheme.typography.bodyMedium, color = if (state.message != null) Color(0xFFFCA5A5) else MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 3, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f),
                )
                if (state.versions.size > 1) {
                    Row(Modifier.padding(start = 8.dp)) {
                        state.versions.indices.forEach { i ->
                            val on = i == state.at
                            Box(
                                Modifier.size(width = if (on) 30.dp else 20.dp, height = 28.dp)
                                    .semantics { contentDescription = "Version ${i + 1}"; selected = on }
                                    .clickable(role = Role.Button) { vm.show(i) },
                                contentAlignment = Alignment.Center,
                            ) {
                                Box(Modifier.size(width = if (on) 18.dp else 8.dp, height = 8.dp).clip(CircleShape).background(Ink.copy(alpha = if (on) 1f else 0.25f)))
                            }
                        }
                    }
                }
            }
            Row(Modifier.padding(top = 10.dp).horizontalScroll(rememberScrollState()).padding(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                val used = state.versions.map { it.did }
                SUGGESTIONS.filter { s -> used.none { it.startsWith("“$s”") } }.forEach { s ->
                    Text(
                        s, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onBackground,
                        modifier = Modifier.clip(RoundedCornerShape(20.dp)).background(Glass).border(1.dp, Hairline, RoundedCornerShape(20.dp))
                            .clickable(enabled = !state.changing, role = Role.Button) { vm.change(s) }.padding(horizontal = 14.dp, vertical = 10.dp),
                    )
                }
            }
            Row(
                Modifier.padding(horizontal = 16.dp).padding(top = 10.dp).fillMaxWidth().clip(RoundedCornerShape(28.dp)).background(Glass)
                    .border(1.dp, Hairline, RoundedCornerShape(28.dp)).padding(start = 18.dp, end = 6.dp, top = 6.dp, bottom = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                val style = MaterialTheme.typography.bodyLarge
                BasicTextField(
                    value = state.draft, onValueChange = vm::setDraft, singleLine = true, enabled = !state.changing,
                    textStyle = style.copy(color = MaterialTheme.colorScheme.onBackground), cursorBrush = SolidColor(Violet),
                    keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences, imeAction = ImeAction.Send),
                    keyboardActions = KeyboardActions(onSend = { vm.change(state.draft) }),
                    modifier = Modifier.weight(1f).semantics { contentDescription = "Tell Stash what to change" },
                    decorationBox = { inner ->
                        Box {
                            if (state.draft.isEmpty()) Text(if (state.changing) "Changing it…" else "Tell Stash what to change", style = style, color = StashTheme.extendedColors.textTertiary)
                            inner()
                        }
                    },
                )
                Box(
                    Modifier.size(44.dp).clip(CircleShape).background(Ink)
                        .clickable(enabled = !state.changing && state.draft.isNotBlank(), role = Role.Button) { vm.change(state.draft) }
                        .semantics { contentDescription = "Send" },
                    contentAlignment = Alignment.Center,
                ) {
                    if (state.changing) CircularProgressIndicator(Modifier.size(18.dp), color = Paper, strokeWidth = 2.dp)
                    else Icon(Icons.AutoMirrored.Filled.ArrowForward, contentDescription = null, tint = Paper, modifier = Modifier.size(20.dp))
                }
            }
        }
    }
}

@Composable
private fun Header(version: Version, kept: Boolean, onKeep: () -> Unit, onPlay: () -> Unit) {
    val covers = version.picks.mapNotNull { it.art }.distinct().take(4)
    val yours = version.picks.count { !it.isNew }
    val new = version.picks.size - yours
    Row(Modifier.padding(start = 20.dp, end = 16.dp, top = 2.dp, bottom = 10.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.size(64.dp).clip(RoundedCornerShape(10.dp)).background(Glass)) {
            for (row in 0 until 2) {
                Row(Modifier.weight(1f)) {
                    for (col in 0 until 2) Cover(if (covers.isEmpty()) null else covers[(row * 2 + col) % covers.size], Modifier.weight(1f).fillMaxSize(), corner = 0.dp)
                }
            }
        }
        Column(Modifier.weight(1f).padding(horizontal = 14.dp)) {
            Text(version.name, style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Bold), color = MaterialTheme.colorScheme.onBackground, maxLines = 2, overflow = TextOverflow.Ellipsis)
            Row(Modifier.padding(top = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(8.dp).clip(CircleShape).background(Ink))
                Text(" $yours of yours", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                if (new > 0) {
                    Box(Modifier.padding(start = 10.dp).size(8.dp).clip(CircleShape).background(Violet))
                    Text(" $new new", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
        RoundIcon(if (kept) Icons.Filled.Check else Icons.Filled.Add, if (kept) "In your library" else "Keep in your library", size = 44.dp, onClick = onKeep)
        Spacer(Modifier.width(10.dp))
        RoundIcon(Icons.Filled.PlayArrow, "Play", size = 48.dp, white = true, onClick = onPlay)
    }
}

@Composable
private fun SongRow(pick: Pick, onPlay: () -> Unit, onDrop: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).clickable(onClick = onPlay).padding(start = 8.dp, top = 7.dp, bottom = 7.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Cover(pick.art, Modifier.size(50.dp), corner = 8.dp)
        Column(Modifier.weight(1f).padding(start = 12.dp)) {
            Text(pick.title, style = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.SemiBold), color = MaterialTheme.colorScheme.onBackground, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(pick.artist, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Row(Modifier.padding(top = 2.dp), verticalAlignment = Alignment.CenterVertically) {
                if (pick.isNew) {
                    Text(
                        "NEW", style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold, letterSpacing = 0.8.sp),
                        // Pale violet on the dark theme, deep violet on the light one: both readable on the tinted pill.
                        color = if (Paper.luminance() > 0.5f) Color(0xFF6D28D9) else Color(0xFFC4B5FD),
                        modifier = Modifier.padding(end = 6.dp).clip(RoundedCornerShape(8.dp)).background(Violet.copy(alpha = 0.22f)).padding(horizontal = 7.dp, vertical = 2.dp),
                    )
                }
                Text(pick.why, style = MaterialTheme.typography.bodySmall, color = StashTheme.extendedColors.textTertiary, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
        Box(
            Modifier.size(48.dp).clip(CircleShape).clickable(role = Role.Button, onClick = onDrop).semantics { contentDescription = "Take out ${pick.title}" },
            contentAlignment = Alignment.Center,
        ) {
            Icon(Icons.Filled.Close, contentDescription = null, tint = StashTheme.extendedColors.textTertiary, modifier = Modifier.size(18.dp))
        }
    }
}

// ── Shared pieces ───────────────────────────────────────────────────────────────────────────────

@Composable
private fun Cover(model: String?, modifier: Modifier, corner: Dp) {
    Box(modifier.clip(RoundedCornerShape(corner)).background(Ink.copy(alpha = 0.07f))) {
        if (model != null) AsyncImage(model = model, contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
    }
}

@Composable
private fun Eyebrow(text: String, modifier: Modifier = Modifier) {
    Text(
        text.uppercase(), style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold, letterSpacing = 1.4.sp),
        color = StashTheme.extendedColors.textTertiary, modifier = modifier,
    )
}

@Composable
private fun Note(text: String, modifier: Modifier = Modifier) {
    Text(text, style = MaterialTheme.typography.bodyMedium, color = Color(0xFFFCA5A5), modifier = modifier)
}

@Composable
private fun Cta(label: String, enabled: Boolean = true, busy: Boolean = false, onClick: () -> Unit) {
    Box(
        Modifier.fillMaxWidth().height(56.dp).clip(RoundedCornerShape(28.dp)).background(Ink.copy(alpha = if (enabled) 1f else 0.28f))
            .clickable(enabled = enabled && !busy, role = Role.Button, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        if (busy) CircularProgressIndicator(Modifier.size(20.dp), color = Paper, strokeWidth = 2.dp)
        else Text(label, style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold), color = Paper)
    }
}

@Composable
private fun TextLink(label: String, onClick: () -> Unit) {
    Box(Modifier.fillMaxWidth().height(52.dp).clip(RoundedCornerShape(26.dp)).clickable(role = Role.Button, onClick = onClick), contentAlignment = Alignment.Center) {
        Text(label, style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun Field(value: String, onChange: (String) -> Unit, hint: String, keyboard: KeyboardOptions, onDone: () -> Unit) {
    val style: TextStyle = MaterialTheme.typography.bodyLarge
    BasicTextField(
        value = value, onValueChange = onChange, singleLine = true, textStyle = style.copy(color = MaterialTheme.colorScheme.onBackground),
        cursorBrush = SolidColor(Violet), keyboardOptions = keyboard, keyboardActions = KeyboardActions(onDone = { onDone() }),
        modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(Glass).border(1.dp, Hairline, RoundedCornerShape(16.dp))
            .padding(horizontal = 16.dp, vertical = 16.dp).semantics { contentDescription = hint },
        decorationBox = { inner ->
            Box {
                if (value.isEmpty()) Text(hint, style = style, color = StashTheme.extendedColors.textTertiary)
                inner()
            }
        },
    )
}

@Composable
private fun RoundIcon(icon: ImageVector, label: String, size: Dp, white: Boolean = false, plain: Boolean = false, onClick: () -> Unit) {
    Box(
        Modifier.size(size).clip(CircleShape)
            .background(if (white) Ink else if (plain) Color.Transparent else Glass)
            .then(if (white || plain) Modifier else Modifier.border(1.dp, Hairline, CircleShape))
            .clickable(role = Role.Button, onClick = onClick)
            .semantics { contentDescription = label },
        contentAlignment = Alignment.Center,
    ) {
        Icon(icon, contentDescription = null, tint = if (white) Paper else Ink, modifier = Modifier.size(if (white) 26.dp else 22.dp))
    }
}
