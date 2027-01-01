package com.stash.core.common

/**
 * Whether two titles name one album, whatever version of it either names: "Viva La Vida (Live)" and "Viva La Vida",
 * "÷ (Deluxe)" and "÷". Compared by [TrackCanonical.version]'s base; titles of signs alone ("÷", "=", "+") have no word
 * in it, so those are compared as they are written, and never count as one another.
 */
fun sameReleaseName(a: String, b: String): Boolean {
    val first = TrackCanonical.version(a).base
    val second = TrackCanonical.version(b).base
    return if (first.isEmpty() && second.isEmpty()) TrackCanonical.title(a) == TrackCanonical.title(b) else first == second
}

/** [sameReleaseName], and the same version of it: an instrumental or a live album isn't the album ([VersionWords]). */
fun sameRelease(a: String, b: String): Boolean =
    sameReleaseName(a, b) && TrackCanonical.version(a).words == TrackCanonical.version(b).words
