package com.stash.feature.library.edit

import com.google.common.truth.Truth.assertThat
import com.stash.core.data.library.SongEdit
import com.stash.core.media.PlayerRepository
import com.stash.core.model.Track
import com.stash.data.download.files.CoverChoice
import com.stash.data.download.files.CoverFinder
import com.stash.data.download.files.EditResult
import com.stash.data.download.files.NewCover
import com.stash.data.download.files.SongEditor
import com.stash.data.download.files.SongFileWriter.Written
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.coVerifyOrder
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Before
import org.junit.Test

/** The Edit details sheet: when it can save, what it says, and that the library shows the change before the file is written. */
@OptIn(ExperimentalCoroutinesApi::class)
class EditSongViewModelTest {
    private val dispatcher = UnconfinedTestDispatcher()
    private val song = Track(id = 7, title = "Paper Lanterns (Official Video)", artist = "MiraVEVO", albumArtUrl = "https://covers/first.jpg", isDownloaded = true)
    private val editor = mockk<SongEditor>()
    private val finder = mockk<CoverFinder>()
    private val player = mockk<PlayerRepository>(relaxUnitFun = true)
    private lateinit var viewModel: EditSongViewModel
    private val said = mutableListOf<EditSaid>()

    @Before fun setUp() {
        Dispatchers.setMain(dispatcher)
        coEvery { editor.details(song) } returns SongEditor.Details(song, edited = true, hasFile = true)
        coEvery { editor.chosen(7) } returns SongEdit("Paper Lanterns (Official Video)", "MiraVEVO", "", "")
        viewModel = EditSongViewModel(editor, finder, player)
    }

    @After fun tearDown() = Dispatchers.resetMain()

    private fun TestScope.opened(): EditForm {
        backgroundScope.launch { viewModel.said.collect { said += it } }
        viewModel.open(song)
        return viewModel.form.value!!
    }

    @Test fun `it saves only a change, and never an empty title or artist`() = runTest(dispatcher) {
        assertThat(opened().canSave).isFalse()
        viewModel.title("  Paper Lanterns (Official Video) ")
        assertThat(viewModel.form.value!!.canSave).isFalse()
        viewModel.title("Paper Lanterns")
        assertThat(viewModel.form.value!!.canSave).isTrue()
        viewModel.artist(" ")
        assertThat(viewModel.form.value!!.canSave).isFalse()
        viewModel.artist("Mira Okafor")
        viewModel.title("Paper Lanterns (Official Video)")
        assertThat(viewModel.form.value!!.canSave).isTrue()
        viewModel.close()
        // No song open: nothing to do, and nothing breaks.
        viewModel.save()
        viewModel.putBack()
        viewModel.title("x")
        assertThat(viewModel.form.value).isNull()
    }

    @Test fun `a sheet with nothing changed just closes`() = runTest(dispatcher) {
        opened()
        viewModel.title("Paper Lanterns (Official Video) ")
        viewModel.changeFile(false)
        viewModel.leave()
        assertThat(viewModel.form.value).isNull()
        // Nor does a title that came with spaces around it count as changed.
        val spaced = song.copy(id = 8, title = " Paper Lanterns")
        coEvery { editor.details(spaced) } returns SongEditor.Details(spaced, edited = false, hasFile = true)
        viewModel.open(spaced)
        assertThat(viewModel.form.value!!.canSave).isFalse()
        viewModel.leave()
        assertThat(viewModel.form.value).isNull()
        viewModel.leave() // Material can say it twice.
    }

    @Test fun `what was typed is kept until the listener says to discard it`() = runTest(dispatcher) {
        opened()
        // Changed, though it can't be saved like this.
        viewModel.title("")
        viewModel.leave()
        assertThat(viewModel.form.value!!.away).isTrue()
        viewModel.stay()
        assertThat(viewModel.form.value!!.away).isFalse()
        viewModel.title("Paper Lanterns")
        viewModel.leave()
        viewModel.stay()
        assertThat(viewModel.form.value!!.title).isEqualTo("Paper Lanterns")
        viewModel.leave()
        viewModel.close()
        assertThat(viewModel.form.value).isNull()
        coVerify(exactly = 0) { editor.save(any(), any(), any(), any(), any(), any()) }
    }

