package com.stash.core.media.output

import com.google.common.truth.Truth.assertThat
import com.stash.core.data.prefs.HiResOutputMode
import org.junit.Test

class SignalPathExplainerTest {

    private val flac2496 = SourceFormat("FLAC", lossless = true, sampleRate = 96_000, bitsPerSample = 24, channelCount = 2)
    private val flac1644 = SourceFormat("FLAC", lossless = true, sampleRate = 44_100, bitsPerSample = 16, channelCount = 2)
    private val usb = OutputDevice(OutputDeviceKind.USB, "FiiO KA3")

    private fun out(
        rate: Int = 96_000,
        mixer: MixerPath = MixerPath.SHARED,
        mixerRate: Int? = 48_000,
        track: SampleFormat = SampleFormat.FLOAT,
        device: OutputDevice? = usb,
        mode: HiResOutputMode = HiResOutputMode.STANDARD,
        reason: MixerDecision.Reason? = MixerDecision.Reason.MODE_STANDARD,
        mixerFormat: SampleFormat? = null,
        miss: BitPerfectMiss? = null,
        offered: List<Int> = emptyList(),
    ) = OutputPathState(
        sampleRate = rate, channelCount = 2, decodedFormat = SampleFormat.FLOAT, trackFormat = track,
        mixer = mixer, mixerSampleRate = mixerRate, mixerFormat = mixerFormat, device = device, mode = mode,
        bitPerfectMiss = miss, sharedReason = reason, offeredRates = offered,
    )

    /** Match mode on a USB DAC at the source's own rate. */
    private fun matched(rate: Int, format: SampleFormat?, miss: BitPerfectMiss? = null) = out(
        rate = rate, mixer = MixerPath.MATCHED, mixerRate = rate, mode = HiResOutputMode.MATCH_RATE, reason = null,
        mixerFormat = format, miss = miss,
    )

    @Test fun `tuning shows on the Stash line and the headline`() {
        val v = SignalPathExplainer.explain(flac2496, matched(96_000, SampleFormat.INT24), dspActive = false, tuningHz = 432f)!!
        val stash = v.stages.first { it.title == "Stash" }
        assertThat(stash.detail).isEqualTo("Retuned to A = 432 Hz in 32-bit float (no truncation)")
        assertThat(stash.ok).isFalse()
        assertThat(v.quality).isEqualTo(SignalQuality.ENHANCED)
        assertThat(v.headline).isEqualTo("Lossless + retuned to A = 432 Hz")
    }

    @Test fun `a fractional reference keeps its decimal`() {
        val v = SignalPathExplainer.explain(flac1644, matched(44_100, SampleFormat.INT24), false, tuningHz = 431.5f)!!
        assertThat(v.stages.first { it.title == "Stash" }.detail).startsWith("Retuned to A = 431.5 Hz")
    }

    @Test fun `tuning with the EQ names both`() {
        val v = SignalPathExplainer.explain(flac2496, matched(96_000, SampleFormat.INT24), dspActive = true, tuningHz = 444f)!!
        assertThat(v.stages.first { it.title == "Stash" }.detail)
            .isEqualTo("Retuned to A = 444 Hz · EQ / normalization in 32-bit float (no truncation)")
        assertThat(v.headline).isEqualTo("Lossless + retuned + your EQ")
    }

    @Test fun `bit-perfect chosen while tuned explains the matched fallback`() {
        val v = SignalPathExplainer.explain(
            flac2496, matched(96_000, SampleFormat.INT24, miss = BitPerfectMiss.TUNING), false, tuningHz = 432f,
        )!!
        val android = v.stages.first { it.title == "Android" }
        assertThat(android.detail).isEqualTo("Matched to 96 kHz / 24-bit, not resampled (bit-perfect needs standard tuning)")
        assertThat(android.ok).isTrue()
    }

    @Test fun `standard tuning reads as untouched`() {
        val v = SignalPathExplainer.explain(flac2496, matched(96_000, SampleFormat.INT24), false, tuningHz = null)!!
        assertThat(v.stages.first { it.title == "Stash" }.detail).startsWith("Untouched")
        assertThat(v.headline).isEqualTo("Hi-Res, not resampled")
        // A 440 that slips through is still standard.
        val same = SignalPathExplainer.explain(flac2496, matched(96_000, SampleFormat.INT24), false, tuningHz = 440f)!!
        assertThat(same).isEqualTo(v)
    }

