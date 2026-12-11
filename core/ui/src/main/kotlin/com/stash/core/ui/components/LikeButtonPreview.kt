package com.stash.core.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import com.stash.core.ui.theme.StashTheme

/** Both states at the smallest row size (22.dp, the record song row) and at Now Playing's (26.dp). */
@Preview(showBackground = true, backgroundColor = 0xFF121212)
@Composable
private fun LikeButtonStatesPreview() {
    StashTheme(darkTheme = true) {
        Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
            LikeButton(isLiked = false, onTap = {}, size = 22.dp)
            LikeButton(isLiked = true, onTap = {}, size = 22.dp)
            LikeButton(isLiked = false, onTap = {}, size = 26.dp, unlikedTint = Color.White.copy(alpha = 0.7f))
            LikeButton(isLiked = true, onTap = {}, size = 26.dp, likedTint = Color(0xFFE8A04A), likedInk = Color(0xFF121212))
        }
    }
}

/** Over a busy cover-like ground (Now Playing). */
@Preview
@Composable
private fun LikeButtonOverArtPreview() {
    StashTheme(darkTheme = true) {
        Row(Modifier.background(Color(0xFF3A5A7A)).padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
            LikeButton(isLiked = false, onTap = {}, size = 26.dp, unlikedTint = Color.White.copy(alpha = 0.7f))
            LikeButton(isLiked = true, onTap = {}, size = 26.dp, likedTint = Color(0xFFFFC857), likedInk = Color(0xFF121212))
        }
    }
}
