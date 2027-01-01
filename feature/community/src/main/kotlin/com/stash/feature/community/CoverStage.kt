package com.stash.feature.community

import android.view.accessibility.AccessibilityManager
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.LineBreak
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import coil3.compose.AsyncImage
import coil3.request.ImageRequest
import com.stash.core.model.share.ShareConfig
import com.stash.core.ui.ambient.rememberReducedMotion
import com.stash.core.ui.components.buttons.IconButton
import com.stash.core.ui.theme.SpaceGrotesk
import com.stash.core.ui.util.ArtSizeInterceptor

/*
 * A cover as a page's ground and a sentence standing on it: what Front row, a post's page and a station's page share.
 * The cover never moves; the next one only comes up over it. Its fade follows the text (artFade), so the same words are
 * readable over a white cover on the black theme and over a black one on the light theme.
 */

/** The cover dissolving into the next. */
internal const val COVER_DISSOLVE_MS = 1_800

/** How tall a cover stands: a little taller than it's wide, but never past this. */
internal val STAGE_MAX = 440.dp

/** A page of its own gives the cover the status bar's height too. */
internal fun stageHeight(width: Dp, top: StageTop): Dp =
    if (top == StageTop.HEADER) (width * 1.1f).coerceAtMost(STAGE_MAX) else (width * 1.14f).coerceAtMost(STAGE_MAX + 40.dp)

/** A round button on a cover (Back, More): a disc in the page's own colour, so it reads on any cover. */
@Composable
internal fun StageButton(icon: ImageVector, label: String, onClick: () -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true) {
    IconButton(onClick = onClick, enabled = enabled, modifier = modifier.size(48.dp)) {
        Box(
            Modifier.size(38.dp).background(MaterialTheme.colorScheme.background.copy(alpha = 0.55f), CircleShape),
            contentAlignment = Alignment.Center,
        ) {
            Icon(icon, contentDescription = label, tint = MaterialTheme.colorScheme.onBackground, modifier = Modifier.size(22.dp))
        }
    }
}

/**
 * Where the text over a cover starts, for the cover's fade: the block's height less its text's. It glides when the next
 * sentence has another line, and the fade with it.
 */
@Stable
internal class StageText {
    private var block by mutableIntStateOf(0)
    private var text by mutableIntStateOf(0)
    private val top = Animatable(-1f)

    /** In px, or -1 before it's laid out. */
    val y: Float get() = top.value

    /** On the block the text stands at the bottom of. */
    fun block(modifier: Modifier): Modifier = modifier.onSizeChanged { block = it.height }

    /** On the text itself (the buttons under it included). */
    fun text(modifier: Modifier): Modifier = modifier.onSizeChanged { text = it.height }

    @Composable
    fun Glide(still: Boolean) {
        val target = if (block > 0 && text > 0) (block - text).coerceAtLeast(0).toFloat() else -1f
        LaunchedEffect(target) {
            if (target < 0f) return@LaunchedEffect
            if (top.value < 0f || still) top.snapTo(target) else top.animateTo(target, tween(GLIDE_MS, easing = FastOutSlowInEasing))
        }
    }

    private companion object {
        const val GLIDE_MS = 900
    }
}

@Composable
internal fun rememberStageText(): StageText {
    val text = remember { StageText() }
    text.Glide(still = rememberReducedMotion())
    return text
}

/** One cover on the stage. A new [turn] each time, so the one that comes up is always over the ones going. */
private data class StageCover(val turn: Int, val url: String?)

/**
 * [url]'s cover filling the space, fading into the page as [artFade] says, by where the text over it starts ([textTop],
 * px; below 0 while it isn't laid out) and what stands at its [top]. A new one comes up over the old in [COVER_DISSOLVE_MS]. Only a cover host's link is ever loaded; without one it's
 * [fallback], softly. [soft]: blurred and quieter, the ground behind a crisp cover on a wide screen. [own]: a
 * cover from this phone's own library, a file or any address.
 */
@Composable
internal fun CoverStage(url: String?, textTop: () -> Float, top: StageTop, fallback: Color, modifier: Modifier = Modifier, soft: Boolean = false, own: Boolean = false) {
    val still = rememberReducedMotion()
    val turns = remember { intArrayOf(0) }
    val safe = url?.takeIf { own || ShareConfig.isAllowedCover(it) }
    val cover = remember(safe) { StageCover(turns[0]++, safe) }
    Box(
        modifier
            .graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }
            .drawWithCache {
                val y = textTop()
                val stops = artFade(size.height, if (y >= 0f) y else size.height * 0.5f, density, top)
                    .map { (at, alpha) -> at to Color.Black.copy(alpha = alpha) }
                val fade = Brush.verticalGradient(*stops.toTypedArray())
                onDrawWithContent {
                    drawContent()
                    drawRect(fade, blendMode = BlendMode.DstIn)
                }
            },
    ) {
        AnimatedContent(
            targetState = cover,
            modifier = Modifier.fillMaxSize(),
            transitionSpec = {
                val ms = if (still) 0 else COVER_DISSOLVE_MS
                // The old one stays whole under the new until it's up: two half-lit covers would dip towards the page.
                (fadeIn(tween(ms, easing = FastOutSlowInEasing)) togetherWith fadeOut(tween(1, delayMillis = ms))) using null
            },
            label = "coverStage",
        ) { shown ->
            if (shown.url == null) {
                Box(Modifier.fillMaxSize().background(Brush.verticalGradient(listOf(fallback.copy(alpha = 0.75f), fallback.copy(alpha = 0.25f)))))
            } else {
                AsyncImage(
                    model = if (soft) rememberSoftCover(shown.url) else shown.url,
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    modifier = if (soft) Modifier.fillMaxSize().blur(SOFT_BLUR).graphicsLayer { alpha = 0.6f } else Modifier.fillMaxSize(),
                )
            }
        }
    }
}

