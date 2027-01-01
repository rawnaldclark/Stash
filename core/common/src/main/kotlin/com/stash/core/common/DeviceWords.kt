package com.stash.core.common

/** What a message written in code calls the device Stash runs on. The app says which it is as it starts ([onTv]). */
object DeviceWords {
    @Volatile var onTv: () -> Boolean = { false }
}

/** This message as it's shown here: a TV reads "this TV" for "this phone". The resources' texts have values-television for it. */
fun String.onThisDevice(): String =
    if (!DeviceWords.onTv()) this else replace(PHONE) { it.groupValues[1] + "TV" }

private val PHONE = Regex("""\b([Tt]his |[Yy]our |(?=Phone speaker))[Pp]hone\b""")
