package com.stash.core.media.output.usb

import com.google.common.truth.Truth.assertThat
import com.stash.core.media.output.MixerDecision
import com.stash.core.media.output.SampleFormat
import com.stash.core.usbaudio.UsbAudioDevice
import com.stash.core.usbaudio.UsbAudioException
import com.stash.core.usbaudio.UsbAudioOffer
import java.nio.ByteBuffer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import org.junit.After
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout

/**
 * Stash's own USB output against a DAC and a phone that are fakes, on a clock of the test's. The engine's thread is the
 * test's own ([ExclusiveDac.runPending], [ExclusiveDac.step]), so every order of things can be laid out.
 */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
class ExclusiveDacTest {
    @get:Rule val limit: Timeout = Timeout.seconds(30)

    private val host = FakeHost()
    private val levels = FakeLevels()
    private val scope = CoroutineScope(Dispatchers.Unconfined + Job())
    private val dac = ExclusiveDac(host, levels, { host.now }, scope, ownThread = false)
    private var lost = 0

    private companion object {
        const val KEY = "2972:0047/dac"
        const val SOFTWARE_KEY = "2972:0047/software"
    }

    init {
        scope.launch { dac.lost.collect { lost++ } }
    }

    @After fun tearDown() {
        scope.coroutineContext[Job]!!.cancel()
    }

    private fun stream(rate: Int = 44_100): ExclusiveAudioOutput {
        val yes = dac.answer(rate, 2) as ExclusiveDac.Answer.Yes
        return dac.stream(MixerDecision.Exclusive(yes.dac, yes.format), 0)
    }

    /** [ms] of a song no two frames of which are alike, in the stream's format. */
    private fun song(stream: ExclusiveAudioOutput, ms: Int): ByteArray {
        val frame = stream.format.frameSize
        return ByteArray(stream.format.sampleRate * ms / 1000 * frame) { ((it / frame) * 31 + it % frame).toByte() }
    }

    private fun run(ms: Long) {
        val until = host.now + ms
        while (host.now < until) {
            dac.runPending()
            val before = host.now
            dac.step()
            if (host.now == before) host.now += 1 // nothing was pumped: the time passes by itself
        }
    }

    /** Writes [bytes] as the player does, the DAC running meanwhile. */
    private fun play(stream: ExclusiveAudioOutput, bytes: ByteArray) {
        val buffer = ByteBuffer.wrap(bytes)
        repeat(100_000) {
            if (stream.write(buffer, 1, 0)) return
            run(FakeHost.PUMP_MS)
        }
        error("the song was never taken")
    }

    /** A stream that has played for a while. */
    private fun playing(rate: Int = 44_100): ExclusiveAudioOutput = stream(rate).also {
        it.play()
        play(it, song(it, 400))
        run(20)
    }

    @Test fun `the DAC is taken at play, not before, and the song arrives whole`() {
        val stream = stream()
        val song = song(stream, 1_000)
        val buffer = ByteBuffer.wrap(song)
        assertThat(stream.write(buffer, 1, 0)).isFalse()
        assertThat(buffer.position()).isEqualTo(44_100 / 5 * 6) // 200 ms wait for play()
        run(1_000)
        assertThat(host.opened).isEmpty()

        stream.play()
        play(stream, song.copyOfRange(buffer.position(), song.size))
        stream.stop()
        run(400)
        assertThat(host.dac.format).isEqualTo(44_100 to 24)
        assertThat(host.dac.heard.toByteArray()).isEqualTo(song)
        assertThat(stream.positionUs).isEqualTo(1_000_000)
    }

    @Test fun `a seek and the next song keep the DAC, and each counts from its own start`() {
        val first = playing()
        first.release()
        val second = stream(48_000)
        assertThat(second.positionUs).isEqualTo(0)
        second.play()
        play(second, song(second, 500))
        second.stop()
        run(500)
        assertThat(second.positionUs).isEqualTo(500_000)
        assertThat(host.opened).hasSize(1)
        val third = stream(48_000)
        third.play()
        run(8)
        assertThat(third.positionUs).isEqualTo(0) // the same format: the driver counts on, the stream starts over
        assertThat(host.opened).hasSize(1)
    }

    @Test fun `a DAC never set before starts as the driver sees fit, and nothing is kept until the listener chooses`() {
        playing()
        assertThat(host.dac.starts).containsExactly(-1)
        assertThat(dac.volume.value).isEqualTo(DacVolume("JA11", FakeStream.FIRST_LEVEL))
        run(3_000)
        assertThat(levels.kept).isEmpty()

        host.turn(8)
        run(3_000)
        assertThat(host.dac.levels).containsExactly(5, 6, 7, 8).inOrder()
        assertThat(levels.kept).isEmpty() // it may have been a slip
        run(4_000)
        assertThat(levels.kept).containsExactly(KEY, 8)
    }

    @Test fun `the level chosen on this DAC is where it starts the next time`() {
        levels.kept[KEY] = 17
        playing()
        assertThat(host.dac.starts).containsExactly(17)
        assertThat(dac.volume.value?.level).isEqualTo(17)
    }

    @Test fun `a new song starts at the level the last one was turned to`() {
        val first = playing()
        host.turn(7)
        run(2_000)
        first.release()
        playing(48_000)
        assertThat(host.dac.starts).containsExactly(-1, 7).inOrder()
    }

    @Test fun `getting louder takes its time, getting quieter does not`() {
        levels.kept[KEY] = 10
        playing()
        val from = host.now
        host.turn(DacVolume.TOP)
        while (host.dac.levels.lastOrNull() != DacVolume.TOP) run(FakeHost.PUMP_MS)
        assertThat(host.now - from).isAtLeast(550)
        assertThat(host.dac.levels).isInStrictOrder()
        host.turn(3)
        run(FakeHost.PUMP_MS * 2)
        assertThat(host.dac.levels.last()).isEqualTo(3)
        host.turn(0)
        run(FakeHost.PUMP_MS * 2)
        assertThat(host.dac.levels.last()).isEqualTo(0)
    }

    @Test fun `paused, the DAC goes back to Android after half a minute`() {
        val stream = playing()
        stream.pause()
        run(29_000)
        assertThat(host.dac.closed).isFalse()
        run(1_500)
        assertThat(host.dac.closed).isTrue()
        assertThat(dac.holds).isFalse()
        assertThat(dac.volume.value).isNull()
        // Pressed again: this stream can't go on, the player builds another at its position.
        stream.play()
        dac.runPending()
        assertThat(stream.mustRebuild).isTrue()
    }

