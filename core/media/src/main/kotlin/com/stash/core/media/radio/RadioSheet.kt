package com.stash.core.media.radio

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import javax.inject.Inject
import javax.inject.Singleton

/** One thing a station starts from, as the Start a radio sheet shows it: a chip with a cover and a name. */
sealed interface RadioPick {
    /** Tells two picks apart in the sheet: tapping the same song twice is one seed. */
    val key: String
    val label: String
    val artUrl: String?

    data class Song(val title: String, val artist: String, val ytVideoId: String? = null, override val artUrl: String? = null) : RadioPick {
        override val key: String get() = "song:${artist.lowercase()}\u0002${title.lowercase()}"
        override val label: String get() = title
    }

    data class Artist(val name: String, val ytBrowseId: String? = null, override val artUrl: String? = null) : RadioPick {
        override val key: String get() = "artist:${name.lowercase()}"
        override val label: String get() = name
    }

    data class Playlist(val id: Long, val name: String, override val artUrl: String? = null) : RadioPick {
        override val key: String get() = "playlist:$id"
        override val label: String get() = name
    }
}

/**
 * A request to open the sheet from [from]. [keepCurrent]: [from] is the song playing now, so a station from it
 * carries on from where the song is instead of starting it again.
 */
data class RadioSheetRequest(val from: RadioPick, val keepCurrent: Boolean = false)

/**
 * The way to "Start a radio" (recommendations v2, the sheet the owner picked on 2026-12-05). Every radio button in
 * the app calls [open] with what it was tapped on; the app shows one sheet over everything, where more can be added
 * and the reach chosen, and the station starts from there.
 *
 * Autoplay and Listen Together never come through here: they start stations themselves, with no sheet.
 */
@Singleton
class RadioSheet @Inject constructor() {

    private val _request = MutableStateFlow<RadioSheetRequest?>(null)

    /** The open request, or null while the sheet is closed. */
    val request: StateFlow<RadioSheetRequest?> = _request.asStateFlow()

    fun open(from: RadioPick, keepCurrent: Boolean = false) {
        _request.value = RadioSheetRequest(from, keepCurrent)
    }

    fun close() {
        _request.value = null
    }
}
