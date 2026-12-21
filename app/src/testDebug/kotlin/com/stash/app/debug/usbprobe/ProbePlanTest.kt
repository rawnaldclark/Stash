package com.stash.app.debug.usbprobe

import com.stash.core.usbaudio.UsbAudioStats
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ProbePlanTest {
    /**
     * A description as the driver really writes it: the files are written and checked by the driver's own test
     * (core/usbaudio/jni/src/report.rs, `the_descriptions_the_probe_is_tested_with_are_these`), so a change of the
     * description's format fails there first and then shows here.
     */
    private fun description(name: String): String {
        val path = "core/usbaudio/jni/tests/fixtures/$name"
        val file = listOf(File("../$path"), File(path)).firstOrNull { it.isFile }
            ?: error("$path not found from ${File(".").absolutePath}")
        return file.readText()
    }

    private val threeRates get() = description("describe-uac2-fake.txt")
    private val only48k get() = description("describe-uac2-fake-48k-only.txt")

    // ---- which tones the unattended run plays ----------------------------------------------------------------

    @Test fun `the format table is read rate by rate`() {
        assertEquals(
            mapOf(44_100 to setOf(16, 24, 32), 48_000 to setOf(16, 24, 32), 96_000 to setOf(16, 24, 32)),
            ProbePlan.carried(threeRates),
        )
        // The DAC whose clock only lists 48 kHz: 44.1 kHz has its lines, and every one says no.
        assertEquals(mapOf(44_100 to emptySet(), 48_000 to setOf(16, 24, 32)), ProbePlan.carried(only48k))
        assertNull(ProbePlan.carried("device 1234:5678\n== playback settings ==\n  none\n"))
    }

    @Test fun `a DAC with all three rates gets all three tones at 16 bits`() {
        val steps = ProbePlan.auto(threeRates)
        assertEquals(listOf(44_100, 48_000, 96_000), steps.map { it.rate })
        assertEquals(listOf<Int?>(16, 16, 16), steps.map { it.bits })
    }

    @Test fun `rates the DAC does not offer are skipped with the reason`() {
        val steps = ProbePlan.auto(only48k)
        assertEquals(listOf(44_100, 48_000, 96_000), steps.map { it.rate })
        assertEquals(listOf(null, 16, null), steps.map { it.bits })
        // 44.1 kHz always has lines in the table (and here they all refuse); 96 kHz has none at all.
        assertTrue(steps[0].why, steps[0].why.contains("no setting that carries 44100 Hz"))
        assertTrue(steps[2].why, steps[2].why.contains("does not list 96000 Hz"))
    }

    @Test fun `a DAC without 16-bit settings is played at the narrowest depth it has`() {
        val report = """
            == which setting carries which stereo format (first is the one used) ==
              44100 Hz 16-bit: NO SETTING carries it
                  not interface 1 alt 1: something
              44100 Hz 24-bit: interface 1 alt 1 (24-bit in 3 bytes, asynchronous following feedback, rate listed)
              44100 Hz 32-bit: interface 1 alt 2 (32-bit in 4 bytes, asynchronous following feedback, rate listed)
              48000 Hz 16-bit: NO SETTING carries it
              48000 Hz 24-bit: NO SETTING carries it
              48000 Hz 32-bit: interface 1 alt 2 (32-bit in 4 bytes, asynchronous following feedback, rate listed)
        """.trimIndent()
        val steps = ProbePlan.auto(report, rates = listOf(44_100, 48_000))
        assertEquals(listOf<Int?>(24, 32), steps.map { it.bits })
        assertTrue(steps[0].why, steps[0].why.contains("using 24-bit"))
        // Asked for 24-bit, a DAC that carries it is played at 24-bit.
        assertEquals(listOf<Int?>(24, 24, 24), ProbePlan.auto(threeRates, preferredBits = 24).map { it.bits })
    }

    @Test fun `a description without a table leaves the decision to the driver`() {
        val steps = ProbePlan.auto("something else entirely", rates = listOf(44_100, 96_000))
        assertEquals(listOf<Int?>(16, 16), steps.map { it.bits })
        assertTrue(steps.all { it.why.contains("no format table") })
    }

    // ---- what was asked -------------------------------------------------------------------------------------

    @Test fun `the commands of the adb lines`() {
        assertEquals(ProbeCommand.Describe, ProbePlan.parse(null, mapOf("cmd" to "describe")))
        assertEquals(ProbeCommand.Stop, ProbePlan.parse(null, mapOf("cmd" to "STOP")))
        assertEquals(ProbeCommand.Help, ProbePlan.parse("android.intent.action.MAIN", emptyMap()))
        assertEquals(
            ProbeCommand.Tone(44_100, 24, 5),
            ProbePlan.parse(null, mapOf("cmd" to "tone", "rate" to "44100", "bits" to "24", "seconds" to "5")),
        )
        assertEquals(ProbeCommand.Tone(48_000, 16, 5), ProbePlan.parse(null, mapOf("cmd" to "tone")))
        val auto = ProbeCommand.Auto(listOf(44_100, 48_000, 96_000), 16, 8)
        assertEquals(auto, ProbePlan.parse(null, mapOf("auto" to "true")))
        assertEquals(auto, ProbePlan.parse(null, mapOf("cmd" to "auto")))
        assertEquals(ProbeCommand.Help, ProbePlan.parse(null, mapOf("auto" to "false")))
        // Started by the system as the handler of an attached DAC: the unattended run.
        assertEquals(auto, ProbePlan.parse("android.hardware.usb.action.USB_DEVICE_ATTACHED", emptyMap()))
        assertEquals(
            ProbeCommand.Auto(listOf(48_000, 192_000), 24, 3),
            ProbePlan.parse(null, mapOf("auto" to "true", "rates" to "48000, 192000,48000", "bits" to "24", "seconds" to "3")),
        )
    }

    @Test fun `no tone is longer than fifteen seconds`() {
        assertEquals(15, ProbePlan.MAX_SECONDS)
        assertEquals(15, ProbePlan.seconds(600, 5))
        assertEquals(1, ProbePlan.seconds(0, 5))
        assertEquals(1, ProbePlan.seconds(-3, 5))
        assertEquals(8, ProbePlan.seconds(null, 8))
        assertEquals(ProbeCommand.Tone(48_000, 16, 15), ProbePlan.parse(null, mapOf("cmd" to "tone", "seconds" to "3600")))
        assertEquals(15, (ProbePlan.parse(null, mapOf("auto" to "true", "seconds" to "99")) as ProbeCommand.Auto).seconds)
    }

    @Test fun `what makes no sense is refused, not guessed`() {
        fun invalid(vararg extras: Pair<String, String>) = ProbePlan.parse(null, mapOf(*extras)) is ProbeCommand.Invalid
        assertTrue(invalid("cmd" to "play"))
        assertTrue(invalid("cmd" to "tone", "bits" to "20"))
        assertTrue(invalid("cmd" to "tone", "rate" to "fast"))
        assertTrue(invalid("cmd" to "tone", "rate" to "100"))
        assertTrue(invalid("cmd" to "tone", "seconds" to "long"))
        assertTrue(invalid("auto" to "true", "rates" to "44100,x"))
        assertTrue(invalid("auto" to "true", "rates" to ","))
        assertFalse(invalid("cmd" to "stop", "bits" to "20"))
    }

    // ---- small things ----------------------------------------------------------------------------------------

    @Test fun `a DAC is a device with an audio streaming interface`() {
        assertTrue(ProbePlan.hasAudioStreaming(listOf(1 to 1, 1 to 2, 3 to 0)))
        assertFalse(ProbePlan.hasAudioStreaming(listOf(1 to 1, 1 to 3))) // audio control and MIDI only
        assertFalse(ProbePlan.hasAudioStreaming(listOf(8 to 6, 3 to 1)))
        assertFalse(ProbePlan.hasAudioStreaming(emptyList()))
    }

    @Test fun `the line of numbers says what the task asked to see`() {
        val values = LongArray(UsbAudioStats.LENGTH)
        values[0] = 132_300 // frames played
        values[4] = 2 // underruns
        values[5] = 96
        values[8] = 375 // feedback reports
        values[10] = 44_100_123 // the DAC's rate, millihertz
        values[11] = 24_000 // packets ok
        values[12] = 3
        values[13] = 1 // transfer errors
        values[14] = -71
        values[15] = 0x000b_0666
        val line = ProbePlan.statsLine(3, UsbAudioStats.from(values))
        for (part in listOf(
            "t=3s", "frames=132300", "packets ok=24000 failed=3", "transfer_errors=1", "last_error=-71",
            "underruns=2 (96 frames)", "dac_rate=44100.123 Hz", "feedback reports=375", "last=0x000b0666", "bit_perfect=no",
        )) {
            assertTrue("$part in: $line", line.contains(part))
        }
        val before = LongArray(UsbAudioStats.LENGTH).also {
            it[10] = -1
            it[15] = -1
        }
        assertTrue(ProbePlan.statsLine(0, UsbAudioStats.from(before)).contains("dac_rate=none feedback reports=0 ignored=0 last=none"))
    }

    @Test fun `the hand-back is only called confirmed when the kernel's driver is back`() {
        val back = """
            release interface 1 -> ok
            host: interface 1: RELEASEINTERFACE ok
            release interface 0 (asking the kernel's driver back) -> ok
            host: interface 0: RELEASEINTERFACE ok
            host: interface 0: CONNECT ok; now driver "snd-usb-audio"
        """.trimIndent()
        val line = ProbePlan.handBack(back)
        assertTrue(line, line.startsWith("hand-back: released 2 of 2 interfaces; interface 0: driver \"snd-usb-audio\". CONFIRMED"))

        val notBack = """
            release interface 1 -> ok
            release interface 0 (asking the kernel's driver back) -> ok
            host: interface 0: CONNECT failed, errno 19 (the USB device is gone); now no driver
        """.trimIndent()
        assertTrue(ProbePlan.handBack(notBack), ProbePlan.handBack(notBack).contains("NOT CONFIRMED: no interface reports a kernel driver"))

        val stillOurs = "release interface 0 (asking the kernel's driver back) -> ok\nhost: interface 0: CONNECT ok; now driver \"usbfs\""
        assertTrue(ProbePlan.handBack(stillOurs).contains("NOT CONFIRMED"))

        val failed = "release interface 0 (asking the kernel's driver back) -> FAILED: the USB device is gone"
        assertTrue(ProbePlan.handBack(failed), ProbePlan.handBack(failed).contains("released 0 of 1 interfaces"))
        assertTrue(ProbePlan.handBack(failed).contains("NOT CONFIRMED"))
        assertTrue(ProbePlan.handBack("").contains("names no released interface"))
    }

    @Test fun `the guided test starts with the CD rate and ends with it for long`() {
        val tones = ProbePlan.GUIDED_TONES
        assertEquals(GuidedTone(44_100, 16, 6), tones.first())
        assertEquals(GuidedTone(44_100, 16, 30, long = true), tones.last())
        assertTrue(tones.dropLast(1).none { it.long })

        // A 48 kHz adapter (001f:0b21) as the driver describes it: the CD rate is skipped, the long tone is not.
        val only48 = """
            == which setting carries which stereo format (first is the one used) ==
              44100 Hz 16-bit: NO SETTING carries it
              44100 Hz 24-bit: NO SETTING carries it
              48000 Hz 16-bit: interface 1 alt 1 (16-bit in 2 bytes, adaptive, rate listed)
              48000 Hz 24-bit: NO SETTING carries it
        """.trimIndent()
        assertEquals(null, ProbePlan.guidedStep(only48, tones.first()).bits)
        assertEquals(44_100, ProbePlan.guidedStep(only48, tones.first()).rate)
        val long = ProbePlan.guidedStep(only48, tones.last())
        assertEquals(48_000 to 16, long.rate to long.bits)
    }

    @Test fun `rates and Android's modes read as words`() {
        assertEquals("44.1 kHz", ProbePlan.khz(44_100))
        assertEquals("48 kHz", ProbePlan.khz(48_000))
        assertEquals("176.4 kHz", ProbePlan.khz(176_400))
        assertEquals("48000 Hz 16-bit channels 0xc shared", ProbePlan.mixerMode(48_000, 2, 0xc, 0, 0))
        assertEquals("96000 Hz 32-bit channel index 0x3 BIT-PERFECT", ProbePlan.mixerMode(96_000, 22, 0, 3, 1))
        assertEquals("96000 Hz encoding 99 channels 0xc behavior 7", ProbePlan.mixerMode(96_000, 99, 0xc, 0, 7))
    }

    @Test fun `descriptor bytes are written 32 to a line`() {
        val lines = ProbePlan.hexLines(ByteArray(40) { (it * 7).toByte() })
        assertEquals(2, lines.size)
        assertTrue(lines[0], lines[0].startsWith("0000: 00 07 0e 15"))
        assertTrue(lines[1], lines[1].startsWith("0020: e0 e7"))
        assertTrue(lines.all { it.length <= 6 + 32 * 3 })
    }
}
