package com.stash.feature.settings.account

import com.stash.core.ui.components.buttons.IconButton
import com.stash.core.ui.components.tvFocusRing
import android.app.Activity
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.wrapContentSize
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.ChevronLeft
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.view.WindowCompat
import coil3.compose.AsyncImage
import coil3.request.ImageRequest
import com.stash.core.ui.theme.Inter
import com.stash.core.ui.theme.LocalIsDarkTheme
import com.stash.core.ui.theme.LocalStashColors
import com.stash.core.ui.theme.SpaceGrotesk
import com.stash.core.ui.theme.StashBackground
import com.stash.core.ui.theme.StashCyanDark
import com.stash.core.ui.theme.StashDarkColorScheme
import com.stash.core.ui.theme.StashElevatedSurface
import com.stash.core.ui.theme.StashExtendedColorsDark
import com.stash.core.ui.theme.StashGlassBorderBright
import com.stash.core.ui.theme.StashMotion
import com.stash.core.ui.ambient.Ground
import com.stash.core.ui.ambient.LocalThemeAccent
import com.stash.core.ui.ambient.roles
import com.stash.core.ui.theme.StashShapes
import com.stash.core.ui.theme.StashTheme
import com.stash.core.ui.theme.StashTypography
import com.stash.core.ui.theme.TvHighlight
import com.stash.core.ui.util.ArtSizeInterceptor
import com.stash.feature.settings.R
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

/*
 * The pieces the account screens are made of (design D15, mockups `~/.stash/design/accounts-2026-11-28/`): the listener's own
 * covers as a drifting wall, an out-of-focus glow and a ring of four; a borderless field on an underline; one white pill.
 * All from the app's theme: its ground, its two type families, its glass colours. Nothing here knows about accounts.
 */

/** The ink of the one thing to press, on its white pill. */
private val PillInk = Color(0xFF0B0B12)

/** The surface of a picture tile and the recovery card: the theme's dark surface. */
private val TileGround = Color(0xFF12121C)

/** Glass a little brighter than a card's, for the second button and the chips (the theme's hover glass). */
private val Glass2 = Color(0x1AFFFFFF)

/**
 * The ground of the account's full-screen flow: always the dark theme, whatever the app's is, because the screens are the
 * listener's covers behind light words (as Now Playing and the cover cards are). The system bars' icons turn light while it
 * shows and go back to the app theme's when it leaves.
 */
@Composable
internal fun AccountGround(content: @Composable () -> Unit) {
    val outerDark = LocalIsDarkTheme.current
    val view = LocalView.current
    if (!view.isInEditMode) {
        DisposableEffect(outerDark, view) {
            val controller = (view.context as? Activity)?.window?.let { WindowCompat.getInsetsController(it, view) }
            controller?.isAppearanceLightStatusBars = false
            controller?.isAppearanceLightNavigationBars = false
            onDispose {
                controller?.isAppearanceLightStatusBars = !outerDark
                controller?.isAppearanceLightNavigationBars = !outerDark
            }
        }
    }
    CompositionLocalProvider(LocalStashColors provides StashExtendedColorsDark, LocalIsDarkTheme provides true) {
        MaterialTheme(colorScheme = StashDarkColorScheme, typography = StashTypography, shapes = StashShapes) {
            Box(Modifier.fillMaxSize().background(StashBackground)) { TvHighlight(content) }
        }
    }
}

/** The same dark ground for a card inside a page (the invitation): the theme only, the system bars stay the page's. */
@Composable
internal fun AccountGroundInline(content: @Composable () -> Unit) {
    CompositionLocalProvider(LocalStashColors provides StashExtendedColorsDark, LocalIsDarkTheme provides true) {
        MaterialTheme(colorScheme = StashDarkColorScheme, typography = StashTypography, shapes = StashShapes) {
            Box(Modifier.background(StashBackground)) { TvHighlight(content) }
        }
    }
}

// ------------------------------------------------------------------------------------------------ the covers

/** A cover, or a quiet gradient in the theme's own colours where the library has none to give. */
@Composable
internal fun CoverTile(model: String?, index: Int, modifier: Modifier = Modifier) {
    if (model != null) {
        AsyncImage(model = model, contentDescription = null, contentScale = ContentScale.Crop, modifier = modifier.background(TileGround))
    } else {
        val tiles = fallbackTiles(sleeveAccent())
        val (a, b) = tiles[index.mod(tiles.size)]
        Box(modifier.background(Brush.linearGradient(listOf(a, b))))
    }
}

/** What a tile shows when the library has no cover for it: the atmosphere accent (neutral when idle), cyan and the raised surface, never a new colour. */
/** The atmosphere accent on this screen's own dark ground (it builds a static scheme, so the theme's isn't worn here). */
@Composable
private fun sleeveAccent(): Color {
    val accent = LocalThemeAccent.current
    return remember(accent) { accent.palette.roles(Ground.DARK).accent }
}