private val SOFT_BLUR: Dp = 40.dp

/** A small decode is all a blur needs, from the same address as the crisp cover beside it, so both share a download. */
@Composable
private fun rememberSoftCover(url: String): ImageRequest {
    val context = LocalContext.current
    return remember(context, url) {
        ImageRequest.Builder(context).data(url).size(256).apply { extras[ArtSizeInterceptor.SkipSizing] = true }.build()
    }
}

/** The sentence's type: Space Grotesk, tight and bold, as the lyrics are. */
internal val SentenceStyle = TextStyle(
    fontFamily = SpaceGrotesk,
    fontWeight = FontWeight.Bold,
    fontSize = 29.sp,
    lineHeight = 34.sp,
    letterSpacing = (-0.025).em,
    lineBreak = LineBreak.Heading,
)

/** The words between the names, a step back from them. */
internal const val QUIET_WORDS_ALPHA = 0.8f

/** [this] in one string, the names in [ink] and the words between them a step back ([quiet]). */
internal fun List<Piece>.inked(ink: Color, quiet: Color = ink.copy(alpha = QUIET_WORDS_ALPHA), nameWeight: FontWeight? = null): AnnotatedString =
    buildAnnotatedString {
        for (piece in this@inked) {
            withStyle(if (piece.strong) SpanStyle(color = ink, fontWeight = nameWeight) else SpanStyle(color = quiet)) { append(piece.text) }
        }
    }

/** A soft pool of the page's own colour behind text that stands on a cover. */
@Composable
internal fun TextStyle.onCover(): TextStyle = copy(
    shadow = Shadow(MaterialTheme.colorScheme.background.copy(alpha = 0.55f), blurRadius = with(LocalDensity.current) { 10.dp.toPx() }),
)

/**
 * A sentence on a cover. With [lightIn] its words light up one by one, as lyrics do, when it first shows: drawn over in
 * the draw phase, so nothing recomposes or is laid out again while they do.
 */
@Composable
internal fun LitSentence(pieces: List<Piece>, modifier: Modifier = Modifier, lightIn: Boolean = false, style: TextStyle = SentenceStyle, maxLines: Int = 3) {
    val text = pieces.inked(MaterialTheme.colorScheme.onBackground)
    val words = remember(text.text) { wordRanges(text.text) }
    val whole = lightMs(words.size).toFloat()
    val light = lightIn && !rememberReducedMotion()
    val clock = remember(text.text) { Animatable(if (light) 0f else whole) }
    LaunchedEffect(clock) { if (clock.value < whole) clock.animateTo(whole, tween(whole.toInt(), easing = LinearEasing)) }
    var layout by remember { mutableStateOf<TextLayoutResult?>(null) }
    val shapes: List<Path>? = remember(layout, words) {
        layout?.takeIf { it.layoutInput.text.text == text.text }?.let { l -> words.map { l.getPathForRange(it.first, it.last + 1) } }
    }
    WholeWords(text, style.onCover()) { fitted ->
        Text(
            text = text,
            style = fitted,
            maxLines = maxLines,
            overflow = TextOverflow.Ellipsis,
            onTextLayout = { layout = it },
            modifier = modifier
                .graphicsLayer { compositingStrategy = if (clock.value < whole) CompositingStrategy.Offscreen else CompositingStrategy.Auto }
                .drawWithContent {
                    val at = clock.value
                    if (at >= whole) return@drawWithContent drawContent()
                    val each = shapes ?: return@drawWithContent
                    drawContent()
                    each.forEachIndexed { i, word -> drawPath(word, Color.Black.copy(alpha = wordLight(i, at)), blendMode = BlendMode.DstIn) }
                },
        )
    }
}

/** TalkBack is exploring by touch: nothing changes under the finger by itself then. */
@Composable
internal fun rememberTalkBackOn(): Boolean {
    val context = LocalContext.current
    return remember(context) { context.getSystemService(AccessibilityManager::class.java)?.isTouchExplorationEnabled == true }
}

