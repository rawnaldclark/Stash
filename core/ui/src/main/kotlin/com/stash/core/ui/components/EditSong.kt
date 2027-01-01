package com.stash.core.ui.components

import androidx.compose.runtime.compositionLocalOf
import com.stash.core.model.MusicSource
import com.stash.core.model.Track
import com.stash.core.model.isScannedSong

/**
 * Opens Edit details for a song: its title, artist, album and cover. The app provides it for every song menu; the entry hides
 * while it's null, like [LocalPostToCommunity].
 */
val LocalEditSong = compositionLocalOf<((Track) -> Unit)?> { null }

/**
 * Whether [track]'s menu offers Edit details: a song with a row in the library. Not an All Songs file (Stash changes nothing of
 * those), nor a song in the listener's own cloud, which takes its names from its file there.
 */
fun canEditSong(track: Track): Boolean = track.id > 0 && !track.isScannedSong && track.source != MusicSource.CLOUD && track.source != MusicSource.DEVICE
