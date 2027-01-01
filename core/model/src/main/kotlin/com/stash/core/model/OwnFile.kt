package com.stash.core.model

/**
 * True when blocking a song leaves its file where it is: an imported song is the listener's own audio, so in a folder they
 * picked, where they can see it, it stays. Its copy in the app's own storage goes, since nothing could reach it there
 * anymore, and so does a download, wherever it was saved. A [MusicSource.DEVICE] song's file always stays. The block and the
 * question before it both go by this.
 */
fun blockKeepsFile(source: MusicSource, filePath: String?): Boolean =
    source == MusicSource.DEVICE || (source == MusicSource.LOCAL && filePath?.startsWith("content://") == true)

/** [blockKeepsFile] for this song. */
val Track.keepsFileWhenBlocked: Boolean get() = blockKeepsFile(source, filePath)
