package com.stash.core.ui.components

import androidx.compose.foundation.text.TextAutoSize
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp

/**
 * A label on one line in a place whose size is fixed (the tab bar's). Where it would not fit, with large text or a long
 * word, it gets smaller instead of losing letters. At the usual text size it is [style], as it stands.
 */
@Composable
fun FittedLabel(text: String, style: TextStyle, color: Color, modifier: Modifier = Modifier) {
    Text(
        text = text,
        // The line goes with the letters: in sp it would keep its height, and no size would fit a low place.
        style = style.copy(lineHeight = (style.lineHeight.value / style.fontSize.value).em),
        color = color,
        maxLines = 1,
        softWrap = false,
        autoSize = TextAutoSize.StepBased(minFontSize = 6.sp, maxFontSize = style.fontSize),
        modifier = modifier,
    )
}
