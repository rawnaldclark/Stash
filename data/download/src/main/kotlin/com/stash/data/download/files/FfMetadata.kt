package com.stash.data.download.files

import com.stash.core.data.library.FileWords

/** The names a tag pass over an edited song's file writes: null leaves the file's own, "" takes it away. */
data class WordChange(val title: String? = null, val artist: String? = null, val album: String? = null, val albumArtist: String? = null) {
    val isEmpty: Boolean get() = this == NONE

    companion object {
        val NONE = WordChange()

        /** What a file that says [now] needs to say [goal]. */
        fun between(now: FileWords, goal: FileWords) = WordChange(
            title = goal.title.takeIf { it != now.title },
            artist = goal.artist.takeIf { it != now.artist },
            album = goal.album.takeIf { it != now.album },
            albumArtist = goal.albumArtist.takeIf { it != now.albumArtist },
        )
    }
}

/** ffmpeg's own text form of a file's tags (its `ffmetadata` format): "key=value" lines, `=`, `;`, `#`, `\` and line ends escaped. */
internal object FfMetadata {
    /** What ffmpeg is told to write [audio]'s tags out to [text]. Ogg and Opus files carry theirs on the audio stream. */
    fun args(audio: String, text: String, onStream: Boolean): List<String> =
        listOf("-i", audio, "-map_metadata", if (onStream) "0:s:a:0" else "0", "-f", "ffmetadata", "-y", text)

    /** The names in [text]; a tag's name is read whatever its case, and the first of a repeated one counts. */
    fun names(text: String): FileWords {
        val tags = HashMap<String, String>()
        for (line in lines(text)) {
            if (line.startsWith("[")) break // chapters and streams follow
            if (line.startsWith(";") || line.startsWith("#")) continue
            val at = line.indices.firstOrNull { line[it] == '=' && !escaped(line, it) } ?: continue
            tags.putIfAbsent(plain(line.substring(0, at)).lowercase(), plain(line.substring(at + 1)))
        }
        return FileWords(
            title = tags["title"].orEmpty(),
            artist = tags["artist"].orEmpty(),
            album = tags["album"].orEmpty(),
            albumArtist = (tags["album_artist"] ?: tags["albumartist"]).orEmpty(),
        )
    }

    /** [text]'s lines; a line end inside a value is escaped, and stays in it. */
    private fun lines(text: String): List<String> {
        val lines = mutableListOf<String>()
        var from = 0
        for (i in text.indices) if (text[i] == '\n' && !escaped(text, i)) {
            lines += text.substring(from, i).removeSuffix("\r")
            from = i + 1
        }
        return if (from < text.length) lines + text.substring(from) else lines
    }

    /** An odd number of backslashes stands before [at]. */
    private fun escaped(text: String, at: Int): Boolean {
        var i = at - 1
        while (i >= 0 && text[i] == '\\') i--
        return (at - 1 - i) % 2 == 1
    }

    private fun plain(value: String): String = buildString {
        var i = 0
        while (i < value.length) {
            if (value[i] == '\\' && i + 1 < value.length) i++
            append(value[i++])
        }
    }
}