private fun fallbackTiles(accent: Color) = listOf(
    accent to StashElevatedSurface,
    StashElevatedSurface to StashCyanDark.copy(alpha = 0.55f),
    accent.copy(alpha = 0.7f) to StashBackground,
    StashCyanDark.copy(alpha = 0.6f) to accent.copy(alpha = 0.6f),
    StashElevatedSurface to accent.copy(alpha = 0.45f),
)

/** The cover for place [i]: the library's covers in turn (a small library repeats), null when it has none. */
internal fun coverAt(covers: List<String>, i: Int): String? = if (covers.isEmpty()) null else covers[i.mod(covers.size)]

/**
 * The wall: the listener's covers in four staggered columns, tilted and slowly drifting, faded into the ground so the words
 * below it stay readable. [low]: the fade starts higher (the sign-in screen, whose fields sit over the wall).
 *
 * With few covers they repeat; with none the tiles are the theme's own gradients. The drift follows the system's animation
 * scale, so "remove animations" stops it.
 *
 * @param fade false: the wall alone, for a caller that lays its own scrim behind its words (the invitation card, whose
 *   words don't sit where a full screen's do).
 */
@Composable
internal fun CoverWall(covers: List<String>, modifier: Modifier = Modifier, low: Boolean = false, shift: Int = 0, fade: Boolean = true) {
    BoxWithConstraints(modifier.fillMaxSize().clipToBounds().clearAndSetSemantics { }) {
        val scale = maxWidth / 390.dp
        val wallWidth = 458.dp * scale
        val gap = 10.dp * scale
        val tile = (wallWidth - gap * (WALL_COLUMNS - 1)) / WALL_COLUMNS
        val drift = rememberInfiniteTransition(label = "wall")
        val slow by drift.animateFloat(0f, 1f, infiniteRepeatable(tween(46_000, easing = LinearEasing), RepeatMode.Reverse), label = "slow")
        val slower by drift.animateFloat(0f, 1f, infiniteRepeatable(tween(58_000, easing = LinearEasing), RepeatMode.Reverse), label = "slower")
        Row(
            modifier = Modifier
                .wrapContentSize(align = Alignment.TopStart, unbounded = true)
                .offset(x = (-34).dp * scale, y = (-70).dp * scale)
                .width(wallWidth)
                .graphicsLayer {
                    rotationZ = -7f
                    scaleX = 1.08f
                    scaleY = 1.08f
                    transformOrigin = TransformOrigin(0.5f, 0.4f)
                },
            horizontalArrangement = Arrangement.spacedBy(gap),
        ) {
            for (c in 0 until WALL_COLUMNS) {
                val second = (c + 1) % 2 == 0
                val third = (c + 1) % 3 == 0
                val top = (if (second) (-62).dp else if (third) (-28).dp else 0.dp) * scale
                Column(
                    modifier = Modifier
                        .width(tile)
                        .offset(y = top)
                        .graphicsLayer {
                            val t = if (third) slower else slow
                            translationY = -36.dp.toPx() * (if (second) 1f - t else t)
                        },
                    verticalArrangement = Arrangement.spacedBy(gap),
                ) {
                    for (r in 0 until WALL_ROWS) {
                        val i = c * WALL_ROWS + r + shift
                        CoverTile(
                            model = coverAt(covers, i),
                            index = i,
                            modifier = Modifier
                                .fillMaxWidth()
                                .aspectRatio(1f)
                                .shadow(8.dp, RoundedCornerShape(14.dp))
                                .clip(RoundedCornerShape(14.dp)),
                        )
                    }
                }
            }
        }
        if (fade) {
            val g = StashBackground
            val stops = if (low) {
                arrayOf(0f to g.copy(alpha = 0.30f), 0.14f to g.copy(alpha = 0.40f), 0.30f to g.copy(alpha = 0.92f), 0.38f to g, 1f to g)
            } else {
                arrayOf(0f to g.copy(alpha = 0.30f), 0.22f to g.copy(alpha = 0.05f), 0.46f to g.copy(alpha = 0.55f), 0.60f to g.copy(alpha = 0.94f), 0.68f to g, 1f to g)
            }
            Box(Modifier.fillMaxSize().background(Brush.verticalGradient(*stops)))
        }
    }
}

private const val WALL_COLUMNS = 4
private const val WALL_ROWS = 7

/**
 * The glow behind the inner screens: the same covers out of focus at the top, faded into the ground. Each cover is decoded
 * tiny and stretched, which blurs it on every Android version; the real blur on top of that needs API 31 and is a no-op
 * below it.
 *
 * The fade is the glow's own alpha, not a scrim laid over the screen: the covers are drawn into one offscreen layer
 * [GLOW_REACH] deep (or [GLOW_REACH_SHARE] of a shorter box, the recovery card) and masked by [glowMask], which reaches zero,
 * with zero slope, at the layer's bottom. Nothing of the glow is left where the layer ends, so there is no edge to see at
 * any screen height or with the keyboard up (a fixed-height row cut by the blur's clip, under a scrim whose stops were
 * shares of the screen, left a straight line about 360dp down).
 */
