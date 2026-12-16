package com.stash.core.data.library.duplicates

/**
 * Why one row can't be merged into another right now: the answer of [DuplicateRules.refusal], the one
 * rule that finding pairs ([PossibleDuplicates.find]), merging them ([TrackMerger],
 * [PossibleDuplicates.merge]) and the automatic cleanup ([DuplicateCleanup]) share, so a pair is never
 * offered as mergeable and then refused without a reason. A refusal changes nothing.
 */
enum class MergeRefusal {
    /** The same row twice. */
    SAME_ROW,

    /** A row is gone: merged or deleted since it was read. */
    MISSING_ROW,

    /** A row is flagged as a wrong match: its file plays another song. */
    FLAGGED,

    /** A row is a local file: its own origin, never merged into anything. */
    LOCAL_FILE,

    /** A row is a real cloud song (source CLOUD): it plays a file in the user's cloud storage. */
    CLOUD_SONG,

    /** A row is a SoundCloud upload. */
    SOUNDCLOUD,

    /** One row is explicit and the other clean: two songs. */
    EXPLICIT_VS_CLEAN,

    /** The row that would go holds the song's only file. */
    ONLY_FILE,

    /** The kept row's file isn't on the phone while the other row's is: the song would be left with no audio. */
    KEPT_FILE_MISSING,

    /**
     * Both rows are downloads backed up to Google Drive, each linked to its own Drive file. A row has
     * one link, so one of the two copies would lose its link, and the next Drive scan would bring that
     * copy back as a new song.
     */
    BOTH_BACKED_UP,

    /** A download is running for the row that would go: its file would land on a deleted row. */
    DOWNLOAD_RUNNING,
}

/**
 * What [DuplicateRules.refusal] needs beyond the two rows: read from the database by the caller, and,
 * for [keptFileMissing], from the phone's storage (only Possible duplicates looks at files).
 */
data class MergeFacts(
    /**
     * The row to keep has a `cloud_items` row. On a row that isn't a cloud song (those are refused by
     * their source) it is the link "Save to Google Drive" / "Back up my downloads" writes.
     */
    val keeperLinked: Boolean = false,
    /** The same for the row that would go. */
    val loserLinked: Boolean = false,
    /** A download is running for the row that would go. */
    val loserDownloading: Boolean = false,
    /** Both rows hold a file, and the kept row's isn't on the phone while the other row's is. */
    val keptFileMissing: Boolean = false,
)
