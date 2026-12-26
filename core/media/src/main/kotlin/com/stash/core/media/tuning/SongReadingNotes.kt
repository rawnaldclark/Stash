package com.stash.core.media.tuning

import android.content.Context
import com.stash.core.data.db.LibrarySwaps
import java.io.File

/**
 * Tuning readings that have no library row to live on, kept in one small file:
 *
 *  - a song that isn't in the library (a search or radio result played once, a Listen Together host's edit):
 *    the tracks table has no row for it, and adding one (or a table) would be a schema change;
 *  - a reading that isn't good enough for a row: the twenty seconds read ahead of a stream. A row's reading
 *    says "measured" to the backfill pass and to Now Playing, and that piece isn't one.
 *
 * One line per song, tab-separated: key, cents, confidence, settled (1/0), when. The newest [max] are kept.
 * Read once, then held in memory; each change writes the whole file to a sibling and renames it over. Losing the
 * file loses nothing that isn't measured again as the songs play. Callers come from a background dispatcher.
 *
 * @param former the files of the libraries before this one ([of]); they go when this one is read.
 */
class SongReadingNotes(
    private val file: File,
    private val max: Int = 4_000,
    private val former: List<File> = emptyList(),
    private val nowMs: () -> Long = System::currentTimeMillis,
) {

    /** @param settled as [SongReading.Known.settled]: a minute of the song as it played, not a piece read ahead. */
    data class Note(val cents: Float, val confidence: Float, val settled: Boolean, val atMs: Long)

    private val lock = Any()
    private var notes: LinkedHashMap<String, Note>? = null

    fun get(key: String): Note? = synchronized(lock) { loaded()[key] }

    /** Keeps [note] for [key]. A settled reading is never replaced by one that isn't. */
    fun put(key: String, cents: Float, confidence: Float, settled: Boolean) = synchronized(lock) {
        val all = loaded()
        if (!settled && all[key]?.settled == true) return@synchronized
        all.remove(key)
        all[key] = Note(cents, confidence, settled, nowMs())
        while (all.size > max) all.remove(all.keys.first())
        save(all)
    }

    private fun loaded(): LinkedHashMap<String, Note> {
        notes?.let { return it }
        former.forEach { it.delete() }
        val all = LinkedHashMap<String, Note>()
        try {
            if (file.exists()) file.forEachLine { line ->
                val f = line.split('\t')
                if (f.size != 5) return@forEachLine
                val cents = f[1].toFloatOrNull() ?: return@forEachLine
                val confidence = f[2].toFloatOrNull() ?: return@forEachLine
                if (!cents.isFinite() || !confidence.isFinite()) return@forEachLine
                all[f[0]] = Note(cents, confidence, f[3] == "1", f[4].toLongOrNull() ?: 0L)
            }
        } catch (e: java.io.IOException) {
            all.clear() // an unreadable file is an empty one
        }
        notes = all
        return all
    }

    private fun save(all: Map<String, Note>) {
        try {
            file.parentFile?.mkdirs()
            val next = File(file.path + ".new")
            next.bufferedWriter().use { out ->
                for ((key, n) in all) {
                    if ('\t' in key || '\n' in key) continue
                    out.write("$key\t${n.cents}\t${n.confidence}\t${if (n.settled) 1 else 0}\t${n.atMs}\n")
                }
            }
            if (!next.renameTo(file)) {
                file.delete()
                next.renameTo(file)
            }
        } catch (e: java.io.IOException) {
            // Kept in memory for this run; measured again another time.
        }
    }

    companion object {
        private const val NAME = "tuning-readings"

        /**
         * The app's notes. A library song's key is its row id, which a restore gives to another song, and that one would play
         * out of tune by the old one's reading. So each library has a file of its own ([LibrarySwaps.nameFor]).
         */
        fun of(context: Context): SongReadingNotes {
            fun file(name: String) = File(context.noBackupFilesDir, "$name.tsv")
            return SongReadingNotes(file(LibrarySwaps.nameFor(context, NAME)), former = LibrarySwaps.formerNames(context, NAME).map(::file))
        }
    }
}
