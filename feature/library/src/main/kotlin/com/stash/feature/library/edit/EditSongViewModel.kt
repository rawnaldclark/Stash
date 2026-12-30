package com.stash.feature.library.edit

import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.stash.core.media.PlayerRepository
import com.stash.core.model.Track
import com.stash.data.download.files.CoverChoice
import com.stash.data.download.files.CoverFinder
import com.stash.data.download.files.EditResult
import com.stash.data.download.files.NewCover
import com.stash.data.download.files.SongEditor
import com.stash.data.download.files.SongFileWriter
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import javax.inject.Inject

/** What "Find other covers" came to. */
sealed interface OtherCovers {
    data object NotAsked : OtherCovers
    data object Looking : OtherCovers

    /** None for this song. */
    data object None : OtherCovers

    /** No answer: no connection, most likely. */
    data object Failed : OtherCovers
    data class Found(val covers: List<CoverChoice>) : OtherCovers
}

/** What goes wrong while the sheet is open, said in it. */
enum class EditProblem { PHOTO, COVER, SAVE }

/** What the app says once the sheet has closed. */
enum class EditSaid { SAVED, IN_FILE, FILE_LATER, FILE_FAILED, NOT_SAVED, NOT_IN_LIBRARY, ORIGINAL_BACK, ORIGINAL_FILE_LATER, ORIGINAL_FILE_FAILED }

/** Edit details as it stands. */
data class EditForm(
    val song: SongEditor.Details,
    val title: String = song.track.title,
    val artist: String = song.track.artist,
    val album: String = song.track.album,
    val cover: NewCover = NewCover.Same,
    val changeFile: Boolean = true,
    val others: OtherCovers = OtherCovers.NotAsked,
    val problem: EditProblem? = null,
    val saving: Boolean = false,
    /** The sheet was put away with [changed] things on it, or while it saves: see [EditSongViewModel.leave]. */
    val away: Boolean = false,
) {
    /** Something on the sheet differs from the song, so closing it would lose that. */
    val changed: Boolean
        get() = cover != NewCover.Same || title.differs(song.track.title) || artist.differs(song.track.artist) || album.differs(song.track.album)

    val canSave: Boolean
        get() = !saving && title.isNotBlank() && artist.isNotBlank() && changed

    /** The picture on the sheet, for Coil. */
    val picture: Any?
        get() = when (cover) {
            NewCover.Same -> song.track.albumArtPath ?: song.track.albumArtUrl
            is NewCover.Photo -> cover.file
            is NewCover.Found -> cover.url
        }

    /** Spaces around it don't count: neither typed ones nor the ones a song's own title came with. */
    private fun String.differs(from: String) = this != from && trim() != from
}