    @Test fun `a sheet left while it saves comes back only if that fails`() = runTest(dispatcher) {
        opened()
        var result = CompletableDeferred<EditResult>()
        coEvery { editor.save(any(), any(), any(), any(), any(), any()) } coAnswers { result.await() }
        viewModel.title("Paper Lanterns")
        viewModel.save()
        viewModel.leave()
        assertThat(viewModel.form.value!!.away).isTrue()
        result.complete(EditResult.COVER_FAILED)
        assertThat(viewModel.form.value!!.away).isFalse()
        assertThat(viewModel.form.value!!.problem).isEqualTo(EditProblem.COVER)
        assertThat(viewModel.form.value!!.title).isEqualTo("Paper Lanterns")

        result = CompletableDeferred()
        viewModel.save()
        viewModel.leave()
        result.complete(EditResult.SAVED)
        assertThat(viewModel.form.value).isNull()
        assertThat(said).containsExactly(EditSaid.SAVED)
    }

    @Test fun `a save out of sight leaves the next song's sheet alone`() = runTest(dispatcher) {
        opened()
        val next = Track(id = 8, title = "Night Market", artist = "Mira Okafor", isDownloaded = true)
        coEvery { editor.details(next) } returns SongEditor.Details(next, edited = false, hasFile = true)
        for (end in listOf(EditResult.SAVED, EditResult.COVER_FAILED)) {
            val result = CompletableDeferred<EditResult>()
            coEvery { editor.save(7, any(), any(), any(), any(), any()) } coAnswers { result.await() }
            viewModel.open(song)
            viewModel.title("Paper Lanterns")
            viewModel.save()
            viewModel.leave()
            viewModel.open(next)
            viewModel.album("Lanterns")
            result.complete(end)
            assertThat(viewModel.form.value).isEqualTo(EditForm(SongEditor.Details(next, edited = false, hasFile = true), album = "Lanterns"))
        }
        assertThat(said).containsExactly(EditSaid.SAVED, EditSaid.NOT_SAVED).inOrder()
    }

    @Test fun `the library shows the change and the sheet closes before the file is written`() = runTest(dispatcher) {
        opened()
        val file = CompletableDeferred<Written>()
        coEvery { editor.save(7, "Paper Lanterns", "MiraVEVO", "", NewCover.Same, true) } returns EditResult.FILE_NEXT
        coEvery { editor.writeFile(7) } coAnswers { file.await() }
        viewModel.title("Paper Lanterns")
        viewModel.save()

        assertThat(viewModel.form.value).isNull()
        coVerify { player.showEdited(7, words = true, cover = false) }
        assertThat(said).isEmpty()
        file.complete(Written.DONE)
        assertThat(said).containsExactly(EditSaid.IN_FILE)
    }

    @Test fun `it says when the file waits, or can't be changed, or was left alone`() = runTest(dispatcher) {
        opened()
        coEvery { editor.save(any(), any(), any(), any(), any(), any()) } returns EditResult.FILE_NEXT
        for (written in listOf(Written.LATER, Written.FAILED)) {
            coEvery { editor.writeFile(7) } returns written
            viewModel.open(song)
            viewModel.album("Night Market")
            viewModel.save()
        }
        coEvery { editor.save(7, song.title, song.artist, "Night Market", NewCover.Same, false) } returns EditResult.SAVED
        viewModel.open(song)
        viewModel.album("Night Market")
        viewModel.changeFile(false)
        viewModel.save()
        assertThat(said).containsExactly(EditSaid.FILE_LATER, EditSaid.FILE_FAILED, EditSaid.SAVED).inOrder()
    }

