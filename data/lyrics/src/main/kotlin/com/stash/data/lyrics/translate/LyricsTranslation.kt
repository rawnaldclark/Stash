package com.stash.data.lyrics.translate

/** Why lyrics couldn't be translated. */
enum class TranslationProblem {
    /** The model couldn't be fetched. */
    DOWNLOAD,

    /** The phone has no room for the model. */
    NO_ROOM,

    /** Android System WebView is too old. */
    WEBVIEW,

    /** The translator stopped, for want of memory most likely. */
    ENGINE,
}

/** One song's lyrics on their way into the reader's language. Languages are the models' names for them ([translationLanguageName]). */
sealed interface LyricsTranslation {
    /** Nothing to translate, or not asked to. */
    data object None : LyricsTranslation

    /** They are in the reader's language already. */
    data class SameLanguage(val language: String) : LyricsTranslation

    /** Stash can't tell which language they are in; the reader can. */
    data object UnknownLanguage : LyricsTranslation

    /** There is no model for this language. */
    data class NoModel(val from: String, val to: String) : LyricsTranslation

    /** The model isn't on the phone. Fetching it is the reader's to start. */
    data class NeedsDownload(val from: String, val to: String, val bytes: Long) : LyricsTranslation

    data class Downloading(val from: String, val to: String, val doneBytes: Long, val totalBytes: Long) : LyricsTranslation

    /** [lines] are the translations so far, by the original line, trimmed; all of them once [complete]. */
    data class Translated(
        val from: String,
        val to: String,
        val lines: Map<String, String>,
        val complete: Boolean,
    ) : LyricsTranslation

    data class Failed(val from: String, val to: String, val problem: TranslationProblem) : LyricsTranslation
}