@Composable
internal fun CoverGlow(covers: List<String>, modifier: Modifier = Modifier, strength: Float = 0.8f, shift: Int = 0) {
    BoxWithConstraints(modifier.fillMaxSize().clipToBounds().clearAndSetSemantics { }) {
        val context = LocalContext.current
        val reach = minOf(GLOW_REACH, maxHeight * GLOW_REACH_SHARE)
        val mask = remember(strength) { glowMask(strength) }
        Row(
            Modifier
                .fillMaxWidth()
                .height(reach)
                // One offscreen layer, so the mask below fades the blurred covers and nothing under them.
                .graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }
                .drawWithContent {
                    drawContent()
                    drawRect(mask, blendMode = BlendMode.DstIn)
                }
                // Clamped at the row's edges (the default edge treatment): the top stays full; the bottom is masked away.
                .blur(48.dp),
        ) {
            for (i in 0 until 3) {
                val model = coverAt(covers, i + shift)
                if (model != null) {
                    val request = remember(context, model) {
                        ImageRequest.Builder(context)
                            .data(model)
                            .size(GLOW_DECODE_PX)
                            .apply { extras[ArtSizeInterceptor.SkipSizing] = true }
                            .build()
                    }
                    AsyncImage(
                        model = request,
                        contentDescription = null,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.weight(1f).fillMaxHeight(),
                    )
                } else {
                    val tiles = fallbackTiles(sleeveAccent())
                    val (a, b) = tiles[(i + shift).mod(tiles.size)]
                    Box(Modifier.weight(1f).fillMaxHeight().background(Brush.verticalGradient(listOf(a, b))))
                }
            }
        }
    }
}

/** A glow's covers are decoded this small: the blur throws the detail away, and a stretched 24 px cover is already soft. */
private const val GLOW_DECODE_PX = 24

/**
 * How far down a screen's glow reaches. The mockup's glow fade (`.glow-fade`) is 45% clear at 26% of an 844px screen
 * (~220dp) and gone by 56% (~470dp); [glowMask] over 440dp matches it on a phone and keeps that depth on a taller screen.
 */
private val GLOW_REACH = 440.dp

/** A box shorter than a phone screen (the recovery card): the glow is gone by this share of its height, as it was before. */
private const val GLOW_REACH_SHARE = 0.56f

/** The glow's top, as the mockup has it: 90% of the covers show under its 10% veil. */
private const val GLOW_TOP = 0.9f

/**
 * The glow's alpha from top to bottom: [strength] x [GLOW_TOP] at the top, half at the middle, falling to zero on a raised
 * cosine, which is flat at both ends, so neither the top nor the bottom shows a seam. Nine stops are plenty for a curve this
 * smooth under a 48dp blur.
 */
private fun glowMask(strength: Float): Brush {
    val top = (strength * GLOW_TOP).coerceIn(0f, 1f)
    val stops = Array(GLOW_MASK_STOPS) { i ->
        val t = i / (GLOW_MASK_STOPS - 1f)
        t to Color.Black.copy(alpha = top * (0.5f + 0.5f * cos(PI.toFloat() * t)))
    }
    return Brush.verticalGradient(*stops)
}

private const val GLOW_MASK_STOPS = 9

/** "You": four of the listener's covers in a ring. Decoration: the name beside it says who. */
@Composable
internal fun CoverRing(covers: List<String>, size: Dp, modifier: Modifier = Modifier, ring: Dp = 2.dp, ringColor: Color = Color.White.copy(alpha = 0.92f)) {
    Column(
        modifier
            .size(size)
            .shadow(if (size > 60.dp) 12.dp else 0.dp, CircleShape)
            .border(ring, ringColor, CircleShape)
            .padding(ring)
            .clip(CircleShape)
            .clearAndSetSemantics { },
    ) {
        for (row in 0 until 2) {
            Row(Modifier.weight(1f)) {
                for (col in 0 until 2) {
                    val i = row * 2 + col
                    CoverTile(coverAt(covers, i), i, Modifier.weight(1f).fillMaxHeight())
                }
            }
        }
    }
}

/** Three covers fanned out with a white tick: "done". */
@Composable
internal fun CoverFan(covers: List<String>, modifier: Modifier = Modifier) {
    Box(modifier.size(width = 250.dp, height = 178.dp).clearAndSetSemantics { }) {
        val shape = RoundedCornerShape(18.dp)
        CoverTile(coverAt(covers, 0), 0, Modifier.offset(x = 0.dp, y = 14.dp).size(132.dp).rotate(-12f).shadow(16.dp, shape).clip(shape))
        CoverTile(coverAt(covers, 2), 2, Modifier.offset(x = 118.dp, y = 14.dp).size(132.dp).rotate(12f).shadow(16.dp, shape).clip(shape))
        CoverTile(coverAt(covers, 1), 1, Modifier.offset(x = 59.dp, y = 0.dp).size(132.dp).shadow(16.dp, shape).clip(shape))
        Box(
            Modifier.align(Alignment.BottomCenter).size(52.dp).shadow(8.dp, CircleShape).background(Color.White, CircleShape),
            contentAlignment = Alignment.Center,
        ) {
            Icon(Icons.Rounded.Check, contentDescription = null, tint = PillInk, modifier = Modifier.size(28.dp))
        }
    }
}

