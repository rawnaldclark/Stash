package com.stash.core.usbaudio

import com.google.common.truth.Truth.assertThat
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Test

class UsbAudioPumpTest {
    /**
     * A DAC that takes [capacity] bytes at a time and "plays" [perPump] bytes on every pump. It drains once the end
     * was marked and nothing is queued; it fails with [failAtPump] when that pump comes.
     */
    private class FakeSink(
        private val capacity: Int = 400,
        private val perPump: Int = 100,
        private val failAtPump: Pair<Int, UsbAudioException>? = null,
    ) : UsbAudioSink {
        var queued = 0
        var played = 0
        var pumps = 0
        var ended = false
        val calls = mutableListOf<String>()

        override fun write(data: ByteArray, offset: Int, length: Int): Int {
            val take = if (ended) 0 else minOf(length, capacity - queued)
            queued += take
            calls += "write"
            return take
        }

        override fun endOfStream() {
            ended = true
        }

        override fun pump(waitMs: Int): Boolean {
            pumps += 1
            calls += "pump"
            failAtPump?.let { (at, error) -> if (pumps == at) throw error }
            val take = minOf(perPump, queued)
            queued -= take
            played += take
            return ended && queued == 0
        }

        override fun stats(): UsbAudioStats = UsbAudioStats.from(LongArray(UsbAudioStats.LENGTH))
    }

    /** Writes [total] bytes as the queue takes them, then marks the end. */
    private class Feeder(private val sink: UsbAudioSink, private val total: Int) : () -> Unit {
        var written = 0
        private val chunk = ByteArray(1000)

        override fun invoke() {
            if (written < total) {
                written += sink.write(chunk, 0, minOf(chunk.size, total - written))
                if (written == total) sink.endOfStream()
            }
        }
    }

    @Test fun `a song is fed and pumped until its last frame is out`() {
        val sink = FakeSink()
        val feeder = Feeder(sink, total = 2500)
        val pump = UsbAudioPump(sink, feeder = feeder)
        assertThat(pump.runLoop()).isEqualTo(UsbAudioPump.End.Drained)
        assertThat(feeder.written).isEqualTo(2500)
        assertThat(sink.played).isEqualTo(2500)
        assertThat(sink.queued).isEqualTo(0)
    }

    @Test fun `the feeder runs before every pump`() {
        val sink = FakeSink()
        val feeder = Feeder(sink, total = 250)
        var feeds = 0
        val feedsSeenByPump = mutableListOf<Int>()
        val pump = UsbAudioPump(sink, feeder = {
            feedsSeenByPump += sink.pumps
            feeds += 1
            feeder()
        })
        assertThat(pump.runLoop()).isEqualTo(UsbAudioPump.End.Drained)
        assertThat(sink.calls.take(2)).containsExactly("write", "pump").inOrder()
        assertThat(feeds).isEqualTo(sink.pumps)
        // The n-th feed ran when n-1 pumps had been made.
        assertThat(feedsSeenByPump).isEqualTo((0 until sink.pumps).toList())
    }

    @Test fun `an unplug ends the loop with the driver's reason`() {
        val gone = UsbAudioException(UsbAudioException.DISCONNECTED, "the USB device is gone")
        val sink = FakeSink(failAtPump = 3 to gone)
        val end = UsbAudioPump(sink, feeder = Feeder(sink, total = 100_000)).runLoop()
        assertThat(end).isEqualTo(UsbAudioPump.End.Failed(gone))
        assertThat(sink.pumps).isEqualTo(3)
    }

    @Test fun `a feeder that throws ends the loop as a failure of kind pump, not a crash`() {
        val sink = FakeSink()
        val end = UsbAudioPump(sink, feeder = { error("no more tone") }).runLoop()
        val failed = end as UsbAudioPump.End.Failed
        assertThat(failed.error.kind).isEqualTo(UsbAudioException.PUMP)
        assertThat(failed.error.message).contains("no more tone")
        assertThat(sink.pumps).isEqualTo(0)
    }

    @Test fun `stop ends a pump that would run for ever, on its own thread, and the end is reported once`() {
        val sink = FakeSink()
        val pumped = CountDownLatch(5)
        val ends = mutableListOf<UsbAudioPump.End>()
        val ended = CountDownLatch(1)
        // Never ends the stream: only stop() can end this loop.
        val pump = UsbAudioPump(
            sink,
            feeder = {
                pumped.countDown()
                Thread.sleep(1)
            },
            onEnd = {
                synchronized(ends) { ends += it }
                ended.countDown()
            },
        )
        assertThat(pump.end).isNull()
        assertThat(pump.join(10)).isTrue() // never started: nothing to wait for
        pump.start()
        assertThat(pumped.await(5, TimeUnit.SECONDS)).isTrue()
        assertThat(pump.end).isNull()
        pump.stop()
        assertThat(pump.join(5000)).isTrue()
        assertThat(ended.await(5, TimeUnit.SECONDS)).isTrue()
        assertThat(pump.end).isEqualTo(UsbAudioPump.End.Stopped)
        assertThat(synchronized(ends) { ends.toList() }).containsExactly(UsbAudioPump.End.Stopped)
    }

    @Test fun `a pump stopped before it starts pumps nothing`() {
        val sink = FakeSink()
        val pump = UsbAudioPump(sink)
        pump.stop()
        assertThat(pump.runLoop()).isEqualTo(UsbAudioPump.End.Stopped)
        assertThat(sink.pumps).isEqualTo(0)
    }

    @Test fun `a pump cannot be started twice`() {
        val sink = FakeSink()
        val pump = UsbAudioPump(sink)
        pump.stop()
        pump.start()
        try {
            pump.start()
            throw AssertionError("a second start was accepted")
        } catch (e: IllegalStateException) {
            assertThat(e).hasMessageThat().contains("already started")
        }
        assertThat(pump.join(5000)).isTrue()
    }
}