/** Edit details, one for the app: [open] from any song's menu ([com.stash.core.ui.components.LocalEditSong]). */
@HiltViewModel
class EditSongViewModel @Inject constructor(
    private val editor: SongEditor,
    private val finder: CoverFinder,
    private val player: PlayerRepository,
) : ViewModel() {
    private val _form = MutableStateFlow<EditForm?>(null)

    /** The open sheet, or null. */
    val form: StateFlow<EditForm?> = _form

    private val _said = Channel<EditSaid>(Channel.BUFFERED)
    val said: Flow<EditSaid> = _said.receiveAsFlow()

    private var looking: Job? = null

    fun open(track: Track) {
        viewModelScope.launch {
            val song = editor.details(track)
            if (song == null) return@launch _said.send(EditSaid.NOT_IN_LIBRARY)
            looking?.cancel() // For the song before, whose sheet may still be saving out of sight.
            _form.value = EditForm(song)
        }
    }

    /**
     * The sheet was dragged down, or left with Back or a tap beside it. What was typed isn't lost by that: with a change on it the
     * sheet is only put away, for the listener to say whether to [stay] or [close]. While it saves it stays out of sight, and comes
     * back only if that fails.
     */
    fun leave() {
        val form = _form.value ?: return
        if (form.changed || form.saving) change { it.copy(away = true) } else close()
    }

    /** Back to the sheet, as it was left. */
    fun stay() = change { it.copy(away = false) }

    fun close() {
        looking?.cancel()
        _form.value = null
    }

    fun title(value: String) = change { it.copy(title = value) }
    fun artist(value: String) = change { it.copy(artist = value) }
    fun album(value: String) = change { it.copy(album = value) }
    fun changeFile(value: Boolean) = change { it.copy(changeFile = value) }
    fun pick(choice: CoverChoice) = change { it.copy(cover = NewCover.Found(choice.url), problem = null) }
    fun sameCover() = change { it.copy(cover = NewCover.Same, problem = null) }

    fun photo(uri: Uri) {
        viewModelScope.launch {
            val picture = editor.readPhoto(uri)
            change { if (picture == null) it.copy(problem = EditProblem.PHOTO) else it.copy(cover = NewCover.Photo(picture), problem = null) }
        }
    }

    /** By the words on the sheet: a corrected title finds what the old one didn't. */
    fun findCovers() {
        val form = _form.value ?: return
        looking?.cancel()
        change { it.copy(others = OtherCovers.Looking) }
        looking = viewModelScope.launch {
            val covers = finder.find(form.title, form.artist)
            change {
                it.copy(others = if (covers == null) OtherCovers.Failed else if (covers.isEmpty()) OtherCovers.None else OtherCovers.Found(covers))
            }
        }
    }

    fun save() {
        val form = _form.value?.takeIf { it.canSave } ?: return
        finish(later = EditSaid.FILE_LATER, failed = EditSaid.FILE_FAILED, done = EditSaid.IN_FILE, saved = EditSaid.SAVED) {
            editor.save(form.song.track.id, form.title, form.artist, form.album, form.cover, changeFile = form.song.hasFile && form.changeFile)
        }
    }

    fun putBack() {
        val form = _form.value?.takeIf { it.song.edited && !it.saving } ?: return
        finish(
            later = EditSaid.ORIGINAL_FILE_LATER, failed = EditSaid.ORIGINAL_FILE_FAILED,
            done = EditSaid.ORIGINAL_BACK, saved = EditSaid.ORIGINAL_BACK,
        ) { editor.putBack(form.song.track.id) }
    }

    /** Closes the sheet once the library shows the change; the file, which takes longer, follows. */
    private fun finish(later: EditSaid, failed: EditSaid, done: EditSaid, saved: EditSaid, work: suspend () -> EditResult) {
        val id = _form.value?.song?.track?.id ?: return
        change { it.copy(saving = true, problem = null) }
        viewModelScope.launch {
            val result = try {
                work()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
            when (result) {
                null -> return@launch comeBack(id, EditProblem.SAVE)
                EditResult.COVER_FAILED -> return@launch comeBack(id, EditProblem.COVER)
                EditResult.GONE -> {
                    if (saves(id)) close()
                    _said.send(EditSaid.NOT_IN_LIBRARY)
                    return@launch
                }
                EditResult.SAVED, EditResult.FILE_NEXT -> if (saves(id)) close()
            }
            val chosen = editor.chosen(id)
            // Put back, but the file that may be playing says otherwise until it is written.
            val fileBehind = chosen == null && result == EditResult.FILE_NEXT
            player.showEdited(id, words = chosen?.named ?: fileBehind, cover = chosen?.cover != null || fileBehind)
            _said.send(
                if (result == EditResult.SAVED) saved
                else when (editor.writeFile(id)) {
                    SongFileWriter.Written.DONE -> done
                    SongFileWriter.Written.NO_FILE -> saved
                    SongFileWriter.Written.LATER -> later
                    SongFileWriter.Written.FAILED -> failed
                },
            )
        }
    }

    /** The sheet, in sight or put away, is still the one saving [id]: another song's can be opened meanwhile. */
    private fun saves(id: Long) = _form.value?.let { it.saving && it.song.track.id == id } == true

    /** Nothing was changed: the sheet comes back with the reason, or, with another song's open by now, the app says so. */
    private suspend fun comeBack(id: Long, problem: EditProblem) =
        if (saves(id)) change { it.copy(saving = false, away = false, problem = problem) } else _said.send(EditSaid.NOT_SAVED)

    private fun change(to: (EditForm) -> EditForm) = _form.update { it?.let(to) }
}
