package com.stash.core.data.library.duplicates

import android.util.Log
import com.stash.core.data.db.StashDatabase
import com.stash.core.data.db.dao.fileUsedByAnotherTrack
import com.stash.core.data.db.entity.DuplicateDismissalEntity
import com.stash.core.data.db.entity.TrackEntity
import com.stash.core.data.db.entity.TrackMergeLogEntity
import com.stash.core.data.files.LocalFileOps
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException

/**
 * Library Health → Possible duplicates (plan 2026-11-01 §2 (c) step 5; owner decisions D2.2, D2.3,
 * D18): the pairs the automatic cleanup leaves to the user, each with a Merge and a "Not a
 * duplicate".
 *
 * A pair is two mergeable rows ([DuplicateRules.mayMergePair]: never a flagged wrong match, never
 * explicit against clean, never a local, cloud or SoundCloud song) with the same canonical words,
 * and one of [DuplicateKind]:
 *  - [DuplicateKind.TWO_UPLOADS]: one song by every rule, but both rows have ids, so they are two uploads or
 *    two listings (another video of a song downloaded from Spotify, an album Spotify lists twice).
 *    Two uploads can be two recordings that share a title, so these are offered, never merged by
 *    themselves (D2.2).
 *  - [DuplicateKind.TWO_FILES]: one song, and both rows hold a file. Merging removes one file, which needs
 *    the one confirmation (D18).
 *  - [DuplicateKind.VERSION_WORDS]: the same title and artist, lengths within 10 s, but different version
 *    words ("Song" and "Song (Live)"). Only the user can tell.
 *  - [DuplicateKind.SAME_SONG]: one song with nothing in the way: what the cleanup merges by itself, offered
 *    here only when it was skipped (a download was running) or before it ran.
 *
 * Each row appears at most once as the other half of a pair, next to the best row it pairs with
 * ([DuplicateRules.keeperOrder]: downloaded, then lossless, then more played), which is the
 * suggested keeper. A pair the user dismissed never comes back ([dismiss]).
 *
 * Everything here runs on the caller's dispatcher; call it off the main thread.
 */
