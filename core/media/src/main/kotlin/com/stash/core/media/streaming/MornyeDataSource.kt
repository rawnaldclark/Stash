package com.stash.core.media.streaming

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.PlaybackException
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSourceException
import androidx.media3.datasource.DataSpec
import com.stash.core.mornye.MornyeEngine
import com.stash.core.mornye.MornyeException
import com.stash.core.mornye.MornyeLease
import com.stash.core.mornye.MornyeLog
import com.stash.core.mornye.MornyePlays
import com.stash.core.mornye.MornyeTrouble
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InterruptedIOException
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.runBlocking

/**
 * The song a `stash-mornye://` address names cannot be had: its extension wants its page passed again, its service refuses or
 * fails, or the address is an old one. A [FileNotFoundException], because Media3 tries any other failure of an open three times
 * more, seconds apart, while nothing sounds; this one is final, and another source plays the song ([LazyResolvingDataSource],
 * `onPlayerError`). Known by its message too: an error keeps no more of its cause on the way to the player's listeners.
 */
class MornyeSongLostException(message: String) : FileNotFoundException(message) {
    constructor(trouble: MornyeTrouble) : this("$MESSAGE_PREFIX (${MornyeLog.safe(trouble)})")

    companion object {
        internal const val MESSAGE_PREFIX = "The Mornye song could not be opened"

        /** Whether [error], or what caused it, is such a song. */
        fun isIn(error: Throwable?): Boolean = generateSequence(error) { it.cause }.take(MAX_CAUSES).any {
            it is MornyeSongLostException || it.message?.startsWith(MESSAGE_PREFIX) == true
        }

        private const val MAX_CAUSES = 8
    }
}

/**
 * Plays a song a Mornye extension downloaded, from `stash-mornye://play/<handle>` ([MornyePlays]): the bytes are read from
 * the engine's file while it is still coming in, with no HTTP address in between.
 *
 * A song held by this source must be let go however the source ends, or it stays pinned (the cache cap cannot evict a song
 * a job holds). So the lease is closed on every way out: [close] (a skip, a stop, a seek that re-opens the source, the
 * end), an [open] that fails half way, and a read that throws. Closing twice is harmless.
 *
 * Reading never waits long on one call: the engine is asked in [readWaitMs] slices, answering try-again while the song is
 * still arriving, and between slices this checks that the source was not closed (a seek or a stop on another thread) and that the
 * song has not stalled for longer than [stallMs]. Nothing here logs a URL, a handle or what an extension wrote.
 */