    @Test fun `a short pause resumes on the same stream`() {
        val stream = playing()
        val at = stream.positionUs
        stream.pause()
        run(5_000)
        assertThat(stream.positionUs - at).isLessThan(20_000)
        stream.play()
        run(100)
        assertThat(stream.positionUs).isGreaterThan(at + 50_000)
        assertThat(host.dac.starts).hasSize(1)
    }

    @Test fun `another app that starts to play gets the DAC once Stash is paused, not before`() {
        val stream = playing()
        host.others = true
        run(5_000)
        assertThat(host.dac.closed).isFalse()
        stream.pause()
        run(500)
        assertThat(host.dac.closed).isFalse() // it may be a seek
        run(1_000)
        assertThat(host.dac.closed).isTrue()
    }

    @Test fun `an unplugging heard of while Stash has the DAC is Android's own, until Android has it back`() {
        val seen = mutableListOf<Boolean>()
        dac.followOurs { seen += it }
        assertThat(seen).containsExactly(false) // how things stand, at once
        playing()
        assertThat(host.events).containsExactly("ours", "open").inOrder()
        dac.handBack()
        assertThat(dac.returning()).isTrue()
        run(2_000)
        assertThat(host.events).containsExactly("ours", "open", "close").inOrder()
        assertThat(dac.returning()).isTrue()
        host.androidLists = true
        run(20)
        assertThat(dac.returning()).isFalse()
        assertThat(host.events.last()).isEqualTo("android's")
        assertThat(seen).containsExactly(false, true, false).inOrder()
        assertThat(lost).isEqualTo(0)
    }

    @Test fun `even when Android never let go of the DAC it gets a moment to set it up again`() {
        playing()
        host.androidLists = true
        dac.handBack()
        run(300)
        assertThat(dac.returning()).isTrue()
        run(400)
        assertThat(dac.returning()).isFalse()
    }

    @Test fun `a DAC Android does not take back pauses the music, once, and the waiting ends after that`() {
        playing()
        dac.handBack()
        run(3_900)
        assertThat(lost).isEqualTo(0)
        run(300)
        assertThat(lost).isEqualTo(1)
        assertThat(dac.returning()).isTrue()
        run(600)
        assertThat(dac.returning()).isFalse()
        run(5_000)
        assertThat(lost).isEqualTo(1)
    }

    @Test fun `the DAC pulled out pauses the player, and the song waits for that instead of going on elsewhere`() {
        val stream = playing()
        host.dac.pulled = true
        host.plugged = null
        run(20)
        assertThat(lost).isEqualTo(1)
        assertThat(dac.holds).isFalse()
        val more = ByteBuffer.wrap(song(stream, 10))
        assertThat(stream.write(more, 1, 0)).isFalse()
        stream.pause()
        assertThat(stream.write(more, 1, 0)).isFalse()
        assertThat(dac.returning()).isTrue() // for the next song's stream, should the pause be late
        run(600)
        assertThat(dac.returning()).isFalse()
        assertThat(host.events.last()).isEqualTo("android's")
        assertThat(dac.answer(44_100, 2)).isNull()

        stream.play() // the listener wants it on the speaker now
        dac.runPending()
        assertThat(dac.holds).isFalse()
        assertThat(stream.mustRebuild).isTrue()
    }

    @Test fun `the DAC pulled out during a song's last moment does not hold up the queue`() {
        val stream = playing()
        stream.stop()
        host.dac.pulled = true
        host.plugged = null
        run(20)
        assertThat(stream.positionUs).isLessThan(400_000) // the next song would start on the phone's speaker
        stream.pause()
        stream.play()
        dac.runPending()
        assertThat(stream.positionUs).isEqualTo(400_000)
    }

    @Test fun `two streams at once - the later one has the DAC, the earlier waits and does not take it back`() {
        val first = playing()
        val second = playing(48_000)
        val more = ByteBuffer.wrap(song(first, 10))
        repeat(50) {
            assertThat(first.write(more, 1, 0)).isFalse()
            run(FakeHost.PUMP_MS)
        }
        assertThat(host.dac.format).isEqualTo(48_000 to 24)
        assertThat(host.dac.starts).hasSize(2)
        assertThat(first.mustRebuild).isFalse()
        second.release()
        run(20)
        assertThat(first.mustRebuild).isTrue()
    }

    @Test fun `a format only the open DAC knows it lacks is remembered, with the narrower one tried at once`() {
        host.declared = listOf(UsbAudioOffer(32, 2, emptyList(), ratesUnknown = true))
        host.missing += 44_100 to 24
        val stream = stream()
        assertThat(stream.write(ByteBuffer.wrap(song(stream, 10)), 1, 0)).isTrue()
        stream.play()
        dac.runPending()
        assertThat(stream.mustRebuild).isTrue()
        val next = stream()
        assertThat(next.format.sample).isEqualTo(SampleFormat.INT16)
        next.play()
        play(next, song(next, 300))
        assertThat(host.dac.format).isEqualTo(44_100 to 16)
        assertThat(host.opened).hasSize(1)

        host.missing += setOf(88_200 to 24, 88_200 to 16)
        val none = stream(88_200)
        none.play()
        dac.runPending()
        assertThat((dac.answer(88_200, 2) as ExclusiveDac.Answer.No).miss).isEqualTo(ExclusiveMiss.RATE_NOT_ON_DAC)
        assertThat(dac.answer(44_100, 2)).isInstanceOf(ExclusiveDac.Answer.Yes::class.java)
    }

    @Test fun `a DAC that can't be taken over is left to Android until it is plugged in again`() {
        host.openFails = UsbAudioException("transport", "claim refused")
        val stream = stream()
        assertThat(stream.write(ByteBuffer.wrap(song(stream, 10)), 1, 0)).isTrue()
        stream.play()
        dac.runPending()
        assertThat(dac.holds).isFalse()
        assertThat((dac.answer(44_100, 2) as ExclusiveDac.Answer.No).miss).isEqualTo(ExclusiveMiss.FAILED)
        assertThat(stream.mustRebuild).isTrue()
        run(1_000)
        assertThat(dac.returning()).isFalse()
        assertThat(host.events.last()).isEqualTo("android's")

        host.plugged = host.plugged!!.copy(path = "/dev/bus/usb/001/003")
        assertThat(dac.answer(44_100, 2)).isInstanceOf(ExclusiveDac.Answer.Yes::class.java)
    }

