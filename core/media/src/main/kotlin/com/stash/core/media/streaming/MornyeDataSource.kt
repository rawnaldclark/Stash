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
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.runBlocking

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

    /** Set by [close], possibly from another thread than the one reading: a read in progress gives up at its next slice. */
    @Volatile
    private var closed = false

    override fun open(dataSpec: DataSpec): Long {
        closed = false
        uri = dataSpec.uri
        transferInitializing(dataSpec)
        try {
            val handle = MornyePlays.handleOf(dataSpec.uri.toString())
                ?: throw IOException("This is not a Mornye address")
            val taken = try {
                runBlocking { plays.open(handle) }
            } catch (e: MornyeException) {
                // The engine's words are an extension's: kept out of the message (the cause is the safe-messaged exception).
                throw IOException("The Mornye song could not be opened (${MornyeLog.safe(e.trouble)})", e)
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
        val waitingSince = nanoTime()
        while (true) {
            if (closed) throw IOException("The Mornye source was closed")
            val read = try {
                engine.readAt(held.token, position, buffer, offset, want, readWaitMs)
            } catch (e: IOException) {
                // Said the same way for every failure of the song; an extension's words are not repeated.
                throw IOException("The Mornye song could not be read", e)
            }
            when {
                read == MornyeEngine.READ_TRY_AGAIN -> {
                    // Still coming in. Bounded here, whatever the engine's own stall limit is.
                    if ((nanoTime() - waitingSince) / 1_000_000 > stallMs) throw IOException("The Mornye song stopped coming in")
                }
                read <= 0 -> return C.RESULT_END_OF_INPUT
                else -> {
                    position += read
                    if (bytesRemaining != C.LENGTH_UNSET.toLong()) bytesRemaining -= read
                    bytesTransferred(read)
                    return read
                }
            }
        }
    }

    override fun getUri(): Uri? = uri

    override fun close() {
        closed = true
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
        override fun createDataSource(): DataSource = MornyeDataSource(plays, engine)
    }

    companion object {
        /** One wait of a read: short, so a close or a seek is noticed quickly. */
        const val READ_WAIT_MS = 400

        /** A song that brings no byte for this long is given up on (the engine has its own limit too). */
        const val STALL_MS = 30_000L
    }
}
