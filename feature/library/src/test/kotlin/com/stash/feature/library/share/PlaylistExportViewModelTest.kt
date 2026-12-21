package com.stash.feature.library.share

import com.google.common.truth.Truth.assertThat
import com.stash.core.data.playlistfile.PlaylistFileExport
import com.stash.core.data.playlistfile.PlaylistFileExportResult
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Before
import org.junit.Test

/** Issue #1111: the share sheet's "Save as text file". */
@OptIn(ExperimentalCoroutinesApi::class)
class PlaylistExportViewModelTest {
    private val dispatcher = StandardTestDispatcher()
    private val export = mockk<PlaylistFileExport>()
    @Before fun setUp() { Dispatchers.setMain(dispatcher) }
    @After fun tearDown() { Dispatchers.resetMain() }

    @Test fun `a saved file says how many songs it holds`() = runTest(dispatcher) {
        coEvery { export.writeText(7, "content://doc/1") } returns PlaylistFileExportResult.Saved(42)
        val vm = PlaylistExportViewModel(export)
        vm.save(7, "content://doc/1")
        assertThat(vm.state.value.working).isTrue()
        advanceUntilIdle()
        assertThat(vm.state.value).isEqualTo(PlaylistExportUiState(message = "Saved 42 songs."))
    }

    @Test fun `an empty playlist or a failed write is said as an error`() = runTest(dispatcher) {
        coEvery { export.writeText(7, "content://empty") } returns PlaylistFileExportResult.Empty
        coEvery { export.writeText(7, "content://gone") } returns PlaylistFileExportResult.Failed
        val vm = PlaylistExportViewModel(export)
        vm.save(7, "content://empty"); advanceUntilIdle()
        assertThat(vm.state.value.isError).isTrue()
        assertThat(vm.state.value.message).isEqualTo("This playlist has no songs to save.")
        vm.save(7, "content://gone"); advanceUntilIdle()
        assertThat(vm.state.value).isEqualTo(PlaylistExportUiState(message = "Couldn't save the file.", isError = true))
    }

    @Test fun `closing the picker writes nothing`() = runTest(dispatcher) {
        val vm = PlaylistExportViewModel(export)
        vm.save(7, null); advanceUntilIdle()
        coVerify(exactly = 0) { export.writeText(any(), any()) }
        assertThat(vm.state.value).isEqualTo(PlaylistExportUiState())
    }

    @Test fun `the picker offers the playlist's name as a txt file`() {
        assertThat(PlaylistExportViewModel(export).fileName("Late night / drive")).isEqualTo("Late night drive.txt")
    }
}