    @Test fun `a surprise in taking the DAC loses the stream rather than leaving the song hanging`() {
        host.openFails = IllegalStateException("surprise")
        val stream = stream()
        assertThat(stream.write(ByteBuffer.wrap(song(stream, 10)), 1, 0)).isTrue()
        stream.play()
        dac.runPending()
        assertThat(stream.mustRebuild).isTrue()
        // Not tried again at every rebuild, for ever.
        assertThat((dac.answer(44_100, 2) as ExclusiveDac.Answer.No).miss).isEqualTo(ExclusiveMiss.FAILED)
        run(1_000)
        assertThat(host.events.last()).isEqualTo("android's")
    }

    // ---- hearing safety --------------------------------------------------------------------------------------

    @Test fun `Android's volume is brought down to what was heard before anything plays through it again`() {
        levels.kept[KEY] = 15
        playing()
        dac.handBack()
        run(700)
        assertThat(dac.returning()).isTrue() // Android hasn't got it yet
        host.androidLists = true
        assertThat(host.capped).isEmpty()
        run(20)
        assertThat(host.capped).containsExactly(-37.5)
        assertThat(dac.returning()).isFalse()
        run(1_000)
        assertThat(host.capped).hasSize(1)
    }

    @Test fun `with Bluetooth headphones on there is no volume of the DAC's to bring down, and the wait ends`() {
        playing()
        host.elsewhere = true
        host.androidLists = true
        dac.handBack()
        run(1_000)
        assertThat(dac.returning()).isTrue()
        run(1_300)
        assertThat(dac.returning()).isFalse()
        assertThat(host.capped).isEmpty()
    }

    @Test fun `a level belongs to the scale it was chosen on`() {
        levels.kept[SOFTWARE_KEY] = 40
        playing()
        assertThat(host.dac.starts).containsExactly(-1)
        dac.handBack()
        run(20)
        host.scale = UsbAudioDevice.SCALE_SOFTWARE
        playing()
        assertThat(host.dac.starts).containsExactly(40)
    }

    @Test fun `on a DAC that did not take its volume a louder level is not kept, a quieter one is`() {
        levels.kept[KEY] = 20
        playing()
        host.dac.scale = UsbAudioDevice.SCALE_REFUSED
        host.turn(DacVolume.TOP)
        run(10_000)
        dac.handBack()
        run(20)
        assertThat(levels.kept).containsExactly(KEY, 20)

        playing()
        host.dac.scale = UsbAudioDevice.SCALE_REFUSED
        host.turn(10)
        run(2_000)
        assertThat(levels.kept).containsExactly(KEY, 10)
    }

    @Test fun `a slider flung to the top and the DAC pulled out in shock is not where it starts the next time`() {
        levels.kept[KEY] = 10
        playing()
        host.turn(DacVolume.TOP)
        run(3_000)
        assertThat(host.dac.levels.last()).isEqualTo(DacVolume.TOP)
        host.dac.pulled = true
        host.plugged = null
        run(20)
        assertThat(levels.kept).containsExactly(KEY, 10)
    }

    @Test fun `a new song in the middle of getting louder goes on from there`() {
        levels.kept[KEY] = 10
        val first = playing()
        host.turn(DacVolume.TOP)
        run(100)
        val at = host.dac.levels.last()
        assertThat(at).isLessThan(20)
        first.release()
        val second = stream(48_000)
        second.play()
        dac.runPending()
        assertThat(host.dac.starts.last()).isEqualTo(at)
        assertThat(dac.volume.value?.level).isEqualTo(DacVolume.TOP)
        run(3_000)
        assertThat(host.dac.levels.last()).isEqualTo(DacVolume.TOP)
    }

    @Test fun `a DAC the listener has no level of gets louder more slowly`() {
        playing()
        val from = host.now
        host.turn(8)
        while (host.dac.levels.lastOrNull() != 8) run(FakeHost.PUMP_MS)
        assertThat(host.now - from).isAtLeast(450)
    }

    /** Presses of a held key, as Android repeats them; [press] is told how many went before. */
    private fun hold(ms: Long, press: (Int) -> Unit) {
        val until = host.now + ms
        var count = 0
        while (host.now < until) {
            press(count++)
            run(50)
        }
    }

    /** What the review found: the target was at the top after a second, and the level went on to it by itself. */
    @Test fun `on a new DAC a key held down in another app or with the screen off goes no further than a press after it is let go`() {
        host.sliderTop = 15
        host.slider = 15
        playing()
        hold(1_000) { host.turn(host.slider + 1) }
        val heard = host.dac.levels.last()
        assertThat(heard).isIn(8..12)
        run(5_000)
        assertThat(host.dac.levels.last()).isAtMost(heard + ExclusiveDac.REACH)
        assertThat(dac.volume.value?.level).isEqualTo(host.dac.levels.last())
        // And Android's slider, which had run ahead, says what is heard.
        assertThat(AndroidVolume.shows(host.slider, host.dac.levels.last(), 15)).isTrue()
    }

    @Test fun `on a new DAC a slider flung to the top comes back to what is heard`() {
        playing()
        host.turn(DacVolume.TOP)
        assertThat(dac.volume.value?.level).isEqualTo(FakeStream.FIRST_LEVEL + ExclusiveDac.REACH)
        assertThat(host.slider).isEqualTo(DacVolume.TOP) // not under the finger
        run(3_000)
        assertThat(host.dac.levels.last()).isEqualTo(FakeStream.FIRST_LEVEL + ExclusiveDac.REACH)
        assertThat(host.slider).isEqualTo(FakeStream.FIRST_LEVEL + ExclusiveDac.REACH)
    }

    private fun turnedBackAfter(ms: Long) {
        host.sliderTop = 15
        playing()
        host.turn(15)
        run(ms)
        val heard = host.dac.levels.last()
        assertThat(dac.volume.value!!.level).isGreaterThan(heard)
        host.turn(host.slider - 1)
        run(FakeHost.PUMP_MS)
        val now = host.dac.levels.last()
        assertThat(now).isLessThan(heard)
        run(3_000)
        assertThat(host.dac.levels.last()).isEqualTo(now)
        assertThat(AndroidVolume.shows(host.slider, now, 15)).isTrue()
    }

