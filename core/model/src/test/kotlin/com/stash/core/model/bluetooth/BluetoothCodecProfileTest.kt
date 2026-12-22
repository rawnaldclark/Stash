package com.stash.core.model.bluetooth

import com.google.common.truth.Truth.assertThat
import kotlinx.serialization.json.Json
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import org.junit.Test

/** [BluetoothCodecProfile] and its names: the pure data the Bluetooth codec restore stands on. */
class BluetoothCodecProfileTest {

    private val ldac990 = BluetoothCodecProfile(
        codecType = BluetoothCodecTypes.LDAC,
        sampleRate = BluetoothSampleRates.SR_96000,
        bitsPerSample = BluetoothBitsPerSample.B24,
        channelMode = null,
        codecSpecific1 = LdacQuality.Kbps_990,
    )

    @Test
    fun `vendor id names LHDC V3 and takes precedence over the phone local index`() {
        val lhdc = BluetoothCodecProfile(codecType = 13, platformCodecId = 0x4C33_053A_FFL)
        assertThat(lhdc.codecName()).isEqualTo("LHDC V3")
        assertThat(lhdc.sameCodecAs(lhdc.copy(codecType = 6))).isTrue()
        assertThat(lhdc.sameCodecAs(lhdc.copy(platformCodecId = 0x4C35_053A_FFL))).isFalse()
        assertThat(lhdc.sameCodecAs(BluetoothCodecProfile(codecType = 13))).isTrue()
        assertThat(BluetoothCodecProfile(codecType = 13, platformCodecName = "LHDC V3").codecName()).isEqualTo("LHDC V3")
    }

    // ---- names ----

    @Test
    fun `every known codec has its name and a vendor number stays a number`() {
        assertThat(BluetoothCodecNames.codec(BluetoothCodecTypes.SBC)).isEqualTo("SBC")
        assertThat(BluetoothCodecNames.codec(BluetoothCodecTypes.AAC)).isEqualTo("AAC")
        assertThat(BluetoothCodecNames.codec(BluetoothCodecTypes.APTX)).isEqualTo("aptX")
        assertThat(BluetoothCodecNames.codec(BluetoothCodecTypes.APTX_HD)).isEqualTo("aptX HD")
        assertThat(BluetoothCodecNames.codec(BluetoothCodecTypes.LDAC)).isEqualTo("LDAC")
        assertThat(BluetoothCodecNames.codec(BluetoothCodecTypes.LC3)).isEqualTo("LC3")
        assertThat(BluetoothCodecNames.codec(BluetoothCodecTypes.OPUS)).isEqualTo("Opus")
        assertThat(BluetoothCodecNames.codec(7)).isEqualTo("Codec #7")
    }

    @Test
    fun `flags become names and unknown flags become nothing`() {
        assertThat(BluetoothCodecNames.sampleRate(BluetoothSampleRates.SR_44100)).isEqualTo("44.1 kHz")
        assertThat(BluetoothCodecNames.sampleRate(BluetoothSampleRates.SR_88200)).isEqualTo("88.2 kHz")
        assertThat(BluetoothCodecNames.sampleRate(BluetoothSampleRates.SR_176400)).isEqualTo("176.4 kHz")
        assertThat(BluetoothCodecNames.sampleRate(BluetoothSampleRates.SR_16000)).isEqualTo("16 kHz")
        assertThat(BluetoothCodecNames.sampleRate(3)).isNull()
        assertThat(BluetoothCodecNames.bitsPerSample(BluetoothBitsPerSample.B16)).isEqualTo("16-bit")
        assertThat(BluetoothCodecNames.bitsPerSample(BluetoothBitsPerSample.B32)).isEqualTo("32-bit")
        assertThat(BluetoothCodecNames.bitsPerSample(8)).isNull()
        assertThat(BluetoothCodecNames.channelMode(BluetoothChannelModes.MONO)).isEqualTo("Mono")
        assertThat(BluetoothCodecNames.channelMode(BluetoothChannelModes.STEREO)).isEqualTo("Stereo")
        assertThat(BluetoothCodecNames.channelMode(BluetoothChannelModes.DUAL_CHANNEL)).isEqualTo("Dual channel")
        assertThat(BluetoothCodecNames.channelMode(8)).isNull()
    }

    @Test
    fun `LDAC's quality names its four settings and calls both adaptive numbers adaptive`() {
        assertThat(BluetoothCodecNames.ldacQuality(LdacQuality.Kbps_990)).isEqualTo("990 kbps")
        assertThat(BluetoothCodecNames.ldacQuality(LdacQuality.Kbps_660)).isEqualTo("660 kbps")
        assertThat(BluetoothCodecNames.ldacQuality(LdacQuality.Kbps_330)).isEqualTo("330 kbps")
        assertThat(BluetoothCodecNames.ldacQuality(LdacQuality.ADAPTIVE)).isEqualTo("Adaptive")
        assertThat(BluetoothCodecNames.ldacQuality(0L)).isEqualTo("Adaptive")
        assertThat(BluetoothCodecNames.ldacQuality(2000L)).isNull()
    }

    // ---- describe ----

