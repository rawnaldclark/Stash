package com.stash.data.lyrics.translate

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.takeWhile
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.io.RandomAccessFile

/** The translator with the app's own lists, and an engine that marks what it is given instead of translating it. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class LyricsTranslatorTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val engine = MarkingEngine()
    private val translator = LyricsTranslator(context, TranslationModelStore(context, OkHttpClient()), engine)

    private class MarkingEngine : TranslationEngine {
        val asked = mutableListOf<String>()
        val given = mutableListOf<String>()
        var failure: Exception? = null
        override suspend fun supported() = true
        override suspend fun <T> with(
            model: TranslationModel,
            file: (ModelFile) -> File,
            block: suspend (translate: suspend (List<String>) -> List<String>) -> T,
        ): T = block { lines ->
            failure?.let { throw it }
            asked += "${model.pair} ${lines.size}"
            given += lines
            lines.map { if (it == "La la la") it else "${model.pair}($it)" }
        }
    }

    /** Puts a model on the phone: empty files of the right size, which is all the store looks at. */
    private fun has(pair: String) {
        for (file in ModelCatalogue(File("src/main/assets/translate/models.txt").readText()).model(pair)!!.files) {
            val at = File(context.noBackupFilesDir, "translate/$pair/${file.name}")
            at.parentFile!!.mkdirs()
            RandomAccessFile(at, "rw").use { it.setLength(file.bytes) }
        }
    }

    private suspend fun finished(lines: List<String>, to: String = "en", keep: Boolean = true) = withTimeout(20_000) {
        translator.translate(lines, to, keep).first { it is LyricsTranslation.Translated && it.complete } as LyricsTranslation.Translated
    }

    private suspend fun firstOf(lines: List<String>, to: String = "en") = withTimeout(20_000) { translator.translate(lines, to, true).first() }

    @Test fun `each line gets its translation, a repeated one once and an unchanged one none`() = runBlocking<Unit> {
        has("es-en")
        val done = finished(SPANISH + "" + "La la la" + "♪" + SPANISH)
        assertThat(done.from).isEqualTo("es")
        assertThat(done.lines).containsExactlyEntriesIn(SPANISH.associateWith { "es-en($it)" })
        assertThat(engine.asked).containsExactly("es-en ${SPANISH.size + 1}")
    }

    @Test fun `the first verse shows before the last is done`() = runBlocking<Unit> {
        has("es-en")
        val many = List(30) { "Te espero junto al mar por vez número $it" }
        val shown = withTimeout(20_000) {
            translator.translate(many, "en", true).takeWhile { !(it is LyricsTranslation.Translated && it.complete) }.toList()
        }
        assertThat(shown.map { (it as LyricsTranslation.Translated).lines.size }).containsAtLeast(0, 12, 24).inOrder()
        assertThat(engine.asked).containsExactly("es-en 12", "es-en 12", "es-en 6").inOrder()
    }

    @Test fun `opened mid-song it starts with the line being sung, then does what came before`() = runBlocking<Unit> {
        has("es-en")
        val many = List(30) { "Te espero junto al mar por vez número $it" }
        var sung = 3
        val shown = withTimeout(20_000) {
            // Asked when the translating starts, not when the lyrics are opened.
            translator.translate(many, "en", true) { sung }.also { sung = 20 }
                .takeWhile { !(it is LyricsTranslation.Translated && it.complete) }.toList()
        }
        val first = (shown.first { (it as LyricsTranslation.Translated).lines.isNotEmpty() } as LyricsTranslation.Translated).lines.keys
        assertThat(first).containsExactlyElementsIn(many.subList(20, 30) + many.subList(0, 2))
        assertThat(engine.given).containsExactlyElementsIn(many.drop(20) + many.take(20)).inOrder()
        assertThat(finished(many).lines).containsExactlyEntriesIn(many.associateWith { "es-en($it)" })
    }

    @Test fun `a chorus being sung comes first, though it was sung before`() {
        val song = listOf("uno", "coro", "dos", "coro", "tres")
        assertThat(linesToTranslate(startingAt(song, 3))).containsExactly("coro", "tres", "uno", "dos").inOrder()
        assertThat(startingAt(song, 0)).isEqualTo(song)
        // Lyrics that changed under a player ahead of them.
        assertThat(startingAt(song, 9)).isEqualTo(song)
    }

    @Test fun `between two languages it goes by English`() = runBlocking<Unit> {
        has("es-en")
        has("en-de")
        val done = finished(SPANISH, to = "de")
        assertThat(done.lines[SPANISH[0]]).isEqualTo("en-de(es-en(${SPANISH[0]}))")
    }

    @Test fun `a model that isn't here is offered, with its size, and nothing is translated`() = runBlocking<Unit> {
        val needed = firstOf(SPANISH) as LyricsTranslation.NeedsDownload
        assertThat(needed.from).isEqualTo("es")
        assertThat(needed.bytes).isIn(com.google.common.collect.Range.closed(20_000_000L, 40_000_000L))
        has("es-en")
        assertThat(engine.asked).isEmpty()
    }

    @Test fun `lyrics in the reader's language, or in none it knows, say so`() = runBlocking<Unit> {
        assertThat(firstOf(listOf("I'll wait for you by the sea", "I don't want to go home tonight"))).isEqualTo(LyricsTranslation.SameLanguage("en"))
        assertThat(firstOf(listOf("mera dil tumhare liye dhadakta hai", "main tujhse door nahi reh sakta", "teri yaad mein so nahi paata"))).isEqualTo(LyricsTranslation.UnknownLanguage)
        assertThat(firstOf(listOf("♪", ""))).isEqualTo(LyricsTranslation.None)
    }

    @Test fun `the reader can say which language it is`() = runBlocking<Unit> {
        has("es-en")
        has("pt-en")
        assertThat(finished(SPANISH).from).isEqualTo("es")
        translator.choose(SPANISH, "pt")
        val done = finished(SPANISH)
        assertThat(done.from).isEqualTo("pt")
        assertThat(done.lines[SPANISH[0]]).startsWith("pt-en(")
    }

    @Test fun `a finished song isn't translated again, even after a restart`() = runBlocking<Unit> {
        has("es-en")
        val done = finished(SPANISH)
        val again = LyricsTranslator(context, TranslationModelStore(context, OkHttpClient()), MarkingEngine().apply { failure = IllegalStateException() })
        assertThat(again.translate(SPANISH, "en", true).first()).isEqualTo(done)
    }

    @Test fun `lyrics that may not be kept leave nothing on the phone`() = runBlocking<Unit> {
        has("es-en")
        finished(SPANISH, keep = false)
        assertThat(File(context.cacheDir, "translated-lyrics").listFiles().orEmpty()).isEmpty()
    }

    @Test fun `a translator that stops says so, and can be asked again`() = runBlocking<Unit> {
        has("es-en")
        engine.failure = IllegalStateException("out of memory")
        val failed = withTimeout(20_000) { translator.translate(SPANISH, "en", true).first { it is LyricsTranslation.Failed } } as LyricsTranslation.Failed
        assertThat(failed.problem).isEqualTo(TranslationProblem.ENGINE)
        engine.failure = EngineUnsupportedException("old")
        val old = withTimeout(20_000) { translator.translate(SPANISH, "en", true).first { it is LyricsTranslation.Failed } } as LyricsTranslation.Failed
        assertThat(old.problem).isEqualTo(TranslationProblem.WEBVIEW)
        engine.failure = null
        assertThat(finished(SPANISH).lines).isNotEmpty()
    }

    private companion object {
        val SPANISH = listOf("Te espero junto al mar", "No quiero volver a casa esta noche", "Dime que me quieres otra vez")
    }
}
