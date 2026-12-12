package com.stash.feature.library.mixbuilder

import android.content.Context
import androidx.lifecycle.SavedStateHandle
import com.google.common.truth.Truth.assertThat
import com.stash.core.data.db.dao.StashMixRecipeDao
import com.stash.core.data.db.entity.StashMixRecipeEntity
import com.stash.core.data.db.entity.TrackEntity
import com.stash.core.data.mix.MixGenerator
import com.stash.core.data.repository.MusicRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.stub
import org.mockito.kotlin.verifyBlocking

/**
 * Pins the [MixBuilderViewModel] contract for Task 4 of the customizable
 * Stash-Mixes UI: create-mode insert produces a TAG_GRAPH custom recipe
 * from the form, edit-mode hydrates the form from an existing recipe, and
 * a blank-name form never inserts.
 *
 * Mirrors the in-repo harness (mockito-kotlin + StandardTestDispatcher,
 * no turbine). The WorkManager static enqueue inside `save()` throws in the
 * unit-test JVM (no WorkManager.getInstance); the DAO insert/update runs
 * BEFORE it, so the load-bearing assertions are on the captured entity.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class MixBuilderViewModelTest {

    private val dispatcher = StandardTestDispatcher()

    @Before fun setUp() { Dispatchers.setMain(dispatcher) }
    @After fun tearDown() { Dispatchers.resetMain() }

    @Test
    fun `save inserts a new TAG_GRAPH custom recipe`() = runTest {
        val recipeDao = mock<StashMixRecipeDao> {
            onBlocking { insert(any()) } doReturn 7L
        }
        val vm = buildVm(recipeDao = recipeDao, savedStateHandle = SavedStateHandle())

        // Collect the saved one-shot before save() runs. save()'s viewModelScope
        // coroutine guards its StashMixRefreshWorker.enqueueOneTime call in
        // runCatching (the unit-test JVM has no initialized WorkManager — the
        // same untested static seam as HomeViewModel.refreshMix), so it never
        // throws and the emission fires.
        val emissions = mutableListOf<Unit>()
        val collectJob = launch { vm.saved.collect { emissions.add(it) } }
        runCurrent()

        vm.setName("Late Night Jazz")
        vm.toggleGenre("jazz")
        vm.toggleMood("chill")
        vm.save()
        advanceUntilIdle()

        // The captured entity is the load-bearing behavior under test.
        val captor = argumentCaptor<StashMixRecipeEntity>()
        verifyBlocking(recipeDao) { insert(captor.capture()) }
        val inserted = captor.firstValue
        assertThat(inserted.name).isEqualTo("Late Night Jazz")
        assertThat(inserted.includeTagsCsv).isEqualTo("jazz")
        assertThat(inserted.moodKeysCsv).isEqualTo("chill")
        assertThat(inserted.seedStrategy).isEqualTo("TAG_GRAPH")
        assertThat(inserted.isBuiltin).isFalse()
        // The saved one-shot fired after the insert + guarded enqueue.
        assertThat(emissions).isNotEmpty()
        collectJob.cancel()
    }

    @Test
    fun `edit mode loads existing recipe into the form`() = runTest {
        val existing = StashMixRecipeEntity(
            id = 42L,
            name = "Old",
            includeTagsCsv = "rock",
        )
        val recipeDao = mock<StashMixRecipeDao> {
            onBlocking { getById(42L) } doReturn existing
        }
        val vm = buildVm(
            recipeDao = recipeDao,
            savedStateHandle = SavedStateHandle(mapOf("recipeId" to 42L)),
        )
        advanceUntilIdle()

        val state = vm.uiState.value
        assertThat(state.isEditing).isTrue()
        assertThat(state.form.name).isEqualTo("Old")
        assertThat(state.form.genreTags).contains("rock")
    }

    @Test
    fun `save with no genre or mood does not insert`() = runTest {
        val recipeDao = mock<StashMixRecipeDao>()
        val vm = buildVm(recipeDao = recipeDao, savedStateHandle = SavedStateHandle())

        vm.setName("My Mix") // a name but no ingredients → invalid
        vm.save()
        advanceUntilIdle()

        verifyBlocking(recipeDao, never()) { insert(any()) }
    }

    @Test
    fun `save with a genre and blank name inserts (name is optional)`() = runTest {
        val recipeDao = mock<StashMixRecipeDao> { onBlocking { insert(any()) } doReturn 5L }
        val vm = buildVm(recipeDao = recipeDao, savedStateHandle = SavedStateHandle())

        vm.toggleGenre("jazz") // no name, but a genre → valid (auto-named)
        vm.save()
        advanceUntilIdle()

        verifyBlocking(recipeDao) { insert(any()) }
    }


    // ------------------------------------------------------------------
    // New mix, one question per screen
    // ------------------------------------------------------------------

    @Test
    fun `the questions go genre feel when songs, next and skip move on, back moves back`() = runTest {
        val vm = buildVm()
        assertThat(vm.uiState.value.step).isEqualTo(MixStep.Genre)
        assertThat(vm.back()).isFalse() // on the first question Back leaves the screen

        vm.next()
        assertThat(vm.uiState.value.step).isEqualTo(MixStep.Feel)
        vm.next()
        vm.next()
        assertThat(vm.uiState.value.step).isEqualTo(MixStep.Songs)
        vm.next() // there is no fifth question
        assertThat(vm.uiState.value.step).isEqualTo(MixStep.Songs)

        assertThat(vm.back()).isTrue()
        assertThat(vm.uiState.value.step).isEqualTo(MixStep.When)
        vm.goTo(MixStep.Genre)
        assertThat(vm.uiState.value.step).isEqualTo(MixStep.Genre)
    }

    @Test
    fun `skipping every question but the genre makes a mix of just that genre`() = runTest {
        val recipeDao = mock<StashMixRecipeDao> { onBlocking { insert(any()) } doReturn 3L }
        val vm = buildVm(recipeDao = recipeDao)

        vm.toggleGenre("dream pop")
        repeat(3) { vm.next() } // Skip on Feel, When and Songs
        vm.save()
        advanceUntilIdle()

        val captor = argumentCaptor<StashMixRecipeEntity>()
        verifyBlocking(recipeDao) { insert(captor.capture()) }
        val made = captor.firstValue
        assertThat(made.includeTagsCsv).isEqualTo("dream pop")
        assertThat(made.moodKeysCsv).isEmpty()
        assertThat(made.eraStartYear).isNull()
        assertThat(made.seedTracksJson).isEmpty()
    }

    @Test
    fun `make now early works from the first question`() = runTest {
        val recipeDao = mock<StashMixRecipeDao> { onBlocking { insert(any()) } doReturn 4L }
        val vm = buildVm(recipeDao = recipeDao)
        val emissions = mutableListOf<Unit>()
        val job = launch { vm.saved.collect { emissions.add(it) } }
        runCurrent()

        assertThat(vm.uiState.value.canSave).isFalse() // nothing picked: no Make now
        vm.toggleMood("chill")
        assertThat(vm.uiState.value.canSave).isTrue()
        vm.save()
        advanceUntilIdle()

        verifyBlocking(recipeDao) { insert(any()) }
        assertThat(emissions).isNotEmpty()
        job.cancel()
    }

    @Test
    fun `a new mix has no name and gets one from its picks`() = runTest {
        val recipeDao = mock<StashMixRecipeDao> { onBlocking { insert(any()) } doReturn 5L }
        val vm = buildVm(recipeDao = recipeDao)

        vm.toggleGenre("dream pop")
        vm.toggleMood("melancholy")
        assertThat(vm.uiState.value.form.name).isEmpty()
        vm.save()
        advanceUntilIdle()

        val captor = argumentCaptor<StashMixRecipeEntity>()
        verifyBlocking(recipeDao) { insert(captor.capture()) }
        assertThat(captor.firstValue.name).isEqualTo("Dream pop · Melancholy Mix")
    }

    @Test
    fun `two genres are both when there are eight songs that are both, else they take turns`() = runTest {
        suspend fun fitFor(bothCount: Int, turnsCount: Int): MixBuilderUiState {
            val generator = mock<MixGenerator>()
            generator.stub {
                onBlocking { fitsInLibrary(any()) } doAnswer { call ->
                    val recipe = call.getArgument<StashMixRecipeEntity>(0)
                    List(if (recipe.blend) turnsCount else bothCount) { TrackEntity(id = it + 1L, title = "t$it", artist = "a") }
                }
            }
            val vm = buildVm(mixGenerator = generator)
            vm.toggleGenre("dream pop")
            vm.toggleGenre("shoegaze")
            advanceUntilIdle()
            return vm.uiState.value
        }

        val both = fitFor(bothCount = 8, turnsCount = 30)
        assertThat(both.fit!!.mode).isEqualTo(FitMode.Both)
        assertThat(both.fit!!.count).isEqualTo(8)
        assertThat(both.form.blend).isFalse()

        val turns = fitFor(bothCount = 7, turnsCount = 30)
        assertThat(turns.fit!!.mode).isEqualTo(FitMode.Turns)
        assertThat(turns.fit!!.count).isEqualTo(30)
        assertThat(turns.form.blend).isTrue()
    }

    @Test
    fun `feel and decade tiles get the covers of the songs that fit them`() = runTest {
        val generator = mock<MixGenerator>()
        generator.stub {
            onBlocking { libraryMoods(any()) } doReturn mapOf(
                "chill" to listOf(TrackEntity(id = 1, title = "t", artist = "a", albumArtUrl = "http://c/1.jpg")),
            )
            onBlocking { libraryDecades(any()) } doReturn mapOf(
                1990 to listOf(TrackEntity(id = 2, title = "u", artist = "b", albumArtUrl = "http://c/2.jpg")),
            )
        }
        val vm = buildVm(mixGenerator = generator)
        advanceUntilIdle()

        assertThat(vm.uiState.value.moodCovers["chill"]).containsExactly("http://c/1.jpg")
        assertThat(vm.uiState.value.moodCovers).doesNotContainKey("focus") // nothing fits: no picture, a fallback colour
        assertThat(vm.uiState.value.decadeCovers[1990]).containsExactly("http://c/2.jpg")
    }

    @Test
    fun `one genre is counted plainly`() = runTest {
        val generator = mock<MixGenerator>()
        generator.stub { onBlocking { fitsInLibrary(any()) } doReturn listOf(TrackEntity(id = 1, title = "t", artist = "a")) }
        val vm = buildVm(mixGenerator = generator)
        vm.toggleGenre("dream pop")
        advanceUntilIdle()
        assertThat(vm.uiState.value.fit!!.mode).isEqualTo(FitMode.Plain)
        assertThat(vm.uiState.value.form.blend).isFalse()
    }

    @Test
    fun `decades - one picks, a second stretches, an end comes off, the only one toggles off`() = runTest {
        val vm = buildVm()
        fun years() = vm.uiState.value.form.eraStartYear to vm.uiState.value.form.eraEndYear

        vm.tapDecade(1990)
        assertThat(years()).isEqualTo(1990 to 1999)
        vm.tapDecade(2010) // stretches to reach it
        assertThat(years()).isEqualTo(1990 to 2019)
        vm.tapDecade(2010) // an end tapped again comes off
        assertThat(years()).isEqualTo(1990 to 2009)
        vm.tapDecade(1990)
        assertThat(years()).isEqualTo(2000 to 2009)
        vm.tapDecade(2000) // the only decade left
        assertThat(years()).isEqualTo(null to null)
    }

    @Test
    fun `editing a mix opens on the first question with the mix's own name and recipe`() = runTest {
        val existing = StashMixRecipeEntity(
            id = 9L, name = "Late-night dream pop", includeTagsCsv = "dream pop", moodKeysCsv = "melancholy",
            eraStartYear = 1990, eraEndYear = 1999, algo = 1,
        )
        val recipeDao = mock<StashMixRecipeDao> { onBlocking { getById(9L) } doReturn existing }
        val vm = buildVm(recipeDao = recipeDao, savedStateHandle = SavedStateHandle(mapOf("recipeId" to 9L)))
        advanceUntilIdle()

        val state = vm.uiState.value
        assertThat(state.isEditing).isTrue()
        assertThat(state.step).isEqualTo(MixStep.Genre)
        assertThat(state.form.displayName).isEqualTo("Late-night dream pop")
        assertThat(state.wasClassic).isTrue() // the Classic switch is offered
        assertThat(state.form.moodKeys).containsExactly("melancholy")
        assertThat(state.canSave).isTrue() // Save is there from the start

        vm.setName("Renamed")
        vm.setClassic(false)
        vm.save()
        advanceUntilIdle()
        val captor = argumentCaptor<StashMixRecipeEntity>()
        verifyBlocking(recipeDao) { update(captor.capture()) }
        assertThat(captor.firstValue.id).isEqualTo(9L)
        assertThat(captor.firstValue.name).isEqualTo("Renamed")
        assertThat(captor.firstValue.algo).isEqualTo(2)
    }

    // ------------------------------------------------------------------
    // Helpers
    // ------------------------------------------------------------------

    private fun buildVm(
        recipeDao: StashMixRecipeDao = mock(),
        musicRepository: MusicRepository = mock(),
        downloadNetworkPreference: com.stash.core.data.prefs.DownloadNetworkPreference = mock(),
        context: Context = mock(),
        mixGenerator: MixGenerator = mock(),
        savedStateHandle: SavedStateHandle = SavedStateHandle(),
    ): MixBuilderViewModel = MixBuilderViewModel(
        savedStateHandle = savedStateHandle,
        recipeDao = recipeDao,
        musicRepository = musicRepository,
        downloadNetworkPreference = downloadNetworkPreference,
        mixGenerator = mixGenerator,
        trackDao = mock(),
        context = context,
    )
}
