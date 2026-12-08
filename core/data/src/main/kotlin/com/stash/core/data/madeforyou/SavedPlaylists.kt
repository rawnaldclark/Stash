package com.stash.core.data.madeforyou

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** One song of a saved playlist, with the line that says why it is there. */
@Serializable
data class SavedPick(
    val title: String,
    val artist: String,
    val why: String = "",
    val isNew: Boolean = false,
    val trackId: Long? = null,
    val art: String? = null,
)

/**
 * What a playlist saved from "Made for you" was made from, kept so it can be opened and changed again: the note on
 * why, each song's reason, and what was asked for. The playlist itself (its songs, its cover) is an ordinary row in
 * the library; this is only what the library has no column for.
 */
@Serializable
data class SavedPlaylist(
    val playlistId: Long,
    val name: String,
    val note: String = "",
    val ask: String = "",
    val lean: List<String> = emptyList(),
    val count: Int = Brief.DEFAULT_COUNT,
    val balance: String = "blend",
    val picks: List<SavedPick> = emptyList(),
)

/**
 * Saved playlists' extras, one small JSON file each under the app's files. Losing a file loses nothing but the
 * reasons: the playlist still opens as a playlist.
 */
@Singleton
class SavedPlaylists(private val dir: File) {
    @Inject constructor(@ApplicationContext context: Context) : this(File(context.filesDir, "made_for_you"))

    private val json = Json { ignoreUnknownKeys = true }

    suspend fun put(saved: SavedPlaylist) = withContext(Dispatchers.IO) {
        runCatching {
            dir.mkdirs()
            val tmp = File(dir, "${saved.playlistId}.tmp")
            tmp.writeText(json.encodeToString(SavedPlaylist.serializer(), saved))
            if (!tmp.renameTo(file(saved.playlistId))) {
                file(saved.playlistId).delete()
                tmp.renameTo(file(saved.playlistId))
            }
        }
        Unit
    }

    suspend fun get(playlistId: Long): SavedPlaylist? = withContext(Dispatchers.IO) {
        runCatching { json.decodeFromString(SavedPlaylist.serializer(), file(playlistId).readText()) }.getOrNull()
    }

    private fun file(playlistId: Long) = File(dir, "$playlistId.json")
}