    @Test fun `quieter in the middle of getting louder is quieter than what is heard, at once, and stays so`() {
        levels.kept[KEY] = 10
        turnedBackAfter(200)
    }

    @Test fun `and so it is on a DAC the listener is new to`() = turnedBackAfter(400)

    @Test fun `after that a press louder is a press, although Android's volume still stands higher`() {
        levels.kept[KEY] = 10
        host.sliderTop = 15
        playing()
        host.turn(15)
        run(100)
        host.turn(14)
        run(20)
        val now = host.dac.levels.last()
        host.turn(15)
        run(500)
        assertThat(host.dac.levels.last()).isEqualTo(now + 3)
    }

    @Test fun `held down in Stash, louder climbs at the DAC's pace and ends with the key`() {
        host.sliderTop = 15
        playing()
        hold(4_000) { assertThat(dac.volumeKey(louder = true, repeat = it > 0)).isTrue() }
        val heard = host.dac.levels.last()
        assertThat(heard).isAtLeast(20)
        assertThat(dac.volume.value!!.level).isAtMost(heard + ExclusiveDac.REACH)
        assertThat(AndroidVolume.shows(host.slider, dac.volume.value!!.level, 15)).isTrue() // it never ran ahead
        run(3_000)
        assertThat(host.dac.levels.last()).isAtMost(heard + ExclusiveDac.REACH)
        hold(2_000) { dac.volumeKey(louder = false, repeat = it > 0) }
        assertThat(host.dac.levels.last()).isEqualTo(0)
    }

    @Test fun `on a DAC they know, a held key is heard as it goes`() {
        levels.kept[KEY] = 10
        host.sliderTop = 15
        playing()
        while (host.slider < 15) {
            host.turn(host.slider + 1)
            run(50)
            assertThat(dac.volume.value!!.level - host.dac.levels.last()).isAtMost(3)
        }
    }

    @Test fun `where Android has lost sight of the DAC, its volume is left alone and the keys move the level`() {
        host.elsewhere = true
        host.slider = 15
        host.sliderTop = 15 // the speaker, at full
        levels.kept[KEY] = 20
        playing()
        repeat(2) { assertThat(dac.volumeKey(louder = true)).isTrue() }
        run(200)
        assertThat(host.dac.levels.last()).isEqualTo(20 + 2 * ExclusiveDac.PRESS)
        repeat(20) { dac.volumeKey(louder = false) }
        run(20)
        assertThat(host.dac.levels.last()).isEqualTo(0)
        assertThat(host.slider).isEqualTo(15)
    }

    @Test fun `a key pressed in Stash counts from the DAC's level, whatever Android would not show of it`() {
        levels.kept[KEY] = 20
        host.sliderTop = 15
        playing()
        host.slider = 15 // at its end: a press would do nothing
        dac.volumeKey(louder = true)
        run(200)
        assertThat(host.dac.levels.last()).isEqualTo(AndroidVolume.levelAt(9, 15))
        assertThat(host.slider).isEqualTo(9)
    }

    @Test fun `the volume shown is the listener's last word, whatever the DAC's thread is at`() {
        levels.kept[KEY] = 20
        val first = playing()
        first.release()
        stream(48_000).play()
        host.turn(5) // before the DAC's thread has come to the new song
        dac.runPending()
        assertThat(dac.volume.value?.level).isEqualTo(5)
        host.turn(host.slider + 1)
        assertThat(dac.volume.value?.level).isEqualTo(6)
        run(200)
        assertThat(host.dac.levels.last()).isEqualTo(6)
    }

    /** What the first run on a phone showed: the keys move Android's volume and nothing else. */
    @Test fun `the volume keys move the DAC, whose level Android's volume shows from the start`() {
        host.sliderTop = 25
        host.slider = 25 // as somebody leaves it who sets the volume on the amplifier
        playing()
        assertThat(host.slider).isEqualTo(3) // 4 of 40
        assertThat(dac.volume.value?.level).isEqualTo(FakeStream.FIRST_LEVEL)
        repeat(4) {
            host.turn(host.slider + 1)
            run(1_000)
            assertThat(host.dac.levels.last()).isEqualTo(AndroidVolume.levelAt(host.slider, 25))
        }
        assertThat(host.dac.levels.last()).isEqualTo(11) // 7 of 25
        repeat(14) { host.turn(host.slider - 1) }
        run(100)
        assertThat(host.dac.levels.last()).isEqualTo(0)
    }

    @Test fun `a volume key pressed in Stash is the DAC's while a song plays on it, and else the phone's`() {
        host.slider = 20
        assertThat(dac.volumeKey(louder = true)).isFalse()
        assertThat(host.slider).isEqualTo(20)
        val stream = playing()
        assertThat(dac.volumeKey(louder = true)).isTrue()
        assertThat(dac.volume.value?.level).isEqualTo(FakeStream.FIRST_LEVEL + 1) // at the first press
        run(200)
        repeat(3) { assertThat(dac.volumeKey(louder = false)).isTrue() }
        run(100)
        assertThat(host.dac.levels.last()).isEqualTo(FakeStream.FIRST_LEVEL - 2)
        stream.pause()
        run(100)
        assertThat(dac.volumeKey(louder = true)).isFalse()
        assertThat(dac.volume.value?.level).isEqualTo(FakeStream.FIRST_LEVEL - 2)
    }

    @Test fun `showing the DAC's level is not the listener choosing one`() {
        playing()
        run(10_000)
        assertThat(levels.kept).isEmpty()
        playing(48_000)
        assertThat(host.dac.starts).containsExactly(-1, -1)
    }

    @Test fun `Android's volume moved while Android has the DAC is nothing to the DAC's level`() {
        levels.kept[KEY] = 17
        host.turn(3)
        playing()
        assertThat(host.dac.starts).containsExactly(17)
        assertThat(host.slider).isEqualTo(17)
        dac.handBack()
        host.androidLists = true
        run(700)
        host.turn(DacVolume.TOP)
        run(10_000)
        assertThat(levels.kept).containsExactly(KEY, 17)
        playing()
        assertThat(host.dac.starts).containsExactly(17)
    }

