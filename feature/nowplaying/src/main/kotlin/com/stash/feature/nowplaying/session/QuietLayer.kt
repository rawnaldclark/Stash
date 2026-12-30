package com.stash.feature.nowplaying.session

import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.GraphicsLayerScope
import androidx.compose.ui.layout.layout

/**
 * `graphicsLayer { }` for something that lies over the player's buttons without being one.
 *
 * With a screen reader on, a finger exploring the screen stops at the topmost node that has any semantics where it
 * touches, whether or not they say anything, and what is under that node is never found. In Compose, `graphicsLayer`,
 * `background` and `border` all carry semantics (the shape they draw), as `clearAndSetSemantics { }` and every Text do.
 * So what fills the player in a session uses none of them: this in place of the first, and `drawBehind` for the rest.
 */
internal fun Modifier.quietLayer(block: GraphicsLayerScope.() -> Unit): Modifier = layout { measurable, constraints ->
    val placeable = measurable.measure(constraints)
    layout(placeable.width, placeable.height) { placeable.placeWithLayer(0, 0, layerBlock = block) }
}
