package com.stash.core.model

/**
 * YouTube quality (Settings › Audio & Quality): how big a song's YouTube file is, and its JioSaavn
 * file when a download gets there first. Three steps, because each of the two has three files of a
 * song: every step gives its own file, in every download quality. [bitrateKbps] and
 * [sizeMbPerMinute] are YouTube's Opus files as they are, not a target.
 *
 * Up to 0.9.130 there were five. "Best" and "High" went: with Opus both gave the very file "Max"
 * gives, and "Best" (called 256 kbps) otherwise took YouTube's AAC at about 128. "Normal" and "Low"
 * gave one file whenever downloads weren't on Opus.
 *
 * Stored by name, so read it with [fromName].
 */
enum class QualityTier(
    val label: String,
    val bitrateKbps: Int,
    val sizeMbPerMinute: Float,
) {
    /** YouTube's best: Opus at about 160 kbps, or AAC at 256 for an account that is offered it. */
    MAX(label = "Max", bitrateKbps = 160, sizeMbPerMinute = 1.2f),

    /** Opus at about 70 kbps. */
    NORMAL(label = "Normal", bitrateKbps = 70, sizeMbPerMinute = 0.53f),

    /** Opus at about 50 kbps. */
    LOW(label = "Low", bitrateKbps = 50, sizeMbPerMinute = 0.38f),
    ;

    companion object {
        /**
         * A saved [name] back to its step, also one that a restored backup brings along. The two
         * steps that went ("BEST", "HIGH") are [MAX], whose YouTube file is the nearest to theirs;
         * so is no choice at all, and a name nothing knows.
         */
        fun fromName(name: String?): QualityTier = entries.firstOrNull { it.name == name } ?: MAX
    }
}
