package com.stash.core.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage

/** A playlist made for the listener from their own listening (core:data's `MadeForYou.SOURCE_PREFIX`). */
fun isMadeForYou(sourceId: String): Boolean = sourceId.startsWith(MADE_FOR_YOU_PREFIX)

// A copy of core:data's key, which core:ui can't see; core:data's MadeForYouTest pins the original to this string.
internal const val MADE_FOR_YOU_PREFIX = "opus_"

/**
 * The picture of a playlist made for the listener, wherever one is listed: its first records in a small pile on
 * their own blurred colour, the same picture its page opens with. It is what tells these apart from every other
 * playlist, so Home's row and Library's grid both draw it. [record] is the front record's side.
 */
@Composable
fun MadePlaylistCover(covers: List<String>, modifier: Modifier = Modifier, record: Dp = 66.dp, lift: Dp = 0.dp) {
    Box(modifier, contentAlignment = Alignment.Center) {
        BlurredCoverBackdrop(covers.firstOrNull(), Modifier.fillMaxSize())
        val side = record * 0.85f
        Record(covers.getOrNull(1), side, Modifier.offset(x = -record * 0.42f, y = 5.dp - lift).rotate(-10f))
        Record(covers.getOrNull(2), side, Modifier.offset(x = record * 0.42f, y = 5.dp - lift).rotate(9f))
        Record(covers.getOrNull(0), record, Modifier.offset(y = -lift))
    }
}

@Composable
private fun Record(model: String?, size: Dp, modifier: Modifier) {
    val shape = RoundedCornerShape(5.dp)
    Box(modifier.shadow(8.dp, shape).size(size).clip(shape).background(Color(0xFF1B1B24))) {
        if (model != null) AsyncImage(model = model, contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
    }
}