    @Test fun `turned down while Android has the DAC, it starts no louder the next time, and that is kept`() {
        levels.kept[KEY] = 17
        playing()
        dac.handBack()
        host.androidLists = true
        run(700)
        host.slider = 9 // Android has no word for Stash now
        playing()
        assertThat(host.dac.starts).containsExactly(9)
        assertThat(dac.volume.value?.level).isEqualTo(9)
        run(2_000)
        assertThat(levels.kept).containsExactly(KEY, 9)
    }

    @Test fun `left alone in between, the level stays what it was, however Android's own volume was brought down`() {
        levels.kept[KEY] = 17
        repeat(4) {
            playing()
            assertThat(host.dac.starts).containsExactly(17)
            host.slider = 14 // what as many decibels are in Android's own steps
            dac.handBack()
            host.androidLists = true
            run(700)
            assertThat(dac.returning()).isFalse()
        }
    }

    @Test fun `with Android's music on Bluetooth headphones a key is still one level`() {
        host.elsewhere = true
        playing()
        host.slider = 30
        host.turn(31)
        run(1_000)
        assertThat(host.dac.levels.last()).isEqualTo(FakeStream.FIRST_LEVEL + 1)
    }

    /** The step Android's volume had while it showed the DAC's level is up to 10 dB more when Android plays. */
    @Test fun `pulled out and plugged in again, Android's volume comes down before it plays`() {
        levels.kept[KEY] = 20
        playing()
        host.turn(DacVolume.TOP)
        run(2_000)
        host.unplug()
        run(2_000)
        assertThat(host.capped).isEmpty() // there is no volume of the DAC's now
        dac.settle()
        assertThat(host.capped).isEmpty()

        host.plugIn()
        dac.settle()
        assertThat(host.capped).containsExactly(-30.0) // of 40 and 20 the one they had before
        dac.settle()
        assertThat(host.capped).hasSize(1)
    }

    @Test fun `turned down and pulled out, it is the quieter level that counts`() {
        levels.kept[KEY] = 20
        playing()
        host.turn(6)
        run(100)
        host.unplug()
        run(1_000)
        host.plugIn()
        dac.settle()
        assertThat(host.capped).containsExactly(-51.0)
    }

    @Test fun `a DAC lost on its way back to Android has its volume brought down when Android gets it after all`() {
        levels.kept[KEY] = 20
        playing()
        dac.handBack()
        run(300)
        host.unplug()
        run(1_000)
        host.plugIn()
        dac.settle()
        assertThat(host.capped).containsExactly(-30.0)

        host.permitted = true
        playing()
        dac.handBack()
        run(6_000) // Android is too slow
        assertThat(lost).isEqualTo(2)
        host.androidLists = true
        dac.settle()
        assertThat(host.capped).containsExactly(-30.0, -30.0)
    }

    /** When its sound service has failed Android starts it again, and for a moment can't tell how loud a volume is. */
    @Test fun `a volume that could not be read is still owed`() {
        levels.kept[KEY] = 20
        playing()
        host.unplug()
        run(2_000)
        host.plugIn()
        host.volumeUnknown = true
        dac.settle()
        host.volumeUnknown = false
        assertThat(host.capped).isEmpty()
        dac.settle()
        assertThat(host.capped).containsExactly(-30.0)
    }

    @Test fun `and so it is when the music went elsewhere meanwhile, for that may have been the other output's volume`() {
        levels.kept[KEY] = 20
        playing()
        host.unplug()
        run(2_000)
        host.plugIn()
        host.meanwhile = { host.elsewhere = true }
        dac.settle()
        assertThat(host.capped).hasSize(1)
        host.meanwhile = {}
        dac.settle()
        assertThat(host.capped).hasSize(1)
        host.elsewhere = false
        dac.settle()
        assertThat(host.capped).containsExactly(-30.0, -30.0)
    }

    @Test fun `with Bluetooth headphones on it is brought down once they are off`() {
        levels.kept[KEY] = 20
        playing()
        host.elsewhere = true
        host.androidLists = true
        dac.handBack()
        run(3_000)
        assertThat(dac.returning()).isFalse()
        dac.settle()
        assertThat(host.capped).isEmpty()
        host.elsewhere = false
        dac.settle()
        assertThat(host.capped).containsExactly(-30.0)
    }

    @Test fun `while Stash has the DAC there is nothing to bring down`() {
        levels.kept[KEY] = 20
        playing()
        host.unplug()
        run(1_000)
        host.plugIn()
        host.permitted = true
        playing()
        host.androidLists = true
        dac.settle()
        assertThat(host.capped).isEmpty()
    }

    // ---- what Android does to its volume by itself -----------------------------------------------------------

    @Test fun `muted in Android the DAC is silent at once, and afterwards climbs back to where it was`() {
        levels.kept[KEY] = 20
        playing()
        host.mute(true)
        run(FakeHost.PUMP_MS)
        assertThat(host.dac.levels).containsExactly(0)
        assertThat(dac.volume.value?.level).isEqualTo(20) // the listener's, all the same
        run(10_000)
        val from = host.now
        host.mute(false)
        while (host.dac.levels.last() != 20) run(FakeHost.PUMP_MS)
        assertThat(host.now - from).isAtLeast(19 * ExclusiveDac.LEVEL_UP_MS)
        run(10_000)
        assertThat(host.dac.levels).containsExactlyElementsIn(0..20).inOrder()
        assertThat(levels.kept).containsExactly(KEY, 20)
    }

    @Test fun `taken while Android has it muted, not a sample is heard, nor of the next song`() {
        levels.kept[KEY] = 20
        host.mute(true)
        playing().release()
        playing(48_000)
        assertThat(host.dac.starts).containsExactly(0, 0)
        assertThat(host.dac.levels).isEmpty()
        assertThat(dac.volume.value?.level).isEqualTo(20)
        run(10_000)
        assertThat(levels.kept).containsExactly(KEY, 20)
        host.mute(false)
        run(1_000)
        assertThat(host.dac.levels.last()).isEqualTo(20)
    }

    @Test fun `a DAC they are new to, taken muted, comes up slowly to where the driver starts it`() {
        host.mute(true)
        playing()
        assertThat(host.dac.starts).containsExactly(0)
        assertThat(dac.volume.value?.level).isEqualTo(FakeStream.FIRST_LEVEL)
        val from = host.now
        host.mute(false)
        while (host.dac.levels.lastOrNull() != FakeStream.FIRST_LEVEL) run(FakeHost.PUMP_MS)
        assertThat(host.now - from).isAtLeast(3 * ExclusiveDac.LEVEL_UP_NEW_MS)
        run(10_000)
        assertThat(host.dac.levels.last()).isEqualTo(FakeStream.FIRST_LEVEL)
        assertThat(levels.kept).isEmpty()
        playing(48_000)
        assertThat(host.dac.starts).containsExactly(0, -1).inOrder()
    }