    @Test fun `a found cover is shown and saved, and one that can't be had keeps the sheet open`() = runTest(dispatcher) {
        opened()
        val night = CoverChoice("https://covers/night.jpg", "Night Market")
        coEvery { finder.find("Paper Lanterns", "MiraVEVO") } returns listOf(night)
        viewModel.title("Paper Lanterns")
        viewModel.findCovers()
        assertThat(viewModel.form.value!!.others).isEqualTo(OtherCovers.Found(listOf(night)))
        viewModel.pick(night)
        assertThat(viewModel.form.value!!.picture).isEqualTo("https://covers/night.jpg")
        viewModel.sameCover()
        assertThat(viewModel.form.value!!.picture).isEqualTo("https://covers/first.jpg")

        viewModel.pick(night)
        coEvery { editor.save(7, "Paper Lanterns", "MiraVEVO", "", NewCover.Found(night.url), true) } returns EditResult.COVER_FAILED
        viewModel.save()
        assertThat(viewModel.form.value!!.problem).isEqualTo(EditProblem.COVER)
        assertThat(viewModel.form.value!!.canSave).isTrue()
        coVerify(exactly = 0) { player.showEdited(any(), any(), any()) }
    }

    @Test fun `no covers and no answer are told apart`() = runTest(dispatcher) {
        opened()
        coEvery { finder.find(any(), any()) } returns emptyList()
        viewModel.findCovers()
        assertThat(viewModel.form.value!!.others).isEqualTo(OtherCovers.None)
        coEvery { finder.find(any(), any()) } returns null
        viewModel.findCovers()
        assertThat(viewModel.form.value!!.others).isEqualTo(OtherCovers.Failed)
    }

    @Test fun `putting the original back shows it at once`() = runTest(dispatcher) {
        opened()
        coEvery { editor.putBack(7) } returns EditResult.FILE_NEXT
        coEvery { editor.chosen(7) } returns null
        coEvery { editor.writeFile(7) } returns Written.DONE
        viewModel.putBack()
        assertThat(viewModel.form.value).isNull()
        coVerifyOrder {
            // The file that may be playing still has the edit in it.
            player.showEdited(7, words = true, cover = true)
            editor.writeFile(7)
        }
        assertThat(said).containsExactly(EditSaid.ORIGINAL_BACK)
    }

    @Test fun `with nothing in a file, putting back shows whatever plays again`() = runTest(dispatcher) {
        opened()
        coEvery { editor.putBack(7) } returns EditResult.SAVED
        coEvery { editor.chosen(7) } returns null
        viewModel.putBack()
        coVerify { player.showEdited(7, words = false, cover = false) }
        assertThat(said).containsExactly(EditSaid.ORIGINAL_BACK)
    }

    @Test fun `a cover chosen alone leaves the names a catalog gave`() = runTest(dispatcher) {
        opened()
        val night = CoverChoice("https://covers/night.jpg", "Night Market")
        coEvery { editor.chosen(7) } returns SongEdit(song.title, song.artist, "", "", cover = "/kept/night.jpg", named = false)
        coEvery { editor.save(7, song.title, song.artist, "", NewCover.Found(night.url), true) } returns EditResult.FILE_NEXT
        coEvery { editor.writeFile(7) } returns Written.DONE
        viewModel.pick(night)
        viewModel.save()
        coVerify { player.showEdited(7, words = false, cover = true) }
    }

    @Test fun `a song that isn't in the library, or a save that breaks, says so`() = runTest(dispatcher) {
        opened()
        coEvery { editor.save(any(), any(), any(), any(), any(), any()) } throws IllegalStateException("database")
        viewModel.title("Paper Lanterns")
        viewModel.save()
        assertThat(viewModel.form.value!!.problem).isEqualTo(EditProblem.SAVE)
        viewModel.close()

        val stranger = song.copy(id = 99)
        coEvery { editor.details(stranger) } returns null
        viewModel.open(stranger)
        assertThat(viewModel.form.value).isNull()
        assertThat(said).containsExactly(EditSaid.NOT_IN_LIBRARY)
    }
}