    @Test fun `a lossy source stays lossy, retuned or not`() {
        val opus = SourceFormat("Opus", lossless = false, sampleRate = 48_000, bitsPerSample = null, channelCount = 2)
        val v = SignalPathExplainer.explain(opus, matched(48_000, SampleFormat.INT24), false, tuningHz = 432f)!!
        assertThat(v.quality).isEqualTo(SignalQuality.LOSSY)
        assertThat(v.stages.first { it.title == "Stash" }.detail).startsWith("Retuned to A = 432 Hz")
    }

    @Test fun `no output yet means nothing to explain`() {
        assertThat(SignalPathExplainer.explain(flac2496, null, false)).isNull()
    }

    @Test fun `shared mixer at a different rate is called out as resampling, with the fix`() {
        val v = SignalPathExplainer.explain(flac2496, out(), dspActive = false)!!
        assertThat(v.quality).isEqualTo(SignalQuality.RESAMPLED)
        assertThat(v.headline).isEqualTo("Resampled to 48 kHz by Android")
        val android = v.stages.first { it.title == "Android" }
        assertThat(android.ok).isFalse()
        // The sheet is the only place resampling is told (the quality line carries no badge for it).
        assertThat(android.detail).startsWith("Resampled to 48 kHz")
        assertThat(android.detail).contains("turn on Hi-Res USB output")
    }

    @Test fun `a rate the phone leaves out is the phone's doing, never the DAC's`() {
        val cd = SourceFormat("FLAC", lossless = true, sampleRate = 44_100, bitsPerSample = 16, channelCount = 2)
        fun android(o: OutputPathState) =
            SignalPathExplainer.explain(cd, o, dspActive = false)!!.stages.first { it.title == "Android" }.detail

        val cut = out(
            rate = 44_100, mode = HiResOutputMode.BIT_PERFECT, reason = MixerDecision.Reason.RATE_NOT_OFFERED,
            offered = listOf(48_000, 88_200, 96_000),
        )
        assertThat(android(cut)).isEqualTo(
            "Resampled to 48 kHz (this phone doesn't offer 44.1 kHz for this DAC; it offers 48, 88.2, 96 kHz)",
        )
        assertThat(android(cut)).doesNotContain("your DAC doesn't")

        val nothing = out(rate = 44_100, mode = HiResOutputMode.BIT_PERFECT, reason = MixerDecision.Reason.NOTHING_OFFERED)
        assertThat(android(nothing))
            .isEqualTo("Resampled to 48 kHz (this phone gives apps no control of the DAC's sample rate)")

        val refused = out(rate = 44_100, mode = HiResOutputMode.BIT_PERFECT, reason = MixerDecision.Reason.REJECTED)
        assertThat(android(refused)).isEqualTo("Resampled to 48 kHz (Android refused 44.1 kHz on this DAC)")

        val onlyBitPerfect = out(rate = 44_100, mode = HiResOutputMode.MATCH_RATE, reason = MixerDecision.Reason.BIT_PERFECT_ONLY_AT_RATE)
        assertThat(android(onlyBitPerfect)).isEqualTo(
            "Resampled to 48 kHz (at 44.1 kHz this phone offers only bit-perfect, which this song can't have right now)",
        )
    }

    @Test fun `matched USB mixer with a hi-res source is hi-res, not resampled`() {
        val v = SignalPathExplainer.explain(
            flac2496, out(mixer = MixerPath.MATCHED, mixerRate = 96_000, mode = HiResOutputMode.MATCH_RATE, reason = null), false,
        )!!
        assertThat(v.quality).isEqualTo(SignalQuality.LOSSLESS)
        assertThat(v.headline).isEqualTo("Hi-Res, not resampled")
        assertThat(v.stages.all { it.ok }).isTrue()
    }

    @Test fun `bit-perfect to a USB DAC is bit-perfect, and says the EQ is bypassed`() {
        val v = SignalPathExplainer.explain(
            flac2496,
            out(mixer = MixerPath.BIT_PERFECT, mixerRate = 96_000, track = SampleFormat.INT24, mode = HiResOutputMode.BIT_PERFECT, reason = null),
            dspActive = true, // EQ on, but bit-perfect bypasses it
        )!!
        assertThat(v.quality).isEqualTo(SignalQuality.BIT_PERFECT)
        assertThat(v.stages.first { it.title == "Stash" }.detail).contains("bypassed")
    }