    @Test fun `the press louder that ends a mute counts from the level there was before it`() {
        levels.kept[KEY] = 20
        host.sliderTop = 15
        playing()
        host.mute(true)
        run(1_000)
        host.turn(host.slider + 1) // Android tells of the move first
        host.mute(false)
        run(2_000)
        assertThat(host.dac.levels.last()).isEqualTo(AndroidVolume.levelAt(9, 15))
    }

    @Test fun `quieter, while a muted DAC is coming back, is quieter than what is heard`() {
        levels.kept[KEY] = 30
        playing()
        host.mute(true)
        run(1_000)
        host.mute(false)
        run(200)
        val heard = host.dac.levels.last()
        assertThat(heard).isIn(5..15)
        host.turn(host.slider - 1)
        run(1_000)
        assertThat(host.dac.levels.last()).isEqualTo(heard - 1)
    }

    @Test fun `a volume Android moved by itself is made to show the level again, and moves nothing`() {
        levels.kept[KEY] = 20
        playing()
        host.slider = 36
        host.onVolume!!(VolumeMove(36, 36, host.sliderTop, ofDac = true))
        run(ExclusiveDac.SHOW_MS + 100)
        assertThat(host.slider).isEqualTo(20)
        assertThat(host.dac.levels).isEmpty()
    }

    @Test fun `once Bluetooth headphones are off again, Android's volume shows the DAC's level`() {
        levels.kept[KEY] = 20
        host.elsewhere = true
        playing()
        host.slider = 0
        host.androidLists = true
        host.elsewhere = false
        dac.settle() // as for every output that comes or goes
        run(ExclusiveDac.SHOW_MS + 100)
        assertThat(host.slider).isEqualTo(20)
        assertThat(host.dac.levels).isEmpty()
    }

    @Test fun `what is owed to Android's volume waits for Do Not Disturb to end`() {
        levels.kept[KEY] = 20
        playing()
        dac.handBack()
        host.androidLists = true
        host.mute(true)
        run(3_000)
        assertThat(dac.returning()).isFalse() // nobody waits for that
        assertThat(host.capped).isEmpty()
        host.mute(false) // no sooner, and at once
        assertThat(host.capped).containsExactly(-30.0)
        dac.settle()
        assertThat(host.capped).hasSize(1)
    }

    @Test fun `and for the end of a mute made with a key`() {
        levels.kept[KEY] = 20
        playing()
        host.mute(true)
        dac.handBack()
        host.androidLists = true
        run(3_000)
        assertThat(dac.returning()).isFalse()
        assertThat(host.capped).isEmpty()
        host.mute(false)
        assertThat(host.capped).containsExactly(-30.0)
    }

    @Test fun `quieter in Stash is quieter, also where Android's volume has none left`() {
        levels.kept[KEY] = 32
        playing()
        host.slider = 0
        host.deaf = true
        repeat(3) {
            assertThat(dac.volumeKey(louder = false)).isTrue()
            run(100)
            assertThat(host.dac.levels.last()).isEqualTo(32 - (it + 1) * ExclusiveDac.PRESS)
        }
        dac.volumeKey(louder = true) // above what Android allows it is for the listener to say yes first
        run(100)
        assertThat(host.dac.levels.last()).isEqualTo(32 - 3 * ExclusiveDac.PRESS)
    }

    @Test fun `on a new DAC quieter than it started is kept like any quieter level`() {
        playing()
        host.turn(2)
        run(1_500)
        assertThat(levels.kept).containsExactly(KEY, 2)
        host.turn(1)
        run(FakeHost.PUMP_MS)
        dac.handBack() // before that has lasted
        run(FakeHost.PUMP_MS)
        assertThat(levels.kept).containsExactly(KEY, 1)
    }

    @Test fun `turned down in the very moment a new song starts, that is kept as well`() {
        levels.kept[KEY] = 20
        playing().release()
        stream(48_000).play()
        host.turn(6)
        run(1_500)
        assertThat(host.dac.starts.last()).isEqualTo(6)
        assertThat(levels.kept).containsExactly(KEY, 6)
    }

    /** Its own volume control may do nothing: then it is as loud as it gets well before the top. */
    @Test fun `a DAC that was only ever turned down is still one whose loudness nobody knows`() {
        levels.kept[KEY] = 2
        playing()
        host.turn(DacVolume.TOP)
        run(3_000)
        assertThat(host.dac.levels.last()).isEqualTo(2 + ExclusiveDac.REACH)
        dac.handBack()
        run(20)

        // One without such a control is as loud as it is told.
        host.scale = UsbAudioDevice.SCALE_SOFTWARE
        levels.kept[SOFTWARE_KEY] = 2
        playing()
        host.turn(DacVolume.TOP - 1)
        run(3_000)
        assertThat(host.dac.levels.last()).isEqualTo(DacVolume.TOP - 1)
    }

    // ---- plugged in again ------------------------------------------------------------------------------------

    @Test fun `a DAC plugged in again under the same name is asked for again, whatever the answer was`() {
        for (yes in listOf(true, false)) {
            host.events.clear()
            host.plugIn()
            host.permitted = false
            dac.askOnce {}
            host.permitted = yes
            dac.answer(44_100, 2)
            dac.askOnce {}
            assertThat(host.events).containsExactly("ask")
            host.unplug()
            host.plugIn()
            assertThat((dac.answer(44_100, 2) as ExclusiveDac.Answer.No).miss).isEqualTo(ExclusiveMiss.NOT_ALLOWED)
            dac.askOnce {}
            assertThat(host.events).containsExactly("ask", "ask")
            host.unplug()
        }
    }