    @Test
    fun `describe joins the codec and every setting that is set`() {
        assertThat(ldac990.describe()).isEqualTo("LDAC · 96 kHz · 24-bit · 990 kbps")
        assertThat(
            BluetoothCodecProfile(BluetoothCodecTypes.AAC, BluetoothSampleRates.SR_44100, BluetoothBitsPerSample.B16)
                .describe(),
        ).isEqualTo("AAC · 44.1 kHz · 16-bit")
        assertThat(BluetoothCodecProfile(BluetoothCodecTypes.APTX_HD).describe()).isEqualTo("aptX HD")
    }

    @Test
    fun `describe leaves out fields that are null or zero`() {
        assertThat(BluetoothCodecProfile(BluetoothCodecTypes.LDAC).describe()).isEqualTo("LDAC")
        assertThat(
            BluetoothCodecProfile(BluetoothCodecTypes.LDAC, sampleRate = 0, bitsPerSample = 0).describe(),
        ).isEqualTo("LDAC")
        // Another codec's codecSpecific1 is not LDAC's quality: it is not shown as one.
        assertThat(
            BluetoothCodecProfile(BluetoothCodecTypes.APTX, codecSpecific1 = LdacQuality.Kbps_990).describe(),
        ).isEqualTo("aptX")
    }

    @Test
    fun `describe shows a set channel mode`() {
        assertThat(ldac990.copy(channelMode = BluetoothChannelModes.STEREO).describe())
            .isEqualTo("LDAC · 96 kHz · 24-bit · Stereo · 990 kbps")
    }

    @Test
    fun `describe says Adaptive for an adaptive LDAC`() {
        assertThat(ldac990.copy(codecSpecific1 = LdacQuality.ADAPTIVE).describe())
            .isEqualTo("LDAC · 96 kHz · 24-bit · Adaptive")
    }

    // ---- matches ----

    @Test
    fun `matches needs the same codec`() {
        val aac = BluetoothCodecProfile(BluetoothCodecTypes.AAC)
        assertThat(ldac990.matches(ldac990)).isTrue()
        assertThat(ldac990.matches(aac)).isFalse()
        assertThat(aac.matches(ldac990)).isFalse()
    }

    @Test
    fun `a pinned field must be the same and a null field matches anything`() {
        val automatic = BluetoothCodecProfile(BluetoothCodecTypes.LDAC, codecSpecific1 = LdacQuality.Kbps_990)
        assertThat(automatic.matches(ldac990)).isTrue()
        assertThat(automatic.matches(ldac990.copy(sampleRate = BluetoothSampleRates.SR_44100))).isTrue()
        assertThat(ldac990.matches(ldac990.copy(sampleRate = BluetoothSampleRates.SR_44100))).isFalse()
        assertThat(ldac990.matches(ldac990.copy(bitsPerSample = BluetoothBitsPerSample.B16))).isFalse()
        assertThat(ldac990.matches(ldac990.copy(channelMode = BluetoothChannelModes.MONO))).isTrue()
        assertThat(
            ldac990.copy(channelMode = BluetoothChannelModes.STEREO).matches(ldac990.copy(channelMode = BluetoothChannelModes.MONO)),
        ).isFalse()
    }

    @Test
    fun `adaptive LDAC only matches adaptive, including the legacy zero value`() {
        val adaptive = BluetoothCodecProfile(BluetoothCodecTypes.LDAC, codecSpecific1 = LdacQuality.ADAPTIVE)
        val unset = BluetoothCodecProfile(BluetoothCodecTypes.LDAC, codecSpecific1 = 0L)
        val kbps660 = ldac990.copy(codecSpecific1 = LdacQuality.Kbps_660)
        assertThat(adaptive.matches(ldac990)).isFalse()
        assertThat(adaptive.matches(kbps660)).isFalse()
        assertThat(unset.matches(kbps660)).isFalse()
        assertThat(unset.matches(adaptive)).isTrue()
        assertThat(adaptive.matches(unset)).isTrue()
        assertThat(ldac990.matches(kbps660)).isFalse()
        assertThat(ldac990.matches(ldac990.copy(codecSpecific1 = LdacQuality.ADAPTIVE))).isFalse()
    }

    @Test
    fun `the codec-specific fields of other codecs are not compared`() {
        val aptx = BluetoothCodecProfile(BluetoothCodecTypes.APTX, codecSpecific1 = 5L, codecSpecific2 = 7L)
        assertThat(aptx.matches(aptx.copy(codecSpecific1 = 6L, codecSpecific2 = 8L, codecSpecific3 = 9L))).isTrue()
    }

    // ---- persistence ----

    @Test
    fun `the per-device map round-trips through JSON and tolerates a field it does not know`() {
        val json = Json { ignoreUnknownKeys = true }
        val serializer = MapSerializer(String.serializer(), BluetoothCodecProfile.serializer())
        val devices = mapOf("AA:BB:CC:DD:EE:FF" to ldac990, "11:22:33:44:55:66" to BluetoothCodecProfile(9, codecSpecific4 = 4L))

        val encoded = json.encodeToString(serializer, devices)
        assertThat(json.decodeFromString(serializer, encoded)).isEqualTo(devices)

        val fromANewerVersion = """{"AA:BB:CC:DD:EE:FF":{"codecType":4,"sampleRate":8,"bitsPerSample":2,"channelMode":null,"codecSpecific1":1000,"codecSpecific2":0,"codecSpecific3":0,"codecSpecific4":0,"aFieldAddedLater":true}}"""
        assertThat(json.decodeFromString(serializer, fromANewerVersion)).containsExactly("AA:BB:CC:DD:EE:FF", ldac990)
    }
}
