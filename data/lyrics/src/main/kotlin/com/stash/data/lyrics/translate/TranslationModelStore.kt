package com.stash.data.lyrics.translate

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest
import java.util.zip.GZIPInputStream
import javax.inject.Inject
import javax.inject.Singleton

/** Not enough room on the phone for a model. */
internal class NoRoomException : IOException("no room for the translation model")

/** What arrived isn't the file it should be. */
internal class DamagedModelException(what: String) : IOException("$what isn't the file it should be")

/**
 * The translation models on this phone: one folder each under no_backup/translate (a new phone fetches them again), every
 * file checked against its hash before it counts. Fetching one asks Mozilla's file server for its files by name and sends
 * nothing else: no account, no id, no lyrics.
 */
@Singleton
internal class TranslationModelStore @Inject constructor(
    @ApplicationContext context: Context,
    private val client: OkHttpClient,
) {
    private val root = File(context.noBackupFilesDir, "translate")
    private val _stored = MutableStateFlow<Map<String, Long>?>(null)

    /** What is on the phone: each model's name ("es-en") and size. Null until [look] has run. */
    val stored: StateFlow<Map<String, Long>?> = _stored

    /** Looks at what is on the phone. */
    suspend fun look(catalogue: ModelCatalogue): Unit = withContext(Dispatchers.IO) {
        _stored.value = root.listFiles().orEmpty()
            .mapNotNull { catalogue.model(it.name) }
            .filter { model -> model.files.all { has(model, it) } }
            .associate { it.pair to it.bytes }
    }

    fun file(model: TranslationModel, file: ModelFile): File = File(File(root, model.pair), file.name)

    /** Whether [file] is here. Only a checked file gets its own name, so its size is enough. */
    private fun has(model: TranslationModel, file: ModelFile): Boolean = file(model, file).length() == file.bytes

    /** Fetches what is missing of [model]; [onBytes] hears how much more has arrived. Cancelling stops the transfer at once. */
    suspend fun fetch(model: TranslationModel, onBytes: (Long) -> Unit) {
        withContext(Dispatchers.IO) {
            val folder = File(root, model.pair).apply { mkdirs() }
            val missing = model.files.filterNot { has(model, it) }
            onBytes(model.downloadBytes - missing.sumOf { it.downloadBytes })
            if (folder.usableSpace < missing.sumOf { it.bytes } + SPARE_BYTES) throw NoRoomException()
            for (file in missing) fetch(model, file, onBytes)
        }
        _stored.value = _stored.value.orEmpty() + (model.pair to model.bytes)
    }

    private suspend fun fetch(model: TranslationModel, file: ModelFile, onBytes: (Long) -> Unit): Unit = coroutineScope {
        val call = client.newCall(Request.Builder().url(file.url).build())
        val context = currentCoroutineContext()
        // The read below blocks: cancelling has to end the transfer itself.
        val stop = launch { try { awaitCancellation() } finally { call.cancel() } }
        val part = File(root, "${model.pair}/${file.name}.part")
        try {
            val digest = MessageDigest.getInstance("SHA-256")
            var size = 0L
            call.execute().use { response ->
                if (!response.isSuccessful) throw IOException("the model server answered ${response.code}")
                val body = response.body ?: throw IOException("the model server sent nothing")
                GZIPInputStream(Counted(body.byteStream(), onBytes)).use { from ->
                    part.outputStream().use { to ->
                        val block = ByteArray(1 shl 16)
                        while (true) {
                            val read = from.read(block)
                            if (read < 0) break
                            context.ensureActive()
                            size += read
                            if (size > file.bytes) throw DamagedModelException(file.name)
                            digest.update(block, 0, read)
                            to.write(block, 0, read)
                        }
                    }
                }
            }
            if (size != file.bytes || digest.digest().joinToString("") { "%02x".format(it) } != file.sha256) {
                throw DamagedModelException(file.name)
            }
            if (!part.renameTo(file(model, file))) throw IOException("couldn't keep ${file.name}")
        } catch (e: IOException) {
            // Cancelled while reading: say so, not that the network failed.
            context.ensureActive()
            throw e
        } finally {
            stop.cancel()
            part.delete()
        }
    }

    /** Takes [pair] off the phone. */
    suspend fun delete(pair: String): Unit = withContext(Dispatchers.IO) {
        _stored.value = _stored.value.orEmpty() - pair
        File(root, pair).deleteRecursively()
    }

    private class Counted(from: InputStream, private val onBytes: (Long) -> Unit) : FilterInputStream(from) {
        override fun read(): Int = super.read().also { if (it >= 0) onBytes(1) }
        override fun read(b: ByteArray, off: Int, len: Int): Int =
            super.read(b, off, len).also { if (it > 0) onBytes(it.toLong()) }
    }

    private companion object {
        /** Kept free beside a model, so fetching one never fills the phone. */
        const val SPARE_BYTES = 100L shl 20
    }
}