    @Test fun `a DAC Android keeps from Stash after a yes waits for the microphone, not for another yes`() {
        fun miss() = (dac.answer(44_100, 2) as ExclusiveDac.Answer.No).miss
        host.permitted = false
        dac.askOnce {}
        host.question!!(false)
        assertThat(miss()).isEqualTo(ExclusiveMiss.NOT_ALLOWED) // no is no
        dac.forgetRefusals()
        dac.askOnce {}
        host.question!!(true)
        assertThat(miss()).isEqualTo(ExclusiveMiss.MICROPHONE_OFF)
        dac.askOnce {}
        assertThat(host.events).containsExactly("ask", "ask")
        // Access is turned on: the earlier yes counts.
        host.permitted = true
        assertThat(dac.answer(44_100, 2)).isInstanceOf(ExclusiveDac.Answer.Yes::class.java)

        host.permitted = false
        dac.askOnce {}
        host.question!!(true)
        host.unplug()
        host.plugIn()
        assertThat(miss()).isEqualTo(ExclusiveMiss.NOT_ALLOWED) // nobody was asked about this one yet
    }

    @Test fun `without word of the unplugging, a permission that is gone is asked for again`() {
        host.permitted = false
        dac.askOnce {}
        host.permitted = true
        dac.answer(44_100, 2)
        host.permitted = false
        dac.askOnce {}
        assertThat(host.events).containsExactly("ask", "ask")
    }

    @Test fun `a DAC that failed gets another chance when it is plugged in again under the same name`() {
        host.openFails = UsbAudioException("transport", "claim refused")
        stream().play()
        dac.runPending()
        host.declared = emptyList()
        host.openFails = null
        assertThat((dac.answer(44_100, 2) as ExclusiveDac.Answer.No).miss).isEqualTo(ExclusiveMiss.FAILED)
        host.unplug()
        host.plugIn()
        host.permitted = true
        host.declared = listOf(UsbAudioOffer(24, 2, listOf(44_100))) // it may be another DAC
        assertThat(dac.answer(44_100, 2)).isInstanceOf(ExclusiveDac.Answer.Yes::class.java)
        assertThat((dac.answer(48_000, 2) as ExclusiveDac.Answer.No).miss).isEqualTo(ExclusiveMiss.RATE_NOT_ON_DAC)
    }

    // ---- a queue the phone has lost --------------------------------------------------------------------------

    @Test fun `a stall costs a moment, not the DAC - the song goes on at its level on a fresh queue`() {
        levels.kept[KEY] = 20
        val stream = playing()
        host.dac.stalled = true
        run(20)
        assertThat(host.dac.stops).isEqualTo(1)
        assertThat(stream.mustRebuild).isTrue() // the player builds another at its position
        assertThat(dac.holds).isTrue()
        stream.release()
        val next = playing()
        assertThat(next.positionUs).isGreaterThan(150_000)
        assertThat(host.opened).hasSize(1)
        assertThat(host.dac.starts).containsExactly(20, 20)
        assertThat(lost).isEqualTo(0)
        assertThat(dac.diagnostics()).contains("stalled: 1 times")
    }

    @Test fun `a DAC that stalls again and again is left to Android`() {
        repeat(ExclusiveDac.STALLS) {
            val stream = playing()
            host.dac.stalled = true
            run(20)
            assertThat(dac.holds).isTrue()
            stream.release()
        }
        val last = playing()
        host.dac.stalled = true
        run(20)
        assertThat(dac.holds).isFalse()
        assertThat(host.dac.closed).isTrue()
        assertThat(last.mustRebuild).isTrue()
        assertThat((dac.answer(44_100, 2) as ExclusiveDac.Answer.No).miss).isEqualTo(ExclusiveMiss.FAILED)
        assertThat(lost).isEqualTo(0) // Android plays on
    }

    @Test fun `a stall now and then is not counted for ever`() {
        repeat(3 * ExclusiveDac.STALLS) {
            val stream = playing()
            play(stream, song(stream, 1_000))
            host.dac.stalled = true
            run(20)
            assertThat(dac.holds).isTrue()
            stream.release()
            host.now += ExclusiveDac.STALLS_MS / 2
        }
    }

    @Test fun `a stall while paused is over by the time the listener plays on`() {
        val stream = playing()
        stream.pause()
        run(200)
        host.dac.stalled = true
        run(200)
        assertThat(dac.holds).isTrue()
        stream.play()
        run(20)
        assertThat(stream.mustRebuild).isTrue()
        stream.release()
        assertThat(playing().positionUs).isGreaterThan(150_000)
        assertThat(host.opened).hasSize(1)
    }

    // ---- never the phone's speaker ---------------------------------------------------------------------------

    @Test fun `a play asked for before a hand-back does not undo it`() {
        playing()
        host.androidLists = true
        val skipped = stream(48_000)
        skipped.play()
        dac.handBack()
        assertThat(dac.returning()).isTrue()
        dac.runPending()
        assertThat(dac.returning()).isTrue()
        assertThat(dac.holds).isFalse()
        assertThat(host.dac.closed).isTrue()
        assertThat(host.opened).hasSize(1)
        assertThat(skipped.isLost).isTrue()
        run(700)
        assertThat(dac.returning()).isFalse()
    }

    @Test fun `the DAC pulled out on its way back to Android pauses the music`() {
        playing()
        dac.handBack()
        run(300)
        host.plugged = null
        run(100)
        assertThat(lost).isEqualTo(1)
        assertThat(dac.losses).isEqualTo(1)
        assertThat(dac.returning()).isTrue()
        run(600)
        assertThat(dac.returning()).isFalse()
        assertThat(lost).isEqualTo(1)
    }

    @Test fun `a DAC nobody has is Stash's to play on, and Android is asked once to take it`() {
        host.androidLists = false
        assertThat(dac.stranded()).isTrue()
        dac.handBack()
        assertThat(dac.returning()).isFalse()
        dac.handBack(rescue = true)
        assertThat(dac.returning()).isTrue()
        run(700)
        assertThat(host.events).containsExactly("open", "close").inOrder()
        host.androidLists = true
        run(20)
        assertThat(dac.returning()).isFalse()
        assertThat(dac.stranded()).isFalse()

        host.androidLists = false
        dac.handBack(rescue = true)
        assertThat(dac.returning()).isFalse()
        host.elsewhere = true
        assertThat(dac.stranded()).isFalse()
    }

    @Test fun `what waits for the DAC can wait for it to be back with Android`() = kotlinx.coroutines.test.runTest {
        playing()
        host.androidLists = true
        var back = false
        val waiting = launch { dac.handBackAndWait(); back = true }
        testScheduler.runCurrent()
        assertThat(back).isFalse()
        run(700)
        waiting.join()
        assertThat(back).isTrue()
    }