    @Test fun `bit-perfect into a 16-bit-only DAC with a 24-bit source is not claimed bit-perfect`() {
        val v = SignalPathExplainer.explain(
            flac2496,
            out(mixer = MixerPath.BIT_PERFECT, mixerRate = 96_000, track = SampleFormat.INT16, mode = HiResOutputMode.BIT_PERFECT, reason = null),
            false,
        )!!
        assertThat(v.quality).isNotEqualTo(SignalQuality.BIT_PERFECT)
    }

    @Test fun `CD-quality on the speaker at 44_1 kHz native is lossless`() {
        val v = SignalPathExplainer.explain(
            flac1644,
            out(rate = 44_100, mixerRate = 44_100, device = OutputDevice(OutputDeviceKind.SPEAKER, "Phone speaker")),
            false,
        )!!
        assertThat(v.quality).isEqualTo(SignalQuality.LOSSLESS)
        assertThat(v.headline).isEqualTo("Lossless, not resampled")
    }

    @Test fun `active EQ is shown as processing, not hidden`() {
        val v = SignalPathExplainer.explain(flac1644, out(rate = 44_100, mixerRate = 44_100), dspActive = true)!!
        assertThat(v.quality).isEqualTo(SignalQuality.ENHANCED)
        assertThat(v.stages.first { it.title == "Stash" }.ok).isFalse()
    }

    @Test fun `lossy source wins over everything`() {
        val opus = SourceFormat("Opus", lossless = false, sampleRate = 48_000, bitsPerSample = null, channelCount = 2)
        val v = SignalPathExplainer.explain(opus, out(rate = 48_000), false)!!
        assertThat(v.quality).isEqualTo(SignalQuality.LOSSY)
    }

    @Test fun `bluetooth is flagged as re-encoded`() {
        val bt = OutputDevice(OutputDeviceKind.BLUETOOTH, "WH-1000XM5")
        val v = SignalPathExplainer.explain(flac1644, out(rate = 44_100, mixerRate = 44_100, device = bt), false)!!
        val dev = v.stages.last()
        assertThat(dev.ok).isFalse()
        assertThat(dev.detail).contains("re-encoded")
    }

    @Test fun `a 16-bit-only DAC shows the last step down to 16-bit, not just the float output`() {
        // The device case: the mixer ran PCM_16 at 48 kHz while the sheet said "32-bit float".
        val flac2448 = SourceFormat("FLAC", lossless = true, sampleRate = 48_000, bitsPerSample = 24, channelCount = 2)
        val v = SignalPathExplainer.explain(flac2448, matched(48_000, SampleFormat.INT16), false)!!
        val android = v.stages.first { it.title == "Android" }
        assertThat(android.detail).isEqualTo("Matched to 48 kHz / 16-bit (your DAC's maximum)")
        assertThat(android.ok).isFalse()
        assertThat(v.stages.first { it.title == "Output" }.detail).isEqualTo("48 kHz · 32-bit float")
        // 16 bits reach the DAC: not claimed as hi-res.
        assertThat(v.headline).isEqualTo("Lossless, not resampled")
    }

    @Test fun `a matched mixer at least as wide as the source names its format and costs nothing`() {
        val cd = SignalPathExplainer.explain(flac1644, matched(44_100, SampleFormat.INT16), false)!!
        assertThat(cd.stages.first { it.title == "Android" }.detail).isEqualTo("Matched to 44.1 kHz / 16-bit, not resampled")
        assertThat(cd.stages.all { it.ok }).isTrue()

        val hiRes = SignalPathExplainer.explain(flac2496, matched(96_000, SampleFormat.INT32), false)!!
        assertThat(hiRes.stages.first { it.title == "Android" }.detail).isEqualTo("Matched to 96 kHz / 32-bit, not resampled")
        assertThat(hiRes.headline).isEqualTo("Hi-Res, not resampled")
    }

