package com.stash.data.download.shrink

import android.content.Context
import android.util.AtomicFile
import android.util.Log
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

/** Shrinking the library, from the tap on the button until the listener has seen how it went. */
@Serializable
data class ShrinkRun(
    val level: ShrinkLevel,
    /** The songs, in the order they are taken: the one that gives most back first. */
    val songs: List<Long>,
    /** How many of [songs] have had their turn. */
    val done: Int = 0,
    /** Of those, the ones that stayed as they were: in the player, or something was wrong with their file. */
    val left: Set<Long> = emptySet(),
    /** Of [left], the ones that were only in use, which get a second turn at the end. */
    val inUse: Set<Long> = emptySet(),
    val freedBytes: Long = 0,
    /** All the music in the library when it started. */
    val libraryBytes: Long = 0,
    val phase: Phase = Phase.RUNNING,
    val noRoom: Boolean = false,
) {
    enum class Phase { RUNNING, PAUSED, DONE }

    val shrunk: Int get() = done - left.size

    /** Song [id], the next in line, had its turn. */
    internal fun after(id: Long, outcome: SongShrinker.Outcome): ShrinkRun = when (outcome) {
        is SongShrinker.Outcome.Shrunk -> copy(done = done + 1, freedBytes = freedBytes + outcome.freedBytes)
        SongShrinker.Outcome.Kept, is SongShrinker.Outcome.Failed -> copy(done = done + 1, left = left + id)
        SongShrinker.Outcome.InUse -> copy(done = done + 1, left = left + id, inUse = inUse + id)
        SongShrinker.Outcome.NoRoom -> copy(phase = Phase.DONE, noRoom = true)
    }

    /** Song [id], which was in use, had its second turn. */
    internal fun afterAll(id: Long, outcome: SongShrinker.Outcome): ShrinkRun =
        if (outcome is SongShrinker.Outcome.Shrunk) {
            copy(left = left - id, inUse = inUse - id, freedBytes = freedBytes + outcome.freedBytes)
        } else {
            copy(inUse = inUse - id, noRoom = noRoom || outcome == SongShrinker.Outcome.NoRoom)
        }
}

/** Keeps the run over a restart of the app or the phone. Of this phone's library alone, so in no backup. */
@Singleton
class ShrinkRunStore internal constructor(private val file: File) {
    @Inject constructor(@ApplicationContext context: Context) : this(File(context.noBackupFilesDir, "shrink_run.json"))

    private val json = Json { ignoreUnknownKeys = true }

    suspend fun load(): ShrinkRun? = withContext(Dispatchers.IO) {
        if (!file.exists()) return@withContext null
        runCatching { json.decodeFromString<ShrinkRun>(AtomicFile(file).readFully().decodeToString()) }
            .onFailure { Log.w("ShrinkRunStore", "the last run couldn't be read", it) }
            .getOrNull()
    }

    suspend fun save(run: ShrinkRun?): Unit = withContext(Dispatchers.IO) {
        val atomic = AtomicFile(file)
        if (run == null) {
            atomic.delete()
            return@withContext
        }
        runCatching {
            val out = atomic.startWrite()
            try {
                out.write(json.encodeToString(ShrinkRun.serializer(), run).encodeToByteArray())
                atomic.finishWrite(out)
            } catch (e: Exception) {
                atomic.failWrite(out)
                throw e
            }
        }.onFailure { Log.w("ShrinkRunStore", "the run couldn't be saved", it) }
    }
}