@UnstableApi
class MornyeDataSource(
    private val plays: MornyePlays,
    private val engine: MornyeEngine,
    private val readWaitMs: Int = READ_WAIT_MS,
    private val stallMs: Long = STALL_MS,
    private val nanoTime: () -> Long = System::nanoTime,
) : BaseDataSource(/* isNetwork = */ false) {

    private var lease: MornyeLease? = null
    private var uri: Uri? = null
    private var position = 0L
    private var bytesRemaining = C.LENGTH_UNSET.toLong()
    private var opened = false

    /** The count of samples the open FLAC's header leaves out, put in as it is read; null for any other song. */
    private var flacSamples: Long? = null

    /** The song [flacSamples] is about: a source can be opened again for another. */
    private var flacUri: Uri? = null

    /** Set by [close], possibly from another thread than the one reading: a read in progress gives up at its next slice. */
    @Volatile
    private var closed = false

    override fun open(dataSpec: DataSpec): Long {
        closed = false
        uri = dataSpec.uri
        if (flacUri != dataSpec.uri) flacSamples = null
        transferInitializing(dataSpec)
        try {
            val handle = MornyePlays.handleOf(dataSpec.uri.toString())
                ?: throw IOException("This is not a Mornye address")
            val taken = try {
                runBlocking { plays.open(handle) }
            } catch (e: MornyeException) {
                // What the exception says is an extension's words, made safe: no cause is kept, so nothing else can print them.
                throw MornyeSongLostException(e.trouble)
            } catch (e: InterruptedIOException) {
                throw e
            } catch (e: IOException) {
                // Named by a link from an earlier run, or one of so long ago that it was forgotten.
                throw MornyeSongLostException("${MornyeSongLostException.MESSAGE_PREFIX} (${e.message})")
            } catch (e: InterruptedException) {
                // The player cancelled the load: the thread's flag stays set for it.
                Thread.currentThread().interrupt()
                throw java.io.InterruptedIOException("The Mornye song was not opened: interrupted")
            }
            lease = taken
            position = dataSpec.position
            val total = taken.download.total
            if (total != null && position > total) throw DataSourceException(PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE)
            bytesRemaining = when {
                dataSpec.length != C.LENGTH_UNSET.toLong() -> dataSpec.length
                total != null -> (total - position).coerceAtLeast(0)
                else -> C.LENGTH_UNSET.toLong()
            }
            opened = true
            openedHere.set(this)
            transferStarted(dataSpec)
            return bytesRemaining
        } catch (e: Throwable) {
            // Whatever went wrong, the song is not held by a source that never opened.
            closeLease()
            throw e
        }
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (bytesRemaining == 0L) return C.RESULT_END_OF_INPUT
        val held = lease ?: throw IOException("The Mornye source is closed")
        val want = if (bytesRemaining == C.LENGTH_UNSET.toLong()) length else minOf(length.toLong(), bytesRemaining).toInt()
        var lastProgress = nanoTime()
        var seenWritten = -1L
        while (true) {
            // The player cancels a load by interrupting its thread, and only closes the source after the load returns: so
            // both are looked at here, at the start of every slice.
            if (closed || Thread.currentThread().isInterrupted) throw InterruptedIOException("The Mornye source was cancelled")
            val read = try {
                engine.readAt(held.token, position, buffer, offset, want, readWaitMs)
            } catch (e: InterruptedException) {
                // Cancelled while waiting inside the engine: the flag is put back and the load ends.
                Thread.currentThread().interrupt()
                throw InterruptedIOException("The Mornye source was cancelled")
            } catch (e: InterruptedIOException) {
                throw e
            } catch (e: IOException) {
                // The song cannot be read (the download failed, the job is gone): its job is let go, so the next open of
                // the address starts it again. No cause is kept: the engine's message may hold an extension's words.
                held.failed()
                throw IOException("The Mornye song could not be read")
            }
            when {
                read == MornyeEngine.READ_TRY_AGAIN -> {
                    // Still coming in. The stall is time without a new byte arriving, not time waited: a slow download that
                    // goes on is no stall. Bounded here, whatever the engine's own limit is.
                    val written = writtenSoFar(held)
                    if (written > seenWritten) {
                        seenWritten = written
                        lastProgress = nanoTime()
                    } else if ((nanoTime() - lastProgress) / 1_000_000 > stallMs) {
                        throw IOException("The Mornye song stopped coming in")
                    }
                }
                read == 0 -> return C.RESULT_END_OF_INPUT
                else -> {
                    flacSamples?.let { FlacLength.write(it, position, buffer, offset, read) }
                    position += read
                    if (bytesRemaining != C.LENGTH_UNSET.toLong()) bytesRemaining -= read
                    bytesTransferred(read)
                    return read
                }
            }
        }
    }

    /** How many bytes of the song have arrived; a failed download is a failed read (no words of the extension's kept). */
    private fun writtenSoFar(held: MornyeLease): Long = try {
        runBlocking { engine.status(held.token).written }
    } catch (e: MornyeException) {
        held.failed()
        throw IOException("The Mornye song could not be read")
    } catch (e: InterruptedException) {
        Thread.currentThread().interrupt()
        throw InterruptedIOException("The Mornye source was cancelled")
    }

    /**
     * Looks at the open song when it is whole, for what Media3 needs to seek in it: the index of an MP4 in pieces that has
     * none ([FragmentIndex]) is the answer, and a FLAC that does not say how long it is ([FlacLength]) says so from now on.
     * Read beside the song being played: where [read] stands does not change.
     */
    internal fun makeSeekable(): FragmentIndex? {
        val held = lease ?: return null
        return try {
            val now = runBlocking { engine.status(held.token) }
            val length = now.total?.takeIf { now.done && now.failure == null && it > 0 } ?: return null
            val file = FragmentIndex.Bytes { position, into -> readFully(held.token, position, into) }
            flacSamples = FlacLength.missing(file, length)
            flacUri = uri
            if (flacSamples != null) null else FragmentIndex.of(file, length)
        } catch (e: MornyeException) {
            null
        } catch (e: InterruptedIOException) {
            Thread.currentThread().interrupt()
            null
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            null
        } catch (e: IOException) {
            null
        }
    }

    private fun readFully(token: String, position: Long, into: ByteArray): Boolean {
        var have = 0
        while (have < into.size) {
            val n = engine.readAt(token, position + have, into, have, into.size - have, readWaitMs)
            if (n <= 0) return false // its end, or not there: the file is whole, so nothing is waited for
            have += n
        }
        return true
    }

    override fun getUri(): Uri? = uri

    override fun close() {
        closed = true
        if (openedHere.get() === this) openedHere.remove()
        try {
            if (opened) {
                opened = false
                transferEnded()
            }
        } finally {
            closeLease()
            uri = null
        }
    }

    private fun closeLease() {
        lease?.close()
        lease = null
    }

    /** What the player's media source factories make these from; the engine and the leases are the app's own. */
    @Singleton
    class Factory @Inject constructor(
        private val plays: MornyePlays,
        private val engine: MornyeEngine,
    ) : DataSource.Factory {
        /** Whether Mornye is on in this build (and its library is there): when it is not, nothing here is wired in. */
        val available: Boolean get() = engine.isAvailable

        override fun createDataSource(): DataSource = MornyeDataSource(plays, engine)
    }

    companion object {
        /** The source last opened on this thread and still open: a song's extractors are made right after ([MornyeExtractors]). */
        private val openedHere = ThreadLocal<MornyeDataSource>()

        /** The Mornye song this thread just opened, told once; null when it opened something else. */
        internal fun takeOpened(): MornyeDataSource? = openedHere.get()?.also { openedHere.remove() }

        /** One wait of a read: short, so a close or a seek is noticed quickly. */
        const val READ_WAIT_MS = 400

        /** A song that brings no byte for this long is given up on (the engine has its own limit too). */
        const val STALL_MS = 30_000L
    }
}
