package com.stash.core.ui.ambient

import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp

/*
 * The playing album's colour as a cover ground, for a tile that has no art of its own (the Liked card,
 * an artless mix, a card with no cover). Pass the theme's accent fill (MaterialTheme.colorScheme.secondary,
 * with onSecondary for a glyph on it): it follows the mood while a song plays and is the neutral grey
 * when nothing does or when the user picked Album colours: Neutral. Purple used to stand in here; D9
 * (2026-11-01) removed it.
 */

/** How far the gradient's far corner moves toward black. */
private const val ATMOSPHERE_DEEPEN = 0.35f

/**
 * The accent's cover gradient: [accent] at the top-left, [ATMOSPHERE_DEEPEN] deeper at the bottom-right.
 * Darker only, so the on-accent glyph that holds 4.5:1 on the accent still reads on it.
 */
fun atmosphereBrush(accent: Color): Brush =
    Brush.linearGradient(listOf(accent, lerp(accent, Color.Black, ATMOSPHERE_DEEPEN)))

/** Paints [atmosphereBrush] of [accent] behind the content. Clip first for a shape. */
fun Modifier.atmosphereBackground(accent: Color): Modifier =
    drawBehind { drawRect(atmosphereBrush(accent)) }