    @Test fun `what a DAC declares decides, and Android's permission before that`() {
        host.permitted = false
        assertThat((dac.answer(44_100, 2) as ExclusiveDac.Answer.No).miss).isEqualTo(ExclusiveMiss.NOT_ALLOWED)
        host.permitted = true
        assertThat((dac.answer(96_000, 2) as ExclusiveDac.Answer.Yes).format.sample).isEqualTo(SampleFormat.INT24)
        assertThat((dac.answer(192_000, 2) as ExclusiveDac.Answer.No).miss).isEqualTo(ExclusiveMiss.RATE_NOT_ON_DAC)
        host.plugged = null
        assertThat(dac.answer(44_100, 2)).isNull()
    }

    @Test fun `Android's question is put up once for a plug-in, and again when the mode is chosen again`() {
        host.permitted = false
        var answered = 0
        repeat(3) { dac.askOnce { answered++ } }
        assertThat(host.events).containsExactly("ask")
        host.question!!(false)
        assertThat(answered).isEqualTo(1)
        dac.forgetRefusals()
        dac.askOnce {}
        assertThat(host.events).containsExactly("ask", "ask")
        host.permitted = true
        dac.forgetRefusals()
        dac.askOnce {}
        assertThat(host.events).hasSize(2)
    }

    @Test fun `the music waits for the answer to Android's question, and by its end what follows is known`() {
        host.permitted = false
        assertThat(dac.asking()).isFalse()
        for (yes in listOf(false, true)) {
            dac.forgetRefusals()
            var waits = false
            dac.askOnce { waits = dac.asking() }
            repeat(4) {
                assertThat(dac.asking()).isTrue()
                host.now += 5_000
            }
            host.question!!(yes)
            assertThat(waits).isTrue() // for whoever is told the answer
            assertThat(dac.asking()).isFalse()
        }
    }

    @Test fun `it waits for no answer that can't be given, and for none for ever`() {
        host.permitted = false
        host.screenOn = false
        dac.askOnce {}
        host.screenOn = true // the question is still there, but the music plays by now
        assertThat(dac.asking()).isFalse()

        dac.forgetRefusals()
        dac.askOnce {}
        assertThat(dac.asking()).isTrue()
        host.screenOn = false
        host.now += ExclusiveDac.LOOK_MS
        assertThat(dac.asking()).isFalse()
        host.screenOn = true
        assertThat(dac.asking()).isFalse()

        dac.forgetRefusals()
        dac.askOnce {}
        host.now += ExclusiveDac.ANSWER_MS - 1
        assertThat(dac.asking()).isTrue()
        host.now += 1
        assertThat(dac.asking()).isFalse()

        dac.forgetRefusals()
        host.asks = false // Android would not
        dac.askOnce {}
        assertThat(dac.asking()).isFalse()
        assertThat(host.events).containsExactly("ask", "ask", "ask", "ask")
    }

    /** The question goes with the DAC, as a no. That may be heard of before the unplugging or after it. */
    @Test fun `pulled out while Android asks, the music that waits is lost to it and has to pause`() {
        for (answerFirst in listOf(true, false)) {
            val losses = dac.losses
            val told = lost
            var answered = 0
            host.plugIn()
            host.permitted = false
            dac.askOnce { answered++ }
            val question = host.question!!
            if (answerFirst) host.plugged = null else host.unplug()
            if (answerFirst) question(false)
            assertThat(dac.asking()).isFalse()
            assertThat(dac.losses).isEqualTo(losses + 1)
            assertThat(lost).isEqualTo(told + 1)

            if (answerFirst) host.onUnplugged!!("/dev/bus/usb/001/002") else question(false)
            assertThat(dac.losses).isEqualTo(losses + 1)
            assertThat(lost).isEqualTo(told + 1)
            assertThat(answered).isEqualTo(0)
        }
        // Nothing waited: a DAC pulled out then is Android's to tell of.
        host.plugIn()
        host.unplug()
        assertThat(lost).isEqualTo(2)
    }

    @Test fun `a late answer to an earlier question is not the answer to this one`() {
        host.permitted = false
        dac.askOnce {}
        val earlier = host.question!!
        host.unplug()
        host.plugIn()
        dac.askOnce {}
        earlier(false)
        assertThat(dac.asking()).isTrue()
        host.question!!(false)
        assertThat(dac.asking()).isFalse()
    }

    @Test fun `untouched is told for what lasts, not for every fade`() {
        levels.kept[KEY] = 20
        val stream = playing()
        play(stream, song(stream, 600))
        assertThat(dac.untouched.value).isTrue()
        dac.handBack()
        run(20)
        assertThat(dac.untouched.value).isFalse()
    }

    @Test fun `the diagnostics say what the DAC declares, what was refused and how the last hand-back went`() {
        playing()
        dac.handBack()
        host.openFails = UsbAudioException("transport", "claim refused")
        run(20)
        stream(48_000).play()
        dac.runPending()
        val text = dac.diagnostics()
        assertThat(text).contains("DAC: JA11 (2972:0047), Stash may use it")
        assertThat(text).contains("declares 24-bit, 2 ch: 44100/48000/96000")
        assertThat(text).contains("refused the DAC: UsbAudioException(transport): claim refused")
        assertThat(text).contains("last hand-back")
        assertThat(text).doesNotContain("/dev/bus")
    }

    @Test fun `on its own thread a song goes through whole and the DAC comes back`() {
        val real = ExclusiveDac(host, levels, { host.now }, scope, ownThread = true)
        val yes = real.answer(48_000, 2) as ExclusiveDac.Answer.Yes
        val stream = real.stream(MixerDecision.Exclusive(yes.dac, yes.format), 0)
        val song = song(stream, 2_000)
        val buffer = ByteBuffer.wrap(song)
        stream.play()
        val until = System.nanoTime() + 20_000_000_000L
        while (!stream.write(buffer, 1, 0) || stream.positionUs < 2_000_000) {
            check(System.nanoTime() < until) { "stuck at ${stream.positionUs} us, ${buffer.remaining()} bytes left" }
            Thread.yield()
        }
        assertThat(host.dac.heard.toByteArray()).isEqualTo(song)
        real.handBack()
        while (!host.dac.closed) check(System.nanoTime() < until) { "never handed back" }
    }
}
