package com.stash.data.lyrics.translate

import android.content.Context
import android.util.Log
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Translates lyrics on the phone. The words never leave it: the language is guessed here ([LanguageGuess]), the model is
 * fetched once, when the reader says so ([TranslationModelStore]), and the translating is done here ([TranslationEngine]).
 *
 * [translate] follows one song: what it needs, how far a download is, then the lines as they come. A finished song is kept,
 * so opening its lyrics again shows them at once.
 */
@Singleton
class LyricsTranslator @Inject internal constructor(
    @ApplicationContext private val context: Context,
    private val store: TranslationModelStore,
    private val engine: TranslationEngine,
) {
    private class Known(val catalogue: ModelCatalogue, val guess: LanguageGuess)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val loading = Mutex()
    @Volatile private var known: Known? = null

    /** The two lists in assets/translate, read the first time anyone asks. */
    private suspend fun known(): Known = known ?: loading.withLock {
        known ?: with(context.assets) {
            fun text(name: String) = open("translate/$name").use { it.readBytes() }.decodeToString()
            Known(ModelCatalogue(text("models.txt")), LanguageGuess(text("languages.txt")))
        }.also {
            store.look(it.catalogue)
            known = it
        }
    }

    /** Whether this phone can translate at all. The answer doesn't change while the app runs. */
    val available: Flow<Boolean> = flow { emit(engine.supported()) }.flowOn(Dispatchers.IO)

    /** The languages lyrics can be put into, and the one [locale] stands for (English where there is no model for it). */
    suspend fun targets(): List<String> = known().catalogue.targets
    suspend fun sources(): List<String> = known().catalogue.sources
    suspend fun targetFor(locale: Locale): String = modelLanguage(locale, targets()) ?: ENGLISH

    /** The models on the phone, by name ("es-en"), with their sizes. */
    val stored: Flow<Map<String, Long>> = flow { known(); emitAll(store.stored.filterNotNull()) }.flowOn(Dispatchers.IO)

    suspend fun delete(pair: String) = store.delete(pair)

    // ── One song ──

    /** What the reader said a song is in, where the guess was wrong or there was none. By the song's words. */
    private val chosen = MutableStateFlow<Map<String, String>>(emptyMap())
    private val attempts = MutableStateFlow(0)

    /**
     * [lines] in [to], as far as that is. [keep] false keeps the translation in memory only: the lyrics' provider doesn't
     * let them be stored outside Stash's own lyrics. [sung] says which of [lines] is being sung: asked when the translating
     * starts (after a download, say), it goes from there to the end, then does what came before.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    fun translate(lines: List<String>, to: String, keep: Boolean, sung: () -> Int = { 0 }): Flow<LyricsTranslation> {
        val wanted = linesToTranslate(lines)
        if (wanted.isEmpty()) return flowOf(LyricsTranslation.None)
        val song = songKey(wanted)
        return combine(chosen.map { it[song] }.distinctUntilChanged(), attempts) { said, _ -> said }
            .flatMapLatest { said -> translate(song, wanted, said, to, keep) { linesToTranslate(startingAt(lines, sung())) } }
            .distinctUntilChanged()
            .flowOn(Dispatchers.IO)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    private fun translate(
        song: String,
        wanted: List<String>,
        said: String?,
        to: String,
        keep: Boolean,
        inOrder: () -> List<String>,
    ): Flow<LyricsTranslation> = flow {
        val before = kept(song, to)?.takeIf { said == null || it.from == said }
        if (before != null) {
            emit(LyricsTranslation.Translated(before.from, to, before.lines, complete = true))
            return@flow
        }
        val known = known()
        val from = said ?: known.guess.guess(wanted)
        if (from == null) {
            emit(LyricsTranslation.UnknownLanguage)
            return@flow
        }
        if (sameLanguage(from, to)) {
            emit(LyricsTranslation.SameLanguage(from))
            return@flow
        }
        val route = known.catalogue.route(from, to)
        if (route == null) {
            emit(LyricsTranslation.NoModel(from, to))
            return@flow
        }
        val name = routeName(from, to)
        val state = combine(store.stored.filterNotNull(), downloads) { here, going ->
            if (route.all { it.pair in here }) null
            else going[name] ?: LyricsTranslation.NeedsDownload(from, to, route.filterNot { it.pair in here }.sumOf { it.downloadBytes })
        }
        emitAll(
            state.distinctUntilChanged().flatMapLatest { waiting ->
                if (waiting != null) flowOf(waiting)
                else translated(route, inOrder().filter { known.guess.couldBe(from, it) }, from, to) { keep(song, to, Kept(from, it), keep) }
            },
        )
    }

    private fun translated(
        route: List<TranslationModel>,
        wanted: List<String>,
        from: String,
        to: String,
        onComplete: suspend (Map<String, String>) -> Unit,
    ): Flow<LyricsTranslation> = channelFlow {
        val done = LinkedHashMap<String, String>()
        suspend fun show(complete: Boolean) = send(LyricsTranslation.Translated(from, to, done.toMap(), complete))
        show(complete = false)
        try {
            var lines = wanted
            for ((step, model) in route.withIndex()) {
                val last = step == route.lastIndex
                lines = engine.with(model, { store.file(model, it) }) { translate ->
                    lines.chunked(LINES_AT_ONCE).flatMapIndexed { chunk, some ->
                        translate(some).also { answers ->
                            if (!last) return@also
                            answers.forEachIndexed { i, line ->
                                val original = wanted[chunk * LINES_AT_ONCE + i]
                                // A name or an "oh oh" comes back as it was: nothing to show under it.
                                if (line.isNotBlank() && !sameWords(line, original)) done[original] = line.trim()
                            }
                            show(complete = false)
                        }
                    }
                }
            }
            onComplete(done.toMap())
            show(complete = true)
        } catch (e: Exception) {
            if (e is CancellationException && e !is TimeoutCancellationException) throw e
            Log.w(TAG, "couldn't translate ${routeName(from, to)}: ${e.javaClass.simpleName}")
            val problem = if (e is EngineUnsupportedException) TranslationProblem.WEBVIEW else TranslationProblem.ENGINE
            send(LyricsTranslation.Failed(from, to, problem))
        }
    }

    /** The reader says what [lines] are in. */
    fun choose(lines: List<String>, from: String) {
        val song = songKey(linesToTranslate(lines))
        chosen.update { it + (song to from) }
    }

    /** Again, after a [LyricsTranslation.Failed]: the download where that is what failed, else the translating. */
    fun retry(failed: LyricsTranslation.Failed) {
        when (failed.problem) {
            TranslationProblem.DOWNLOAD, TranslationProblem.NO_ROOM -> download(failed.from, failed.to)
            TranslationProblem.WEBVIEW, TranslationProblem.ENGINE -> attempts.update { it + 1 }
        }
    }

    // ── Downloads: they go on when the lyrics are closed, one per route ──

    private val downloads = MutableStateFlow<Map<String, LyricsTranslation>>(emptyMap())
    private val fetching = ConcurrentHashMap<String, Job>()

    /** Fetches what is missing to go from one language to another. */
    fun download(from: String, to: String) {
        val name = routeName(from, to)
        fetching.compute(name) { _, going -> if (going?.isActive == true) going else scope.launch { fetch(name, from, to) } }
    }

    fun cancelDownload(from: String, to: String) {
        val name = routeName(from, to)
        fetching.remove(name)?.cancel()
        downloads.update { it - name }
    }

    private suspend fun fetch(name: String, from: String, to: String) {
        val route = known().catalogue.route(from, to)?.filterNot { it.pair in store.stored.value.orEmpty() } ?: return
        val total = route.sumOf { it.downloadBytes }
        var done = 0L
        var shown = -1L
        fun show(bytes: Long) {
            done += bytes
            // A step a percent, not one for every 8 KB.
            if (shown >= 0 && (done - shown) * 100 < total) return
            shown = done
            downloads.update { it + (name to LyricsTranslation.Downloading(from, to, done.coerceAtMost(total), total)) }
        }
        show(0)
        try {
            for (model in route) store.fetch(model, ::show)
            downloads.update { it - name }
        } catch (e: CancellationException) {
            downloads.update { it - name }
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "couldn't fetch $name: ${e.javaClass.simpleName}")
            val problem = if (e is NoRoomException) TranslationProblem.NO_ROOM else TranslationProblem.DOWNLOAD
            downloads.update { it + (name to LyricsTranslation.Failed(from, to, problem)) }
        }
    }

    // ── Finished songs ──

    @Serializable
    private class Kept(val from: String, val lines: Map<String, String>)

    private val recent = object : LinkedHashMap<String, Kept>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Kept>): Boolean = size > KEPT_IN_MEMORY
    }
    private val folder get() = File(context.cacheDir, "translated-lyrics")

    private fun kept(song: String, to: String): Kept? {
        synchronized(recent) { recent["$song-$to"] }?.let { return it }
        val file = File(folder, "$song-$to.json").takeIf { it.exists() } ?: return null
        val kept = runCatching { Json.decodeFromString<Kept>(file.readText()) }.getOrNull() ?: return null
        file.setLastModified(System.currentTimeMillis())
        synchronized(recent) { recent["$song-$to"] = kept }
        return kept
    }

    private fun keep(song: String, to: String, kept: Kept, onDisk: Boolean) {
        synchronized(recent) { recent["$song-$to"] = kept }
        if (!onDisk) return
        try {
            folder.mkdirs()
            File(folder, "$song-$to.json").writeText(Json.encodeToString(kept))
            folder.listFiles().orEmpty().sortedByDescending { it.lastModified() }.drop(KEPT_ON_DISK).forEach { it.delete() }
        } catch (e: IOException) {
            Log.w(TAG, "couldn't keep a translation: ${e.javaClass.simpleName}")
        }
    }

    private companion object {
        const val TAG = "LyricsTranslator"

        /** Few enough that the first verse shows early, enough that a call isn't all overhead. */
        const val LINES_AT_ONCE = 12
        const val KEPT_IN_MEMORY = 30
        const val KEPT_ON_DISK = 500
    }
}

private fun routeName(from: String, to: String) = "$from-$to"

/** The lines worth translating, each once: a chorus is the same every time. */
internal fun linesToTranslate(lines: List<String>): List<String> =
    lines.map { it.trim() }.filter { line -> line.any(Char::isLetter) }.distinct()

/** [lines] from [row] to the end, then the ones before it. */
internal fun startingAt(lines: List<String>, row: Int): List<String> = row.coerceIn(0, lines.size).let { lines.drop(it) + lines.take(it) }

/** Whether two lines say the same but for capitals and punctuation. */
internal fun sameWords(a: String, b: String): Boolean = letters(a) == letters(b)

private fun letters(line: String) = line.filter { it.isLetterOrDigit() }.lowercase(Locale.ROOT)

/** Names a song by its words, so the same lyrics from anywhere are the same song. */
private fun songKey(lines: List<String>): String =
    MessageDigest.getInstance("SHA-256").digest(lines.joinToString("\n").toByteArray()).take(16).joinToString("") { "%02x".format(it) }
