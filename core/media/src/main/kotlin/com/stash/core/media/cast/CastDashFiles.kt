package com.stash.core.media.cast

import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.FileDataSource
import androidx.media3.datasource.TransferListener
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import java.io.File

/**
 * The songs a cast speaker gets as flattened DASH files ([DashFlattener], issue #918), by song key
 * (the queue item's mediaId), while a speaker plays.
 *
 * Each song is flattened once, however many times it is asked for (its load, a retry, the
 * next-song queueing). The [keep] songs used last stay on disk: the playing one, the queued one and
 * a skip back; the others are deleted. A song still being read when [maxInFlight] newer ones are asked
 * for is cancelled: the listener skipped past it. [clear] (casting ends) cancels and deletes it all.
 */
@OptIn(UnstableApi::class)
class CastDashFiles(
    private val dir: File,
    private val scope: CoroutineScope,
    private val flattener: DashFlattener = DashFlattener(),
    private val keep: Int = KEEP,
    private val maxInFlight: Int = MAX_IN_FLIGHT,
) {
    private class Pending(val job: Job, val result: CompletableDeferred<DashFlattener.Result>)

    /**
     * Least recently used first: every [ready] (the server's reads of a playing song among them) moves a
     * song to the end, so the song a speaker plays is never the one deleted to make room.
     */
    private val ready = LinkedHashMap<String, DashFlattener.Result>(16, 0.75f, true)
    private val inFlight = LinkedHashMap<String, Pending>()
    private var counter = 0L

    /** This instance's files start with it, so the sweep below never takes one of them. */
    private val prefix = "song-${System.currentTimeMillis()}-"

    init {
        // Leftovers of a run that ended without clear() (a crash, a killed process).
        scope.launch(kotlinx.coroutines.Dispatchers.IO) {
            dir.listFiles()?.filterNot { it.name.startsWith(prefix) }?.forEach { it.delete() }
        }
    }

    /** The flattened song for [key], if it is ready. */
    @Synchronized
    fun ready(key: String): DashFlattener.Result? = ready[key]?.takeIf { it.file.exists() }

    /**
     * Flattens the DASH stream at [mpdUrl] (read on [http]) for [key], or waits for the read already
     * under way. Throws what the flattening threw.
     */
    suspend fun prepare(key: String, mpdUrl: String, http: DataSource.Factory): DashFlattener.Result {
        val pending = synchronized(this) {
            ready(key)?.let { return it }
            inFlight[key] ?: start(key, mpdUrl, http)
        }
        return pending.result.await()
    }

    @Synchronized
    private fun start(key: String, mpdUrl: String, http: DataSource.Factory): Pending {
        while (inFlight.size >= maxInFlight) {
            val (oldKey, old) = inFlight.entries.first()
            inFlight.remove(oldKey)
            old.job.cancel()
        }
        val result = CompletableDeferred<DashFlattener.Result>()
        val out = File(dir, "$prefix${++counter}")
        val job = scope.launch(kotlinx.coroutines.Dispatchers.IO) {
            try {
                dir.mkdirs()
                val flat = flattener.flatten(mpdUrl, http, out)
                val kept = synchronized(this@CastDashFiles) {
                    if (inFlight[key]?.result !== result) {
                        false // cleared or cancelled meanwhile: nobody serves it
                    } else {
                        inFlight.remove(key)
                        ready[key] = flat
                        while (ready.size > keep) {
                            val oldest = ready.keys.first()
                            ready.remove(oldest)?.file?.delete()
                        }
                        true
                    }
                }
                if (!kept) {
                    flat.file.delete()
                    // Not a success with a deleted file: the waiter would have the speaker load a song that's gone.
                    throw kotlinx.coroutines.CancellationException("dropped while it was read")
                }
                result.complete(flat)
            } catch (e: Throwable) {
                synchronized(this@CastDashFiles) { if (inFlight[key]?.result === result) inFlight.remove(key) }
                result.completeExceptionally(e)
            }
        }
        // A job cancelled before it ran never reaches its catch: its waiters must still be released.
        job.invokeOnCompletion { cause -> if (cause != null) result.completeExceptionally(cause) }
        return Pending(job, result).also { inFlight[key] = it }
    }

    /**
     * A source for the cast media server that reads [key]'s flattened file at the position the
     * speaker asks for, whatever URI the server's request carries. Null when it isn't ready.
     */
    fun dataSourceFor(key: String): DataSource? {
        val file = ready(key)?.file ?: return null
        return FileBackedDataSource(file)
    }

    /** Cancels every read and deletes every file. */
    @Synchronized
    fun clear() {
        inFlight.values.forEach { it.job.cancel() }
        inFlight.clear()
        ready.values.forEach { it.file.delete() }
        ready.clear()
    }

    /** Reads [file] for any request: the server asks by the song's own URI, which isn't the file's. */
    private class FileBackedDataSource(private val file: File) : DataSource {
        private val delegate = FileDataSource()
        override fun addTransferListener(transferListener: TransferListener) = delegate.addTransferListener(transferListener)
        override fun open(dataSpec: DataSpec): Long = delegate.open(dataSpec.withUri(Uri.fromFile(file)))
        override fun read(buffer: ByteArray, offset: Int, length: Int): Int = delegate.read(buffer, offset, length)
        override fun getUri(): Uri? = delegate.uri
        override fun close() = delegate.close()
    }

    private companion object {
        const val KEEP = 4
        const val MAX_IN_FLIGHT = 2
    }
}
