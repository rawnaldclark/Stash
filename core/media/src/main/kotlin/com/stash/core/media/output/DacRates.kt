package com.stash.core.media.output

/**
 * A USB DAC that is plugged in, and the highest sample rate Android lists for it: what a listener
 * would match their downloads to. Android's word, not a promise. A phone whose sound service stops
 * at a lower rate than the DAC lists that one, and it is then what the DAC gets from this phone,
 * unless Stash's own USB driver plays to it.
 */
data class DacRates(val name: String, val maxRateHz: Int) {
    companion object {
        /** Null when Android lists no rates: its way of saying "any", which says nothing. */
        fun of(productName: CharSequence?, sampleRates: IntArray): DacRates? {
            val top = sampleRates.maxOrNull()?.takeIf { it > 0 } ?: return null
            // Android puts its own "USB-Audio - " before the name the DAC gives itself.
            val name = productName?.toString()?.trim()?.removePrefix(ANDROID_PREFIX)?.trim()
            return DacRates(name?.takeIf { it.isNotEmpty() } ?: "USB DAC", top)
        }

        private const val ANDROID_PREFIX = "USB-Audio -"
    }
}
