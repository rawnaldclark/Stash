package com.stash.core.usbaudio

/**
 * One PCM setting a DAC declares: [bits] it reads per sample, on [channels] channels, at [rates] or anywhere in
 * [ranges]. With [ratesUnknown] the DAC has to be taken over and asked (a UAC2 clock).
 */
data class UsbAudioOffer(
    val bits: Int,
    val channels: Int,
    val rates: List<Int>,
    val ranges: List<IntRange> = emptyList(),
    val ratesUnknown: Boolean = false,
) {
    /** Whether it runs at [rate], as far as the descriptors say: true when they don't. */
    fun mayRunAt(rate: Int): Boolean = ratesUnknown || rate in rates || ranges.any { rate in it }

    companion object {
        /** What the DAC with these raw descriptors declares, without taking it over; fails when they make no sense. */
        @Throws(UsbAudioException::class)
        fun of(rawDescriptors: ByteArray): List<UsbAudioOffer> = read(UsbAudioNative.offers(rawDescriptors))

        /** Reads the native array (`offers` in `jni/src/lib.rs`: change both together). */
        internal fun read(numbers: IntArray): List<UsbAudioOffer> = buildList {
            var at = 0
            fun next() = numbers[at++]
            while (at < numbers.size) {
                val bits = next()
                val channels = next()
                val unknown = next() != 0
                val rates = List(next()) { next() }
                val ranges = List(next()) { next()..next() }
                add(UsbAudioOffer(bits, channels, rates, ranges, unknown))
            }
        }
    }
}
