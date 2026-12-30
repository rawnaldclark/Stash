package com.stash.data.lyrics.translate

import android.app.ActivityManager
import android.content.Context
import androidx.javascriptengine.JavaScriptIsolate
import androidx.javascriptengine.JavaScriptSandbox
import androidx.javascriptengine.SandboxUnsupportedException
import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.guava.await
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import javax.inject.Inject
import javax.inject.Singleton

/** The phone's Android System WebView is too old to run the translator. */
internal class EngineUnsupportedException(message: String) : IOException(message)

/** Runs a translation model. */
internal interface TranslationEngine {
    /** Whether this phone can run one at all. */
    suspend fun supported(): Boolean

    /** Opens [model], hands [block] its translate (as many lines out as in), and lets go of it all when [block] ends. */
    suspend fun <T> with(model: TranslationModel, file: (ModelFile) -> File, block: suspend (translate: suspend (List<String>) -> List<String>) -> T): T
}

/**
 * Mozilla's Bergamot translator, the one in Firefox, in androidx.javascriptengine: a process of its own, run by Android's
 * WebView, that has no network, no files and no permissions, only what is handed to it. assets/translate/engine.js is the
 * other half of this class.
 *
 * It takes 500 to 700 MB while it works, so it is open for one song's lines and then closed, which gives all of it back,
 * and phones with little memory don't get it. If Android ends that process, the app goes on: the call here fails.
 */
@Singleton
internal class SandboxTranslationEngine @Inject constructor(
    @ApplicationContext private val context: Context,
) : TranslationEngine {
    /** Android gives an app one such process at a time. */
    private val alone = Mutex()

    override suspend fun supported(): Boolean = withContext(Dispatchers.IO) {
        val manager = context.getSystemService(ActivityManager::class.java)
        val memory = ActivityManager.MemoryInfo().also { manager.getMemoryInfo(it) }
        !manager.isLowRamDevice && memory.totalMem >= LEAST_MEMORY && JavaScriptSandbox.isSupported()
    }

    override suspend fun <T> with(
        model: TranslationModel,
        file: (ModelFile) -> File,
        block: suspend (translate: suspend (List<String>) -> List<String>) -> T,
    ): T = alone.withLock {
        withContext(Dispatchers.IO) {
            val sandbox = try {
                withTimeout(OPEN_MS) { JavaScriptSandbox.createConnectedInstanceAsync(context).await() }
            } catch (e: SandboxUnsupportedException) {
                throw EngineUnsupportedException(e.message.orEmpty())
            }
            // Closing the process ends whatever it is still doing, a song skipped halfway included.
            sandbox.use {
                if (NEEDED.any { !sandbox.isFeatureSupported(it) }) throw EngineUnsupportedException("no WebAssembly or named data")
                sandbox.createIsolate().use { isolate ->
                    withTimeout(OPEN_MS) { isolate.open(model, file) }
                    block { lines ->
                        val answer = withTimeout(LINES_MS) { isolate.run("stash.translate(${Json.encodeToString(lines)})") }
                        Json.decodeFromString<List<String>>(answer)
                    }
                }
            }
        }
    }

    private suspend fun JavaScriptIsolate.run(code: String): String = evaluateJavaScriptAsync(code).await()

    private suspend fun JavaScriptIsolate.open(model: TranslationModel, file: (ModelFile) -> File) {
        fun asset(name: String) = context.assets.open("$ASSETS/$name").use { it.readBytes() }
        provideNamedData("wasm", asset("bergamot-translator-worker.wasm"))
        run(asset("engine.js").decodeToString())
        run(asset("bergamot-translator-worker.js").decodeToString())
        run("stash.start()")
        var pieces = 0
        for (part in model.files) {
            run("stash.file('${part.name}', ${part.bytes}, ${if (part.name == "model") 256 else 64})")
            RandomAccessFile(file(part), "r").use { from ->
                var at = 0L
                while (at < part.bytes) {
                    val piece = ByteArray(minOf(PIECE_BYTES, part.bytes - at).toInt())
                    from.readFully(piece)
                    val name = "piece${pieces++}"
                    provideNamedData(name, piece)
                    run("stash.piece('${part.name}', $at, '$name')")
                    at += piece.size
                }
            }
        }
        run("stash.open()")
    }

    private companion object {
        const val ASSETS = "translate"
        val NEEDED = listOf(
            JavaScriptSandbox.JS_FEATURE_WASM_COMPILATION,
            JavaScriptSandbox.JS_FEATURE_PROMISE_RETURN,
            JavaScriptSandbox.JS_FEATURE_PROVIDE_CONSUME_ARRAY_BUFFER,
        )

        /** A phone sold with 4 GB says 3.5 to 3.8 of them. */
        const val LEAST_MEMORY = 3_300_000_000L
        const val PIECE_BYTES = 4L shl 20
        const val OPEN_MS = 60_000L
        const val LINES_MS = 60_000L
    }
}

@Module
@InstallIn(SingletonComponent::class)
internal abstract class TranslationEngineModule {
    @Binds
    abstract fun bind(impl: SandboxTranslationEngine): TranslationEngine
}
