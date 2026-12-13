package com.stash.core.data.radio

/** What the user tapped to start a station. */
sealed interface RadioSeed {
    /** Artist radio — seeded from an artist. [ytBrowseId] is known when started
     *  from the artist profile (skips a resolveArtist hop); null otherwise. */
    data class Artist(val name: String, val ytBrowseId: String? = null) : RadioSeed

    /** Song radio — seeded from a specific track. */
    data class Song(val title: String, val artist: String, val ytVideoId: String? = null) : RadioSeed

    /**
     * Radio from several songs and artists: a selection, or a playlist turned into its songs (recommendations v2).
     * [label] names the station in the queue ("Fade Into You + 2 more", a playlist's name). An engine that only
     * knows one seed starts from [first].
     */
    data class Many(val songs: List<Song>, val artists: List<Artist> = emptyList(), val label: String) : RadioSeed {
        init { require(songs.isNotEmpty() || artists.isNotEmpty()) { "a station needs a seed" } }

        /** The first seed: the first song, else the first artist. */
        fun first(): RadioSeed = songs.firstOrNull() ?: artists.first()
    }
}