/** The Stash wordmark, in white (the app's own drawable, tinted at draw time as Home tints it). */
@Composable
internal fun Wordmark(height: Dp, modifier: Modifier = Modifier) {
    val painter = painterResource(com.stash.core.ui.R.drawable.wordmark_stash)
    val description = stringResource(R.string.account_cd_wordmark)
    androidx.compose.foundation.Image(
        painter = painter,
        contentDescription = description,
        colorFilter = ColorFilter.tint(Color.White),
        modifier = modifier.height(height).aspectRatio(painter.intrinsicSize.width / painter.intrinsicSize.height),
    )
}

// ------------------------------------------------------------------------------------------------ type

/** The welcome screen's two lines. */
@Composable
internal fun HeroText(text: String, modifier: Modifier = Modifier) {
    Text(
        text,
        modifier = modifier.semantics { heading() },
        color = MaterialTheme.colorScheme.onBackground,
        style = TextStyle(fontFamily = SpaceGrotesk, fontWeight = FontWeight.Bold, fontSize = 38.sp, lineHeight = 40.sp, letterSpacing = (-1).sp),
    )
}

/** A screen's title. */
@Composable
internal fun TitleText(text: String, modifier: Modifier = Modifier, align: TextAlign = TextAlign.Start, small: Boolean = false) {
    Text(
        text,
        modifier = modifier.semantics { heading() },
        color = MaterialTheme.colorScheme.onBackground,
        textAlign = align,
        style = TextStyle(
            fontFamily = SpaceGrotesk, fontWeight = FontWeight.Bold,
            fontSize = if (small) 26.sp else 32.sp, lineHeight = if (small) 30.sp else 35.sp, letterSpacing = (-0.6).sp,
        ),
    )
}

/** The sentence under a title. */
@Composable
internal fun LeadText(text: String, modifier: Modifier = Modifier, align: TextAlign = TextAlign.Start) {
    Text(
        text,
        modifier = modifier,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        textAlign = align,
        style = TextStyle(fontFamily = Inter, fontWeight = FontWeight.Normal, fontSize = 16.sp, lineHeight = 24.sp),
    )
}

/** Small print. */
@Composable
internal fun NoteText(text: String, modifier: Modifier = Modifier, align: TextAlign = TextAlign.Start) {
    Text(
        text,
        modifier = modifier,
        color = NoteInk,
        textAlign = align,
        style = TextStyle(fontFamily = Inter, fontWeight = FontWeight.Normal, fontSize = 13.sp, lineHeight = 19.sp),
    )
}

/** Small print on the dark ground: between the theme's secondary and tertiary text, so it passes contrast on #06060C. */
private val NoteInk = Color(0xFF8E8EA6)

/** A label in capitals above a field or a group. */
@Composable
internal fun Eyebrow(text: String, modifier: Modifier = Modifier) {
    Text(
        text.uppercase(),
        modifier = modifier,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        style = TextStyle(fontFamily = Inter, fontWeight = FontWeight.SemiBold, fontSize = 12.sp, lineHeight = 14.sp, letterSpacing = 1.6.sp),
    )
}

// ------------------------------------------------------------------------------------------------ chrome