    @Test fun `bit-perfect served as rate matching says why`() {
        fun detail(miss: BitPerfectMiss) = SignalPathExplainer.explain(
            flac2496, matched(96_000, SampleFormat.INT24, miss).copy(mode = HiResOutputMode.BIT_PERFECT), false,
        )!!.stages.first { it.title == "Android" }.detail
        assertThat(detail(BitPerfectMiss.LISTEN_TOGETHER))
            .isEqualTo("Matched to 96 kHz / 24-bit, not resampled (bit-perfect is off during Listen Together)")
        assertThat(detail(BitPerfectMiss.SPEED)).endsWith("(bit-perfect needs 1x speed)")
        assertThat(detail(BitPerfectMiss.EQUALIZER)).endsWith("(bit-perfect is off for the equalizer)")
        assertThat(detail(BitPerfectMiss.NOT_OFFERED)).endsWith("(bit-perfect not offered at this rate)")
    }

    @Test fun `a narrowed mixer and a bit-perfect miss share one note`() {
        val flac2448 = SourceFormat("FLAC", lossless = true, sampleRate = 48_000, bitsPerSample = 24, channelCount = 2)
        val v = SignalPathExplainer.explain(flac2448, matched(48_000, SampleFormat.INT16, BitPerfectMiss.NOT_OFFERED), false)!!
        assertThat(v.stages.first { it.title == "Android" }.detail)
            .isEqualTo("Matched to 48 kHz / 16-bit (your DAC's maximum; bit-perfect not offered at this rate)")
    }

    @Test fun `khz formatting`() {
        assertThat(SignalPathExplainer.khz(44_100)).isEqualTo("44.1 kHz")
        assertThat(SignalPathExplainer.khz(96_000)).isEqualTo("96 kHz")
        assertThat(SignalPathExplainer.khz(352_800)).isEqualTo("352.8 kHz")
    }

    @Test fun `the streaming service heads the Source line`() {
        val v = SignalPathExplainer.explain(flac2496, out(), dspActive = false)!!.withService("Qobuz")
        assertThat(v.stages.first { it.title == "Source" }.detail).isEqualTo("Qobuz · FLAC · 24-bit · 96 kHz")
        // Only the Source line changes.
        assertThat(v.stages.drop(1)).isEqualTo(SignalPathExplainer.explain(flac2496, out(), false)!!.stages.drop(1))
    }

    @Test fun `a downloaded file names no service`() {
        val v = SignalPathExplainer.explain(flac1644, out(), dspActive = false)!!
        assertThat(v.withService(null)).isEqualTo(v)
        assertThat(v.stages.first { it.title == "Source" }.detail).isEqualTo("FLAC · 16-bit · 44.1 kHz")
    }

    @Test fun `no source line means no service to add`() {
        val v = SignalPathExplainer.explain(null, out(), dspActive = false)!!
        assertThat(v.withService("Tidal")).isEqualTo(v)
    }

    private val headphones = OutputDevice(OutputDeviceKind.BLUETOOTH, "WH-1000XM4")

    @Test fun `bluetooth at 48 kHz converts a 44_1 kHz song, and 44_1 kHz is the setting that skips it`() {
        val v = SignalPathExplainer.explain(flac1644, out(rate = 44_100, mixerRate = 48_000, device = headphones, reason = null), false)!!
        assertThat(v.bluetooth).isEqualTo(BluetoothRate(linkHz = 48_000, songHz = 44_100, settableHz = 44_100))
        assertThat(v.bluetooth!!.converted).isTrue()
        // The line goes under the Android stage, which still says what happened.
        val android = v.stages.first { it.title == SignalPathExplainer.ANDROID_TITLE }
        assertThat(android.detail).isEqualTo("Resampled to 48 kHz")
        assertThat(android.ok).isFalse()
        assertThat(v.quality).isEqualTo(SignalQuality.RESAMPLED)
    }

    @Test fun `bluetooth at the song's own rate is not converted`() {
        val v = SignalPathExplainer.explain(flac1644, out(rate = 44_100, mixerRate = 44_100, device = headphones, reason = null), false)!!
        assertThat(v.bluetooth!!.converted).isFalse()
        assertThat(v.stages.first { it.title == SignalPathExplainer.ANDROID_TITLE }.ok).isTrue()
        // Matched or not, Bluetooth re-encodes: the device stage is never clean, the verdict never bit-perfect.
        assertThat(v.stages.last().title).isEqualTo(SignalPathExplainer.BLUETOOTH_TITLE)
        assertThat(v.stages.last().ok).isFalse()
        assertThat(v.quality).isNotEqualTo(SignalQuality.BIT_PERFECT)
    }

