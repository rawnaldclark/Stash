package com.stash.core.usbaudio

import android.os.Process

/**
 * The thread that keeps a DAC fed: it calls [UsbAudioSink.pump] over and over until the stream has drained, it is
 * told to stop, or the driver fails (an unplug is the failure "disconnected").
 *
 * [feeder], when given, runs on this thread before every pump: the place for a source that can produce audio
 * without waiting (it writes what the queue takes and returns). A source that waits (a decoder) writes from its own
 * thread instead and leaves [feeder] out.
 *
 * [onEnd] runs once, on this thread, when the loop has ended. The pump stops nothing on the device: after any end
 * the owner calls `stop` or `close` on it.
 */
class UsbAudioPump(
    private val sink: UsbAudioSink,
    private val waitMs: Int = DEFAULT_WAIT_MS,
    private val feeder: (() -> Unit)? = null,
    private val onEnd: (End) -> Unit = {},
) {
    /** How the loop ended. */
    sealed interface End {
        /** The end of the stream was marked and its last frame has been sent. */
        data object Drained : End

        /** [stop] was called. */
        data object Stopped : End

        /** The driver failed, or the feeder threw (kind "pump"). */
        data class Failed(val error: UsbAudioException) : End
    }

    @Volatile private var stopRequested = false
    @Volatile private var thread: Thread? = null

    /** How the loop ended; null while it runs or before [start]. */
    @Volatile var end: End? = null
        private set

    /** Starts the thread. Once per pump. */
    @Synchronized
    fun start() {
        check(thread == null) { "the pump was already started" }
        thread = Thread({
            try {
                // The same priority Android gives its own audio threads; refused on some builds, and then the
                // default has to do.
                Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
            } catch (_: RuntimeException) {
            }
            val ended = runLoop()
            end = ended
            onEnd(ended)
        }, "UsbAudioPump").also { it.start() }
    }

    /** Asks the loop to end after the pump in progress. Returns at once; [join] waits. */
    fun stop() {
        stopRequested = true
    }

    /** Waits up to [timeoutMs] for the thread to end. True when it has (or was never started). */
    fun join(timeoutMs: Long): Boolean {
        val running = thread ?: return true
        if (running === Thread.currentThread()) return false
        running.join(timeoutMs)
        return !running.isAlive
    }

    /** The loop itself, on the calling thread. Visible for tests. */
    internal fun runLoop(): End {
        return try {
            while (!stopRequested) {
                feeder?.invoke()
                if (sink.pump(waitMs)) return End.Drained
            }
            End.Stopped
        } catch (e: UsbAudioException) {
            End.Failed(e)
        } catch (e: RuntimeException) {
            End.Failed(UsbAudioException(UsbAudioException.PUMP, e.toString()))
        }
    }

    companion object {
        /**
         * How long one pump waits for the host to finish a transfer. The driver keeps about 48 ms queued on the
         * endpoint in transfers of 4 ms, so one comes back every 4 ms and this is only the limit for a stalled bus.
         */
        const val DEFAULT_WAIT_MS = 20
    }
}
