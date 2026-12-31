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
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import com.stash.core.ui.components.record.MixPicture

/** A playlist made for the listener from their own listening (core:data's `MadeForYou.SOURCE_PREFIX`). */
fun isMadeForYou(sourceId: String): Boolean = sourceId.startsWith(MADE_FOR_YOU_PREFIX)

// A copy of core:data's key, which core:ui can't see; core:data's MadeForYouTest pins the original to this string.
internal const val MADE_FOR_YOU_PREFIX = "opus_"

/**
 * The picture of a playlist Stash Bot made, wherever one is listed: its record half out of its sleeve on their own blurred color, as its
 * page opens with. It is what tells these apart from every other playlist, so Home's row and Library's grid both draw it. [record]
 * is the sleeve's side.
 */
@Composable
fun MadePlaylistCover(covers: List<String>, modifier: Modifier = Modifier, record: Dp = 70.dp, lift: Dp = 0.dp) {
    Box(modifier, contentAlignment = Alignment.Center) {
        BlurredCoverBackdrop(covers.firstOrNull(), Modifier.fillMaxSize())
        MixPicture(covers, emptyList(), size = record, modifier = Modifier.offset(x = record * .33f, y = -lift))
        Sleeve(covers.getOrNull(0), record, Modifier.offset(x = -record * .28f, y = -lift))
    }
}

@Composable
private fun Sleeve(model: String?, size: Dp, modifier: Modifier) {
    val shape = RoundedCornerShape(5.dp)
    Box(modifier.shadow(8.dp, shape).size(size).clip(shape).background(Color(0xFF1B1B24))) {
        if (model != null) AsyncImage(model = model, contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
    }
}