    @Test fun `a rate Bluetooth can't be set to offers no setting`() {
        val flac24192 = SourceFormat("FLAC", lossless = true, sampleRate = 192_000, bitsPerSample = 24, channelCount = 2)
        val v = SignalPathExplainer.explain(flac24192, out(rate = 192_000, mixerRate = 48_000, device = headphones, reason = null), false)!!
        assertThat(v.bluetooth).isEqualTo(BluetoothRate(linkHz = 48_000, songHz = 192_000, settableHz = null))
        assertThat(v.bluetooth!!.converted).isTrue()
    }

    @Test fun `every rate the Bluetooth setting offers is offered`() {
        for (rate in listOf(44_100, 48_000, 88_200, 96_000)) {
            val song = SourceFormat("FLAC", lossless = true, sampleRate = rate, bitsPerSample = 24, channelCount = 2)
            val link = if (rate == 48_000) 44_100 else 48_000
            val v = SignalPathExplainer.explain(song, out(rate = rate, mixerRate = link, device = headphones, reason = null), false)!!
            assertThat(v.bluetooth!!.settableHz).isEqualTo(rate)
        }
    }

    @Test fun `a lossy song on bluetooth still gets its rate line`() {
        val opus = SourceFormat("Opus", lossless = false, sampleRate = 48_000, bitsPerSample = null, channelCount = 2)
        val v = SignalPathExplainer.explain(opus, out(rate = 48_000, mixerRate = 44_100, device = headphones, reason = null), false)!!
        assertThat(v.quality).isEqualTo(SignalQuality.LOSSY)
        assertThat(v.bluetooth).isEqualTo(BluetoothRate(linkHz = 44_100, songHz = 48_000, settableHz = 48_000))
    }

    @Test fun `no bluetooth line off bluetooth or without the link's rate`() {
        assertThat(SignalPathExplainer.explain(flac1644, out(rate = 44_100, mixerRate = 48_000), false)!!.bluetooth).isNull()
        val wired = OutputDevice(OutputDeviceKind.WIRED, "Headphones")
        assertThat(SignalPathExplainer.explain(flac1644, out(rate = 44_100, mixerRate = 48_000, device = wired), false)!!.bluetooth).isNull()
        assertThat(SignalPathExplainer.explain(flac1644, out(rate = 44_100, mixerRate = null, device = headphones), false)!!.bluetooth).isNull()
        assertThat(SignalPathExplainer.explain(flac1644, out(rate = 44_100, mixerRate = 48_000, device = null), false)!!.bluetooth).isNull()
    }

    /** Stash's own USB driver at the source's rate. */
    private fun driver(rate: Int = 44_100, format: SampleFormat = SampleFormat.INT24) = out(
        rate = rate, mixer = MixerPath.EXCLUSIVE, mixerRate = rate, track = format, mixerFormat = format,
        mode = HiResOutputMode.EXCLUSIVE, reason = null,
    )

    private fun SignalVerdict.stage(title: String) = stages.first { it.title == title }

    @Test fun `Stash's own driver takes Android's place in the path`() {
        val v = SignalPathExplainer.explain(flac1644, driver(), false, untouched = true)!!
        assertThat(v.stages.map { it.title }).containsExactly("Source", "Stash", "Output", "Stash USB driver", "USB DAC").inOrder()
        assertThat(v.stage("Stash USB driver")).isEqualTo(SignalStage("Stash USB driver", "44.1 kHz / 24-bit, past Android's mixer", true))
        assertThat(v.quality).isEqualTo(SignalQuality.BIT_PERFECT)
    }

    @Test fun `a volume Stash sets is not called bit-perfect`() {
        val v = SignalPathExplainer.explain(flac1644, driver(), false, untouched = false)!!
        assertThat(v.stage("Stash USB driver").detail).endsWith("past Android's mixer · volume set by Stash")
        assertThat(v.quality).isEqualTo(SignalQuality.LOSSLESS)
        assertThat(v.headline).isEqualTo("Lossless, not resampled")
    }