@Singleton
class PossibleDuplicates @Inject constructor(
    private val database: StashDatabase,
    private val merger: TrackMerger,
    private val localFileOps: LocalFileOps,
) {

    /** What a Merge did. */
    sealed interface MergeResult {
        /** Merged; [removedFile] when the extra file was deleted from the phone. */
        data class Merged(val keptId: Long, val removedId: Long, val removedFile: Boolean) : MergeResult

        /**
         * Nothing changed, for [reason] ([DuplicateRules.refusal]). [MergeRefusal.KEPT_FILE_MISSING]:
         * the row to keep says it has a file, but that file isn't on the phone while the other row's
         * is; keeping it would leave the song with no audio, so keep the other.
         */
        data class Refused(val reason: MergeRefusal) : MergeResult

        /**
         * Nothing changed: the merge would now delete a file the user wasn't asked about (a
         * download finished after the list was read). Ask "Remove the extra copy?", then merge
         * again with `confirmed`.
         */
        data object NeedsConfirmation : MergeResult
    }

    /**
     * Every pair to offer now, in library order (artist, then title), each with the merge rule's
     * answer for both ways round ([DuplicatePair.refusal]), so the screen shows why a pair can't be
     * merged instead of offering it. Reads the rows that share canonical words once (index-backed,
     * chunked), then the backup links and running downloads of the paired rows in one go; pairing is
     * per key, so it stays cheap on a large library. Files are looked at only for pairs where both
     * rows hold one (whether the kept file is still on the phone).
     */
    suspend fun find(): List<DuplicatePair> {
        val dao = database.duplicateDao()
        val keys = dao.sharedCanonicalKeys()
        if (keys.isEmpty()) return emptyList()
        val dismissed = dao.allDismissals().mapTo(HashSet()) { it.trackA to it.trackB }
        val pairs = dao.rowsWithCanonicalKeys(keys)
            .filter(DuplicateRules::mayMerge)
            .groupBy { it.canonicalTitle to it.canonicalArtist }
            .values
            .flatMap { pairsIn(it, dismissed) }
        if (pairs.isEmpty()) return pairs
        val ids = pairs.flatMap { listOf(it.keeper.id, it.other.id) }
        val linked = dao.linkedAmong(ids).toHashSet()
        val downloading = dao.downloadingAmong(ids).toHashSet()
        fun facts(keeper: TrackEntity, loser: TrackEntity) = MergeFacts(
            keeperLinked = keeper.id in linked,
            loserLinked = loser.id in linked,
            loserDownloading = loser.id in downloading,
            keptFileMissing = keptFileMissing(keeper, loser),
        )
        return pairs
            .map { p ->
                p.copy(
                    refusal = DuplicateRules.refusal(p.keeper, p.other, facts(p.keeper, p.other)),
                    refusalKeepingOther = DuplicateRules.refusal(p.other, p.keeper, facts(p.other, p.keeper)),
                )
            }
            .sortedWith(compareBy({ it.keeper.artist.lowercase() }, { it.keeper.title.lowercase() }, { it.other.id }))
    }

    /**
     * Whether keeping [keeper] would leave the song with no audio: both rows hold a file, and
     * [keeper]'s isn't on the phone while [other]'s (a different file) is.
     */
    private fun keptFileMissing(keeper: TrackEntity, other: TrackEntity): Boolean {
        val otherFile = other.filePath?.takeIf { DuplicateRules.holdsFile(other) && it.isNotBlank() } ?: return false
        if (!DuplicateRules.holdsFile(keeper)) return false
        return otherOnPhone(keeper, otherFile) && !localFileOps.exists(keeper.filePath)
    }

    /** Whether [otherFile], the other row's file, is on the phone and isn't [keeper]'s own file. */
    private fun otherOnPhone(keeper: TrackEntity, otherFile: String): Boolean =
        !localFileOps.isSameFile(otherFile, keeper.filePath) && localFileOps.exists(otherFile)

    /** "Not a duplicate": [a] and [b] are never offered as a pair again. */
    suspend fun dismiss(a: Long, b: Long, now: Long = System.currentTimeMillis()) {
        if (a == b) return
        database.duplicateDao().dismiss(listOf(DuplicateDismissalEntity.of(a, b, now)))
    }

    /**
     * Merges [otherId] into [keeperId] ([TrackMerger]) and, when both hold a different file and the
     * user said yes to "Remove the extra copy?" ([confirmed]), deletes the merged-away row's file.
     *
     * The rows are read again here, not trusted from the list on screen, and the merge rule
     * ([DuplicateRules.refusal]) is asked first, so a pair that can't be merged is refused with its
     * reason before any question: a row to keep whose file isn't really on the phone (a stale
     * "downloaded" mark) gives [MergeRefusal.KEPT_FILE_MISSING] instead of a merge that leaves the
     * song without audio. A download that finished since the list was read gives
     * [MergeResult.NeedsConfirmation] instead of a silent delete. The file goes only after the rows
     * are merged, only while the kept row's own file is on the phone, and only if no other row still
     * plays from it: a failure leaves at worst a leftover file, never a row without audio.
     */
    suspend fun merge(
        keeperId: Long,
        otherId: Long,
        confirmed: Boolean,
        now: Long = System.currentTimeMillis(),
    ): MergeResult {
        val trackDao = database.trackDao()
        if (keeperId == otherId) return MergeResult.Refused(MergeRefusal.SAME_ROW)
        val keeper = trackDao.getById(keeperId) ?: return MergeResult.Refused(MergeRefusal.MISSING_ROW)
        val other = trackDao.getById(otherId) ?: return MergeResult.Refused(MergeRefusal.MISSING_ROW)
        merger.refusal(keeper, other, keptFileMissing = keptFileMissing(keeper, other))?.let { return MergeResult.Refused(it) }
        val otherFile = other.filePath?.takeIf { DuplicateRules.holdsFile(other) && it.isNotBlank() }
        if (otherFile != null && DuplicateRules.holdsFile(keeper) && otherOnPhone(keeper, otherFile) && !confirmed) {
            return MergeResult.NeedsConfirmation
        }
        val merged = when (val outcome = merger.merge(keeperId, otherId, TrackMergeLogEntity.REASON_USER_MERGE, now)) {
            is TrackMerger.Refused -> return MergeResult.Refused(outcome.reason)
            is TrackMerger.Merged -> outcome
        }
        val path = merged.removed.filePath?.takeIf { DuplicateRules.holdsFile(merged.removed) && it.isNotBlank() }
        val removedFile = confirmed && path != null &&
            !localFileOps.isSameFile(path, merged.kept.filePath) &&
            localFileOps.exists(merged.kept.filePath) &&
            !trackDao.fileUsedByAnotherTrack(path, merged.removed.id) &&
            deleteQuietly(path)
        return MergeResult.Merged(keptId = merged.kept.id, removedId = merged.removed.id, removedFile = removedFile)
    }

    private fun deleteQuietly(path: String): Boolean = try {
        localFileOps.delete(path)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.w(TAG, "couldn't delete the extra copy; it stays on the phone", e)
        false
    }

    companion object {
        private const val TAG = "PossibleDuplicates"

        /** The pairs within one canonical key's rows (see [PossibleDuplicates]). */
        internal fun pairsIn(rows: List<TrackEntity>, dismissed: Set<Pair<Long, Long>>): List<DuplicatePair> {
            if (rows.size < 2) return emptyList()
            val ranked = rows.sortedWith(DuplicateRules.keeperOrder)
            val pairs = ArrayList<DuplicatePair>()
            for (i in 1 until ranked.size) {
                val other = ranked[i]
                for (j in 0 until i) {
                    val keeper = ranked[j]
                    if ((minOf(keeper.id, other.id) to maxOf(keeper.id, other.id)) in dismissed) continue
                    val kind = kindOf(keeper, other) ?: continue
                    pairs += DuplicatePair(keeper, other, kind)
                    break
                }
            }
            return pairs
        }

        /** Why [a] and [b] are offered, or null when they aren't a possible duplicate. */
        internal fun kindOf(a: TrackEntity, b: TrackEntity): DuplicateKind? = when {
            DuplicateRules.sameSong(a, b) -> when {
                DuplicateRules.holdsFile(a) && DuplicateRules.holdsFile(b) -> DuplicateKind.TWO_FILES
                DuplicateRules.isIdentified(a) && DuplicateRules.isIdentified(b) -> DuplicateKind.TWO_UPLOADS
                else -> DuplicateKind.SAME_SONG
            }
            DuplicateRules.mightBeSameSong(a, b) -> DuplicateKind.VERSION_WORDS
            else -> null
        }
    }
}