/** The top bar: Back (48dp), and the four step marks when [step] is set (1 to 4). */
@Composable
internal fun FlowBar(onBack: (() -> Unit)?, step: Int? = null, steps: Int = 4) {
    Row(
        Modifier.fillMaxWidth().height(60.dp).padding(start = 8.dp, end = 20.dp, top = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        if (onBack != null) {
            IconButton(onClick = onBack, modifier = Modifier.size(48.dp)) {
                Icon(Icons.Rounded.ChevronLeft, contentDescription = stringResource(R.string.settings_back), tint = Color.White, modifier = Modifier.size(28.dp))
            }
        } else {
            Spacer(Modifier.width(12.dp))
        }
        if (step != null) {
            val description = stringResource(R.string.account_cd_step, step, steps)
            Row(
                Modifier.weight(1f).clearAndSetSemantics { contentDescription = description },
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                for (i in 1..steps) {
                    Box(
                        Modifier
                            .weight(1f)
                            .height(3.dp)
                            .background(if (i <= step) Color.White else Color.White.copy(alpha = 0.22f), RoundedCornerShape(2.dp)),
                    )
                }
            }
        }
    }
}

// ------------------------------------------------------------------------------------------------ buttons

/**
 * The white pill: the one thing to press on a screen. Disabled it is a dim outline of itself; [busy] keeps its place and
 * shows a spinner instead of the words (the Argon2id seconds).
 */
@Composable
internal fun WhitePill(text: String, onClick: () -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true, busy: Boolean = false) {
    val live = enabled && !busy
    val shape = RoundedCornerShape(28.dp)
    Box(
        modifier
            .fillMaxWidth()
            .height(56.dp)
            .tvFocusRing(shape)
            .clip(shape)
            .background(if (enabled) Color.White else Color.White.copy(alpha = 0.14f))
            .clickable(enabled = live, role = Role.Button, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        if (busy) {
            CircularProgressIndicator(Modifier.size(22.dp), color = PillInk, strokeWidth = 2.5.dp)
        } else {
            Text(
                text,
                color = if (enabled) PillInk else Color.White.copy(alpha = 0.45f),
                style = TextStyle(fontFamily = SpaceGrotesk, fontWeight = FontWeight.Bold, fontSize = 17.sp, lineHeight = 20.sp, letterSpacing = (-0.1).sp),
            )
        }
    }
}

/** The second button: the same pill in glass. [danger] writes it in the theme's error colour with an error outline. */
@Composable
internal fun GlassPill(text: String, onClick: () -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true, height: Dp = 56.dp, danger: Boolean = false) {
    val shape = RoundedCornerShape(height / 2)
    val ink = if (danger) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onBackground
    Box(
        modifier
            .fillMaxWidth()
            .height(height)
            .tvFocusRing(shape)
            .clip(shape)
            .background(if (danger) Color.Transparent else StashTheme.extendedColors.glassBackgroundHover)
            .border(1.dp, if (danger) ink.copy(alpha = 0.55f) else StashTheme.extendedColors.glassBorderBright, shape)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text,
            color = ink.copy(alpha = if (enabled) 1f else 0.45f),
            style = TextStyle(fontFamily = SpaceGrotesk, fontWeight = FontWeight.Bold, fontSize = if (height < 56.dp) 15.sp else 17.sp, lineHeight = 20.sp),
        )
    }
}

/** A quiet line to press under the pill ("Skip for now"). 48dp tall. */
@Composable
internal fun QuietLink(text: String, onClick: () -> Unit, modifier: Modifier = Modifier, danger: Boolean = false, enabled: Boolean = true) {
    Box(
        modifier
            .heightIn(min = 48.dp)
            .clip(RoundedCornerShape(24.dp))
            .tvFocusRing(RoundedCornerShape(24.dp))
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .padding(horizontal = 12.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text,
            color = if (danger) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
            style = TextStyle(fontFamily = Inter, fontWeight = FontWeight.Medium, fontSize = 15.sp, lineHeight = 20.sp),
        )
    }
}

/** A glass chip with an icon (Save, Copy). 48dp tall; [weight] it in a row of two. */
@Composable
internal fun RowScope.GlassChip(text: String, icon: ImageVector, onClick: () -> Unit) {
    val shape = RoundedCornerShape(24.dp)
    Row(
        Modifier
            .weight(1f)
            .height(48.dp)
            .tvFocusRing(shape)
            .clip(shape)
            .background(StashTheme.extendedColors.glassBackgroundHover)
            .border(1.dp, StashTheme.extendedColors.glassBorderBright, shape)
            .clickable(role = Role.Button, onClick = onClick),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center,
    ) {
        Icon(icon, contentDescription = null, tint = MaterialTheme.colorScheme.onBackground, modifier = Modifier.size(18.dp))
        Spacer(Modifier.width(8.dp))
        Text(
            text,
            color = MaterialTheme.colorScheme.onBackground,
            style = TextStyle(fontFamily = Inter, fontWeight = FontWeight.SemiBold, fontSize = 15.sp, lineHeight = 20.sp),
        )
    }
}

// ------------------------------------------------------------------------------------------------ the big field

/**
 * The big field: no box, just the listener's words on an underline that turns white with focus. Controlled: the caller
 * keeps [value] in synchronous state and sets it in [onValueChange] (a value round-tripped through a flow drops characters).
 *
 * @param mono a recovery code: the system's monospace, a little smaller.
 * @param trailing the eye of a password field.
 */
@Composable
internal fun BigField(
    label: String,
    value: String,
    onValueChange: (String) -> Unit,
    modifier: Modifier = Modifier,
    placeholder: String = "",
    centered: Boolean = false,
    mono: Boolean = false,
    visualTransformation: VisualTransformation = VisualTransformation.None,
    keyboardOptions: KeyboardOptions = KeyboardOptions.Default,
    keyboardActions: KeyboardActions = KeyboardActions.Default,
    trailing: (@Composable () -> Unit)? = null,
) {
    val interaction = remember { MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()
    val ink = MaterialTheme.colorScheme.onBackground
    val style = TextStyle(
        color = ink,
        fontFamily = if (mono) FontFamily.Monospace else SpaceGrotesk,
        fontWeight = FontWeight.SemiBold,
        fontSize = if (mono) 22.sp else 30.sp,
        lineHeight = if (mono) 28.sp else 36.sp,
        letterSpacing = if (mono) 2.sp else (-0.4).sp,
        textAlign = if (centered) TextAlign.Center else TextAlign.Start,
    )
    Column(modifier.fillMaxWidth(), horizontalAlignment = if (centered) Alignment.CenterHorizontally else Alignment.Start) {
        Eyebrow(label, Modifier.clearAndSetSemantics { })
        Spacer(Modifier.height(10.dp))
        Row(Modifier.fillMaxWidth().heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
            BasicTextField(
                value = value,
                onValueChange = onValueChange,
                modifier = Modifier.weight(1f).semantics { contentDescription = label },
                textStyle = style,
                singleLine = true,
                cursorBrush = SolidColor(Color.White),
                visualTransformation = visualTransformation,
                keyboardOptions = keyboardOptions,
                keyboardActions = keyboardActions,
                interactionSource = interaction,
                decorationBox = { inner ->
                    Box(contentAlignment = if (centered) Alignment.Center else Alignment.CenterStart) {
                        if (value.isEmpty()) Text(placeholder, style = style.copy(color = Color.White.copy(alpha = 0.28f)), maxLines = 1)
                        inner()
                    }
                },
            )
            if (trailing != null) trailing()
        }
        Spacer(Modifier.height(6.dp))
        Box(Modifier.fillMaxWidth().height(2.dp).background(if (focused) Color.White else StashGlassBorderBright))
    }
}

/** What a field says under itself: plain, good (the theme's success) or bad (its error). Announced when it changes. */
@Composable
internal fun FieldSay(text: String, tone: SayTone, modifier: Modifier = Modifier, centered: Boolean = false) {
    Text(
        text,
        modifier = modifier.fillMaxWidth().heightIn(min = 22.dp).semantics { liveRegionPolite() },
        textAlign = if (centered) TextAlign.Center else TextAlign.Start,
        color = when (tone) {
            SayTone.PLAIN -> MaterialTheme.colorScheme.onSurfaceVariant
            SayTone.GOOD -> StashTheme.extendedColors.success
            SayTone.BAD -> MaterialTheme.colorScheme.error
        },
        style = TextStyle(fontFamily = Inter, fontWeight = FontWeight.Normal, fontSize = 14.sp, lineHeight = 20.sp),
    )
}

internal enum class SayTone { PLAIN, GOOD, BAD }

private fun androidx.compose.ui.semantics.SemanticsPropertyReceiver.liveRegionPolite() {
    with(this) { this[androidx.compose.ui.semantics.SemanticsProperties.LiveRegion] = androidx.compose.ui.semantics.LiveRegionMode.Polite }
}

/** Ten marks that fill as a password grows, green once it is long enough. Decoration: [FieldSay] says the same in words. */
@Composable
internal fun LengthMeter(filled: Int, total: Int, modifier: Modifier = Modifier) {
    val full = filled >= total
    Row(modifier.fillMaxWidth().clearAndSetSemantics { }, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
        for (i in 0 until total) {
            val on = i < filled
            Box(
                Modifier
                    .weight(1f)
                    .height(5.dp)
                    .background(
                        when {
                            on && full -> StashTheme.extendedColors.success
                            on -> Color.White
                            else -> Color.White.copy(alpha = 0.16f)
                        },
                        RoundedCornerShape(3.dp),
                    ),
            )
        }
    }
}

// ------------------------------------------------------------------------------------------------ the choice

/**
 * A choice as a picture, not a radio button: the words on the left, a fan of the listener's covers on the right.
 *
 * The words never sit on a cover: their column ends [TILE_GAP] before the art starts to show ([tileLayout]), and the veil is
 * solid ground under them and fades only over the art. A tile too narrow for both slides its fan right, off the tile's edge,
 * rather than squeeze the words; words longer than the tile (a large font) make it taller rather than spill out of it.
 *
 * @param selected true: outlined in white with a tick. false: dimmed, because the other one is chosen. null: nothing is
 *   chosen yet, so neither is marked.
 * @param hush the covers are out of focus behind a lock ("Keep it private").
 * @param small a shorter tile, three in a column (the likes question).
 * @param fan how many covers to show (3, 2 or 1).
 */
@Composable
internal fun ChoiceTile(
    title: String,
    body: String,
    selected: Boolean?,
    covers: List<String>,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    hush: Boolean = false,
    small: Boolean = false,
    fan: Int = 3,
    shift: Int = 0,
    lock: ImageVector? = null,
) {
    val shape = RoundedCornerShape(if (small) 20.dp else 24.dp)
    val chosen = stringResource(R.string.account_cd_chosen)
    val notChosen = stringResource(R.string.account_cd_not_chosen)
    BoxWithConstraints(
        modifier
            .fillMaxWidth()
            .heightIn(min = if (small) 112.dp else 184.dp)
            .graphicsLayer { alpha = if (selected == false) 0.62f else 1f }
            .then(if (selected == true) Modifier.border(2.dp, Color.White, RoundedCornerShape(if (small) 23.dp else 27.dp)).padding(5.dp) else Modifier.padding(5.dp))
            .clip(shape)
            .background(TileGround)
            .tvFocusRing(shape)
            .clickable(role = Role.RadioButton, onClick = onClick)
            .semantics(mergeDescendants = true) {
                this.selected = selected == true
                stateDescription = if (selected == true) chosen else notChosen
            },
    ) {
        val fanGeometry = if (small) SMALL_FAN else LARGE_FAN
        val shown = when (fan) {
            1 -> listOf(2)
            2 -> listOf(0, 1)
            else -> listOf(0, 1, 2)
        }
        val layout = tileLayout(maxWidth, fanGeometry, shown)
        // The covers, on the right.
        val artShape = RoundedCornerShape(if (small) 12.dp else 14.dp)
        Box(Modifier.matchParentSize()) {
            Box(
                Modifier
                    .align(Alignment.CenterEnd)
                    .fillMaxHeight()
                    .width(fanGeometry.width)
                    .offset(x = fanGeometry.bleed + layout.slide)
                    .then(if (hush) Modifier.blur(9.dp).alpha(0.8f) else Modifier),
            ) {
                for (i in shown) {
                    CoverTile(
                        coverAt(covers, i + shift),
                        i + shift,
                        Modifier
                            .align(Alignment.CenterEnd)
                            .offset(x = -fanGeometry.rights[i], y = fanGeometry.tops[i] - 8.dp)
                            .size(fanGeometry.art)
                            .rotate(fanGeometry.turns[i])
                            .shadow(10.dp, artShape)
                            .clip(artShape),
                    )
                }
            }
        }
        // The veil: solid ground under the words and the gap after them, then a fade over the covers' left edge. A large
        // tile's back cover lies under it, as the mockup's does; nothing of a cover shows behind a word.
        val solidTo = ((layout.wordsEnd + TILE_GAP / 2) / maxWidth).coerceIn(0f, 1f)
        val clearAt = ((layout.wordsEnd + TILE_GAP / 2 + fanGeometry.fade) / maxWidth).coerceIn(solidTo, 1f)
        Box(
            Modifier.matchParentSize().background(
                Brush.horizontalGradient(
                    0f to TileGround,
                    solidTo to TileGround,
                    (solidTo + (clearAt - solidTo) * 0.45f) to TileGround.copy(alpha = 0.55f),
                    clearAt to Color.Transparent,
                ),
            ),
        )
        if (lock != null) {
            Box(
                Modifier
                    .align(Alignment.CenterEnd)
                    .padding(end = if (small) 40.dp else 62.dp)
                    .size(if (small) 48.dp else 64.dp)
                    .background(Color.White.copy(alpha = 0.14f), CircleShape)
                    .border(1.dp, Color.White.copy(alpha = 0.28f), CircleShape),
                contentAlignment = Alignment.Center,
            ) {
                Icon(lock, contentDescription = null, tint = Color.White, modifier = Modifier.size(if (small) 22.dp else 28.dp))
            }
        }
        Column(
            Modifier
                .align(Alignment.CenterStart)
                .padding(start = fanGeometry.start, top = TILE_WORDS_PAD_V, bottom = TILE_WORDS_PAD_V)
                .width(layout.wordsWidth),
            verticalArrangement = Arrangement.spacedBy(if (small) 4.dp else 6.dp),
        ) {
            Text(
                title,
                color = MaterialTheme.colorScheme.onBackground,
                style = TextStyle(fontFamily = SpaceGrotesk, fontWeight = FontWeight.Bold, fontSize = if (small) 18.sp else 21.sp, lineHeight = if (small) 21.sp else 24.sp, letterSpacing = (-0.3).sp),
            )
            Text(
                body,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = TextStyle(fontFamily = Inter, fontWeight = FontWeight.Normal, fontSize = if (small) 13.sp else 14.sp, lineHeight = if (small) 18.sp else 20.sp),
            )
        }
        if (selected == true) {
            Box(
                Modifier.align(Alignment.TopEnd).padding(top = if (small) 10.dp else 12.dp, end = if (small) 12.dp else 14.dp).size(28.dp).shadow(4.dp, CircleShape).background(Color.White, CircleShape),
                contentAlignment = Alignment.Center,
            ) {
                Icon(Icons.Rounded.Check, contentDescription = null, tint = PillInk, modifier = Modifier.size(18.dp))
            }
        }
    }
}

/**
 * Where a choice tile's covers sit (mockup `.opt .art`, `.opt.s .art`): the art box's [width] and how far it [bleed]s past
 * the tile's right edge; each cover's size ([art]), distance from the art box's right edge ([rights]), drop ([tops]) and
 * tilt ([turns]); where the words start ([start]) and the narrowest and widest they may be; and how long the veil's fade
 * over the art is ([fade]).
 */
private class FanGeometry(
    val width: Dp,
    val bleed: Dp,
    val art: Dp,
    val rights: List<Dp>,
    val tops: List<Dp>,
    val turns: List<Float>,
    val start: Dp,
    val minWords: Dp,
    val maxWords: Dp,
    val fade: Dp,
    /** A large tile's back cover sits under the veil (the mockup's does), so the words may reach the cover in front of it. */
    val backUnderVeil: Boolean,
)

private val FAN_TURNS = listOf(-11f, -2f, 9f)

private val LARGE_FAN = FanGeometry(
    width = 230.dp, bleed = 22.dp, art = 128.dp, rights = listOf(104.dp, 50.dp, 0.dp), tops = listOf(18.dp, 0.dp, 16.dp),
    turns = FAN_TURNS, start = 20.dp, minWords = 140.dp, maxWords = 172.dp, fade = 56.dp, backUnderVeil = true,
)

private val SMALL_FAN = FanGeometry(
    width = 170.dp, bleed = 14.dp, art = 84.dp, rights = listOf(78.dp, 40.dp, 0.dp), tops = listOf(10.dp, 0.dp, 10.dp),
    turns = FAN_TURNS, start = 16.dp, minWords = 132.dp, maxWords = 196.dp, fade = 28.dp, backUnderVeil = false,
)

/** Clear ground between a tile's words and the first cover that shows. */
private val TILE_GAP = 8.dp

/** Above and below a tile's words, so words that outgrow the tile make it taller with room to spare. */
private val TILE_WORDS_PAD_V = 12.dp

/** How wide a tile's words are, where they end, and how far the fan slides right to make room for them (none on a phone). */
private class TileLayout(val wordsWidth: Dp, val wordsEnd: Dp, val slide: Dp)

/**
 * Lays out a choice tile [tile] wide: the words end [TILE_GAP] before the first cover that shows (a large tile's back cover
 * excepted: it lies under the veil). A tile so narrow that the words would fall under [FanGeometry.minWords] keeps them at
 * that and slides the fan right instead, further off the tile's edge.
 */
private fun tileLayout(tile: Dp, f: FanGeometry, shown: List<Int>): TileLayout {
    val first = if (f.backUnderVeil && shown.size > 1) shown[1] else shown.first()
    // A tilted square's bounding box is wider than the square by art x (|sin| + cos - 1), half on each side.
    val turn = Math.toRadians(f.turns[first].toDouble())
    val spread = f.art * ((abs(sin(turn)) + cos(turn) - 1.0) / 2.0).toFloat()
    val artLeft = tile + f.bleed - f.rights[first] - f.art - spread
    val words = (artLeft - TILE_GAP - f.start).coerceIn(f.minWords, f.maxWords)
    val wordsEnd = f.start + words
    return TileLayout(words, wordsEnd, slide = (wordsEnd + TILE_GAP - artLeft).coerceAtLeast(0.dp))
}

// ------------------------------------------------------------------------------------------------ the recovery card

/**
 * The recovery code as a card worth keeping: the wordmark, whose it is, and the code in six groups of four. The whole card
 * reads as one thing to a screen reader: the name, then the code group by group.
 */
@Composable
internal fun RecoveryCard(name: String, groups: List<String>, covers: List<String>, modifier: Modifier = Modifier) {
    val shape = RoundedCornerShape(26.dp)
    val spoken = stringResource(R.string.account_cd_recovery_code, name, groups.joinToString(", ") { it.toList().joinToString(" ") })
    Box(
        modifier
            .fillMaxWidth()
            .shadow(24.dp, shape)
            .clip(shape)
            .background(TileGround)
            .border(1.dp, StashTheme.extendedColors.glassBorderBright, shape)
            .clearAndSetSemantics { contentDescription = spoken },
    ) {
        Box(Modifier.matchParentSize()) { CoverGlow(covers, strength = 0.5f, shift = 3) }
        Box(Modifier.matchParentSize().background(Brush.linearGradient(listOf(Color(0x590A0A12), Color(0xD10A0A12)))))
        Column(Modifier.padding(start = 20.dp, end = 20.dp, top = 20.dp, bottom = 18.dp), verticalArrangement = Arrangement.spacedBy(18.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                Wordmark(height = 22.dp)
                Eyebrow(stringResource(R.string.account_recovery_code_label))
            }
            Text(
                name,
                color = MaterialTheme.colorScheme.onBackground,
                style = TextStyle(fontFamily = SpaceGrotesk, fontWeight = FontWeight.Bold, fontSize = 22.sp, lineHeight = 24.sp, letterSpacing = (-0.3).sp),
            )
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                for (row in groups.chunked(3)) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        for (group in row) {
                            Box(
                                Modifier
                                    .weight(1f)
                                    .height(48.dp)
                                    .background(Color.Black.copy(alpha = 0.36f), RoundedCornerShape(12.dp))
                                    .border(1.dp, Color.White.copy(alpha = 0.14f), RoundedCornerShape(12.dp)),
                                contentAlignment = Alignment.Center,
                            ) {
                                Text(
                                    group,
                                    color = MaterialTheme.colorScheme.onBackground,
                                    style = TextStyle(fontFamily = FontFamily.Monospace, fontWeight = FontWeight.SemiBold, fontSize = 19.sp, lineHeight = 22.sp, letterSpacing = 2.sp),
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

/** A warning in the theme's warning colour: read before "Skip anyway". */
@Composable
internal fun Caution(text: String, modifier: Modifier = Modifier) {
    val warn = StashTheme.extendedColors.warning
    Text(
        text,
        modifier = modifier
            .fillMaxWidth()
            .background(warn.copy(alpha = 0.08f), RoundedCornerShape(16.dp))
            .border(1.dp, warn.copy(alpha = 0.38f), RoundedCornerShape(16.dp))
            .padding(horizontal = 14.dp, vertical = 12.dp)
            .semantics { liveRegionPolite() },
        color = Color(0xFFFDE68A),
        style = TextStyle(fontFamily = Inter, fontWeight = FontWeight.Normal, fontSize = 14.sp, lineHeight = 20.sp),
    )
}

/** How long a screen change takes: the theme's medium duration. */
internal const val ACCOUNT_STEP_MS = StashMotion.SCREEN_SWAP_MS