    @Test fun `the EQ on Stash's own driver is said as anywhere else`() {
        val v = SignalPathExplainer.explain(flac1644, driver(), dspActive = true, untouched = true)!!
        assertThat(v.stage("Stash").detail).isEqualTo("EQ / normalization in 32-bit float (no truncation)")
        assertThat(v.quality).isEqualTo(SignalQuality.ENHANCED)
    }

    @Test fun `a 24-bit song on a 16-bit DAC is not bit-perfect on Stash's own driver`() {
        val v = SignalPathExplainer.explain(flac2496, driver(96_000, SampleFormat.INT16), false, untouched = true)!!
        assertThat(v.stage("Stash USB driver").detail).isEqualTo("96 kHz / 16-bit (your DAC's maximum), past Android's mixer")
        assertThat(v.stage("Stash USB driver").ok).isFalse()
        assertThat(v.quality).isEqualTo(SignalQuality.LOSSLESS)
    }

    @Test fun `why Stash's own driver isn't playing is said in place of the phone's reason`() {
        fun detail(miss: com.stash.core.media.output.usb.ExclusiveMiss) = SignalPathExplainer.explain(
            flac1644,
            out(rate = 44_100, mode = HiResOutputMode.EXCLUSIVE, reason = MixerDecision.Reason.RATE_NOT_OFFERED).copy(exclusiveMiss = miss),
            false,
        )!!.stage("Android").detail
        assertThat(detail(com.stash.core.media.output.usb.ExclusiveMiss.RATE_NOT_ON_DAC))
            .isEqualTo("Resampled to 48 kHz (your DAC has no 44.1 kHz)")
        assertThat(detail(com.stash.core.media.output.usb.ExclusiveMiss.NOT_ALLOWED)).contains("tap OK when Android asks")
        assertThat(detail(com.stash.core.media.output.usb.ExclusiveMiss.MICROPHONE_OFF)).contains("while microphone access is off")
        val matched = matched(44_100, SampleFormat.INT24).copy(exclusiveMiss = com.stash.core.media.output.usb.ExclusiveMiss.SPEED)
        assertThat(SignalPathExplainer.explain(flac1644, matched, false)!!.stage("Android").detail)
            .isEqualTo("Matched to 44.1 kHz / 24-bit, not resampled (Stash's USB driver needs 1x speed)")
    }

    @Test fun `the volume boost is said on the Stash line and in the headline`() {
        val here = out(rate = 44_100, mixerRate = 44_100)
        val alone = SignalPathExplainer.explain(flac1644, here, dspActive = false, boosted = true)!!
        assertThat(alone.stage("Stash").detail).isEqualTo("Volume boost in 32-bit float (no truncation)")
        assertThat(alone.stage("Stash").ok).isFalse()
        assertThat(alone.quality).isEqualTo(SignalQuality.ENHANCED)
        assertThat(alone.headline).isEqualTo("Lossless + volume boost")

        val both = SignalPathExplainer.explain(flac1644, here, dspActive = true, boosted = true)!!
        assertThat(both.stage("Stash").detail).isEqualTo("EQ / normalization · Volume boost in 32-bit float (no truncation)")
        assertThat(both.headline).isEqualTo("Lossless + your EQ + volume boost")
    }

    @Test fun `a song's own volume is said too, and never on a bit-perfect DAC`() {
        val here = out(rate = 44_100, mixerRate = 44_100)
        val alone = SignalPathExplainer.explain(flac1644, here, dspActive = false, songVolume = true)!!
        assertThat(alone.stage("Stash").detail).isEqualTo("Volume for this song in 32-bit float (no truncation)")
        assertThat(alone.quality).isEqualTo(SignalQuality.ENHANCED)
        assertThat(alone.headline).isEqualTo("Lossless + song volume")

        val all = SignalPathExplainer.explain(flac1644, here, dspActive = true, tuningHz = 432f, boosted = true, songVolume = true)!!
        assertThat(all.stage("Stash").detail)
            .isEqualTo("Retuned to A = 432 Hz · EQ / normalization · Volume for this song · Volume boost in 32-bit float (no truncation)")
        assertThat(all.headline).isEqualTo("Lossless + retuned + your EQ + song volume + volume boost")

        val dac = here.copy(mixer = MixerPath.BIT_PERFECT)
        assertThat(SignalPathExplainer.explain(flac1644, dac, dspActive = false, songVolume = true)!!.stage("Stash").ok).isTrue()
    }
}