/** Why a pair is offered in Possible duplicates (see [PossibleDuplicates]). */
enum class DuplicateKind { SAME_SONG, TWO_UPLOADS, TWO_FILES, VERSION_WORDS }

/**
 * One offered pair: [keeper] is the suggested row to keep, [other] the one that would go. [refusal]
 * is why merging [other] into [keeper] can't happen, by what [PossibleDuplicates.find] read, and
 * [refusalKeepingOther] the same the other way round; null when it can.
 */
data class DuplicatePair(
    val keeper: TrackEntity,
    val other: TrackEntity,
    val kind: DuplicateKind,
    val refusal: MergeRefusal? = null,
    val refusalKeepingOther: MergeRefusal? = null,
) {
    /** Why keeping row [keepId] and merging the other into it can't happen, as read with the list; null when it can. */
    fun refusal(keepId: Long): MergeRefusal? = if (keepId == other.id) refusalKeepingOther else refusal

    /** Both rows hold a different file: a merge removes one, after the one confirmation. */
    val removesAFile: Boolean
        get() = DuplicateRules.holdsFile(keeper) && DuplicateRules.holdsFile(other) && keeper.filePath != other.filePath

    /** Whether the user may keep [row]: when only one of the two holds a file, that one must stay. */
    fun mayKeep(row: TrackEntity): Boolean =
        DuplicateRules.holdsFile(row) || !(DuplicateRules.holdsFile(keeper) || DuplicateRules.holdsFile(other))
}
