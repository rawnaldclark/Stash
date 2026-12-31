package com.stash.feature.library.mixbuilder

import android.content.Context
import androidx.lifecycle.SavedStateHandle
import com.google.common.truth.Truth.assertThat
import com.stash.core.data.db.dao.SongCardRow
import com.stash.core.data.db.dao.StashMixRecipeDao
import com.stash.core.data.db.dao.TrackDao
import com.stash.core.data.db.entity.StashMixRecipeEntity
import com.stash.core.data.db.entity.TrackEntity
import com.stash.core.data.mix.MixGenerator
import com.stash.core.data.mix.v2.MixPicks
import com.stash.core.data.mix.v2.Seed
import com.stash.core.data.repository.MusicRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.stub
import org.mockito.kotlin.times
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

        // save()'s viewModelScope coroutine guards its StashMixRefreshWorker.enqueueOneTime call in
        // runCatching (the unit-test JVM has no initialized WorkManager — the same untested static seam
        // as HomeViewModel.refreshMix), so it never throws and the mix's page comes up.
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
        // Its page is up after the insert + guarded enqueue, and the screen doesn't close.
        assertThat(vm.uiState.value.made).isEqualTo(MadeMix(recipeId = 7, name = "Late Night Jazz", moods = listOf("chill"), length = 40))
        assertThat(emissions).isEmpty()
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

        assertThat(vm.uiState.value.canSave).isFalse() // nothing picked: no Make now
        vm.toggleMood("chill")
        assertThat(vm.uiState.value.canSave).isTrue()
        vm.save()
        advanceUntilIdle()

        verifyBlocking(recipeDao) { insert(any()) }
        assertThat(vm.uiState.value.made!!.recipeId).isEqualTo(4)
    }

    @Test
    fun `two quick taps on Make it make one mix`() = runTest {
        val recipeDao = mock<StashMixRecipeDao> { onBlocking { insert(any()) } doReturn 4L }
        val vm = buildVm(recipeDao = recipeDao)
        vm.toggleMood("chill")
        vm.save()
        vm.save()
        advanceUntilIdle()
        verifyBlocking(recipeDao, times(1)) { insert(any()) }
    }

    @Test
    fun `changing the mix just made changes that mix, and keeps its playlist`() = runTest {
        val inPlace = StashMixRecipeEntity(id = 4L, name = "Chill Mix", moodKeysCsv = "chill", playlistId = 77L, lastRefreshedAt = 5L)
        val recipeDao = mock<StashMixRecipeDao> {
            onBlocking { insert(any()) } doReturn 4L
            onBlocking { getById(4L) } doReturn inPlace
        }
        val vm = buildVm(recipeDao = recipeDao)
        vm.toggleMood("chill")
        vm.save()
        advanceUntilIdle()

        assertThat(followedSince).isNull()

        vm.changeMade()
        assertThat(vm.uiState.value.made).isNull()
        assertThat(vm.uiState.value.step).isEqualTo(MixStep.Genre)
        assertThat(vm.uiState.value.isEditing).isFalse() // still the new mix's screen: making it shows its page again
        vm.toggleGenre("jazz")
        vm.save()
        advanceUntilIdle()

        verifyBlocking(recipeDao, times(1)) { insert(any()) } // no second mix
        val captor = argumentCaptor<StashMixRecipeEntity>()
        verifyBlocking(recipeDao) { change(captor.capture()) }
        assertThat(captor.firstValue.id).isEqualTo(4L)
        assertThat(captor.firstValue.playlistId).isEqualTo(77L)
        assertThat(captor.firstValue.includeTagsCsv).isEqualTo("jazz")
        assertThat(vm.uiState.value.made!!.name).isEqualTo("Jazz · Chill Mix")
        assertThat(followedSince).isEqualTo(5L) // so it waits for its new songs
    }

    @Test
    fun `length goes by fives between ten and fifty`() = runTest {
        val vm = buildVm()
        fun length() = vm.uiState.value.form.targetLength
        assertThat(length()).isEqualTo(40)
        vm.more()
        assertThat(length()).isEqualTo(45)
        repeat(4) { vm.more() }
        assertThat(length()).isEqualTo(50)
        repeat(20) { vm.fewer() }
        assertThat(length()).isEqualTo(10)
    }

    @Test
    fun `an artist left out comes back in by any spelling, and is saved with the mix`() = runTest {
        val recipeDao = mock<StashMixRecipeDao> { onBlocking { insert(any()) } doReturn 6L }
        val vm = buildVm(recipeDao = recipeDao)
        vm.toggleLeaveOut("Drake")
        vm.toggleLeaveOut("Kanye West")
        vm.toggleLeaveOut("drake")
        assertThat(vm.uiState.value.form.leaveOut).containsExactly("Kanye West")

        vm.toggleGenre("hip-hop")
        vm.save()
        advanceUntilIdle()
        val captor = argumentCaptor<StashMixRecipeEntity>()
        verifyBlocking(recipeDao) { insert(captor.capture()) }
        assertThat(MixPicks.leaveOutOf(captor.firstValue.leaveOutJson)).containsExactly("Kanye West")
    }

    @Test
    fun `the record lights the songs the listener has, up to their share of the mix`() = runTest {
        val generator = mock<MixGenerator>()
        generator.stub { onBlocking { fitsInLibrary(any()) } doReturn List(100) { TrackEntity(id = it + 1L, title = "t$it", artist = "a", albumArtUrl = "http://c/$it.jpg") } }
        val vm = buildVm(mixGenerator = generator)
        assertThat(vm.uiState.value.lit).isEqualTo(0)
        vm.toggleGenre("dream pop")
        advanceUntilIdle()
        assertThat(vm.uiState.value.lit).isEqualTo(20) // half and half of 40
        assertThat(vm.uiState.value.recordCovers).hasSize(16)
    }

    @Test
    fun `a line New mix can't read whole keeps its words for Stash Bot`() = runTest {
        val vm = buildVm()
        vm.setSay("shoegaze for rainy bicycles")
        assertThat(vm.uiState.value.form.genreTags).containsExactly("shoegaze")
        assertThat(vm.uiState.value.unknown).isNotEmpty()
        assertThat(vm.uiState.value.say).isEqualTo("shoegaze for rainy bicycles")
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
        verifyBlocking(recipeDao) { change(captor.capture()) }
        assertThat(captor.firstValue.id).isEqualTo(9L)
        assertThat(captor.firstValue.name).isEqualTo("Renamed")
        assertThat(captor.firstValue.algo).isEqualTo(2)
    }

    // ------------------------------------------------------------------
    // "Start from songs?": the search, the picks and the cap
    // ------------------------------------------------------------------

    private val nights = SongCardRow("Frank Ocean", "Nights", albumArtPath = null, albumArtUrl = "http://c/n.jpg")
    private val nightMoves = SongCardRow("Bob Seger", "Night Moves", albumArtPath = "/art/nm.jpg", albumArtUrl = "http://c/nm.jpg")

    /** A library whose search answers [answers] by query, and nothing for anything else. */
    private fun library(vararg answers: Pair<String, List<SongCardRow>>): MusicRepository {
        val byQuery = answers.toMap()
        return mock {
            on { searchSongCards(any(), any()) } doAnswer { call ->
                flowOf(byQuery[call.getArgument<String>(0)].orEmpty())
            }
        }
    }

    @Test
    fun `typing searches the library and shows the matches as song cards`() = runTest {
        val music = library("nigh" to listOf(nights, nightMoves, SongCardRow("frank ocean", "NIGHTS", null, null)))
        val vm = buildVm(musicRepository = music)

        vm.setSeedQuery("nigh")
        // The text is there at once (a text field that waits drops keystrokes); the answer comes after the pause.
        assertThat(vm.uiState.value.seedQuery).isEqualTo("nigh")
        assertThat(vm.uiState.value.seedResults).isNull()
        advanceUntilIdle()

        assertThat(vm.uiState.value.seedResults).containsExactly(
            SeedSong("Frank Ocean", "Nights", "http://c/n.jpg"),
            SeedSong("Bob Seger", "Night Moves", "/art/nm.jpg"), // the phone's copy of the cover first, as the tabs
        ).inOrder() // the second spelling of Nights is the same song: one card
        verifyBlocking(music) { searchSongCards("nigh", 20) } // a limited search
    }

    @Test
    fun `the search waits for a pause in typing, on the test clock`() = runTest {
        val music = library("nigh" to listOf(nights))
        val vm = buildVm(musicRepository = music)
        advanceUntilIdle() // the screen's own first reads

        listOf("n", "ni", "nig", "nigh").forEach { typed ->
            vm.setSeedQuery(typed)
            advanceTimeBy(100)
        }
        advanceTimeBy(149) // 249 ms after the last key
        verifyBlocking(music, never()) { searchSongCards(any(), any()) }

        advanceTimeBy(2)
        runCurrent()
        verifyBlocking(music, times(1)) { searchSongCards(any(), any()) }
        verifyBlocking(music) { searchSongCards("nigh", 20) }
        assertThat(vm.uiState.value.seedResults!!.map { it.title }).containsExactly("Nights")
    }

    @Test
    fun `too little typed shows no results, and clearing the box brings the tabs back`() = runTest {
        val music = library("nigh" to listOf(nights))
        val vm = buildVm(musicRepository = music)
        vm.setSeedQuery("nigh")
        advanceUntilIdle()
        assertThat(vm.uiState.value.seedResults).isNotEmpty()

        vm.setSeedQuery("n") // one character: not searched, the old answer goes
        advanceUntilIdle()
        assertThat(vm.uiState.value.seedResults).isNull()

        vm.setSeedQuery("")
        advanceUntilIdle()
        assertThat(vm.uiState.value.seedQuery).isEmpty() // the screen shows the tabs again
        assertThat(vm.uiState.value.seedResults).isNull()
        verifyBlocking(music, times(1)) { searchSongCards(any(), any()) }
    }

    @Test
    fun `a failed search shows no match and the screen goes on`() = runTest {
        val music = mock<MusicRepository> {
            on { searchSongCards(any(), any()) } doAnswer { throw IllegalStateException("database gone") }
        }
        val vm = buildVm(musicRepository = music)
        vm.setSeedQuery("nigh")
        advanceUntilIdle()
        assertThat(vm.uiState.value.seedResults).isEmpty()
    }

    @Test
    fun `five picks is the most, from the search too, and a pick can still come out`() = runTest {
        val vm = buildVm(musicRepository = library("nigh" to listOf(nights)))
        repeat(5) { vm.toggleSeed(Seed("Artist $it", "Song $it")) }
        assertThat(vm.uiState.value.seedsFull).isTrue()

        vm.setSeedQuery("nigh")
        advanceUntilIdle()
        val found = vm.uiState.value.seedResults!!.single()
        vm.toggleSeed(found.seed) // full: nothing more goes in
        assertThat(vm.uiState.value.form.seeds).hasSize(5)
        assertThat(found.key).isNotIn(vm.uiState.value.pickedKeys)

        vm.toggleSeed(Seed("Artist 0", "Song 0")) // what is in can come out
        assertThat(vm.uiState.value.seedsFull).isFalse()
        vm.toggleSeed(found.seed)
        assertThat(found.key).isIn(vm.uiState.value.pickedKeys)
        assertThat(vm.uiState.value.seedsFull).isTrue()
    }

    @Test
    fun `a song picked from the search is saved into the recipe`() = runTest {
        val recipeDao = mock<StashMixRecipeDao> { onBlocking { insert(any()) } doReturn 11L }
        val vm = buildVm(recipeDao = recipeDao, musicRepository = library("nigh" to listOf(nights)))

        vm.setSeedQuery("nigh")
        advanceUntilIdle()
        vm.toggleSeed(vm.uiState.value.seedResults!!.single().seed)
        vm.save()
        advanceUntilIdle()

        val captor = argumentCaptor<StashMixRecipeEntity>()
        verifyBlocking(recipeDao) { insert(captor.capture()) }
        assertThat(MixPicks.seedsOf(captor.firstValue.seedTracksJson)).containsExactly(Seed("Frank Ocean", "Nights"))
    }

    @Test
    fun `a pick from another tab stays in the picks and can be removed from there`() = runTest {
        val trackDao = mock<TrackDao> {
            on { getMostPlayed(any()) } doReturn flowOf(listOf(TrackEntity(id = 1, title = "Nights", artist = "Frank Ocean")))
            onBlocking { getRecentlyPlayed(any()) } doReturn listOf(TrackEntity(id = 2, title = "Ivy", artist = "Frank Ocean"))
        }
        val vm = buildVm(trackDao = trackDao)
        advanceUntilIdle()
        vm.toggleSeed(vm.uiState.value.seedSongs.getValue(SeedTab.MostPlayed).single().seed)

        vm.setSeedTab(SeedTab.Recent)
        advanceUntilIdle()
        val onScreen = vm.uiState.value.seedSongs.getValue(SeedTab.Recent).map { it.title }
        assertThat(onScreen).containsExactly("Ivy")
        // Not among the cards on screen, still a pick: the screen's chips are the form's picks.
        assertThat(vm.uiState.value.form.seeds).containsExactly(Seed("Frank Ocean", "Nights"))

        vm.removeSeed(Seed("Frank Ocean", "Nights"))
        assertThat(vm.uiState.value.form.seeds).isEmpty()
        vm.removeSeed(Seed("Frank Ocean", "Nights")) // a remove never adds
        assertThat(vm.uiState.value.form.seeds).isEmpty()
    }

    @Test
    fun `a mix being edited shows its picks, and each can come out`() = runTest {
        val existing = StashMixRecipeEntity(
            id = 12L, name = "Late", includeTagsCsv = "r&b", algo = 2,
            seedTracksJson = MixPicks.seedsJson(listOf(Seed("Frank Ocean", "Nights"), Seed("SZA", "Kill Bill"))),
        )
        val recipeDao = mock<StashMixRecipeDao> { onBlocking { getById(12L) } doReturn existing }
        val vm = buildVm(recipeDao = recipeDao, savedStateHandle = SavedStateHandle(mapOf("recipeId" to 12L)))
        advanceUntilIdle()

        assertThat(vm.uiState.value.form.seeds).containsExactly(Seed("Frank Ocean", "Nights"), Seed("SZA", "Kill Bill")).inOrder()
        vm.removeSeed(Seed("SZA", "Kill Bill"))
        assertThat(vm.uiState.value.form.seeds).containsExactly(Seed("Frank Ocean", "Nights"))
    }

    @Test
    fun `a card shows as picked by the same loose key that picking uses`() = runTest {
        val vm = buildVm()
        vm.toggleSeed(Seed("Frank Ocean", "Nights"))

        // Spelled another way on another tab or in the results: the same song, so it shows as picked...
        val sameSong = SeedSong("frank ocean", "Nights (Remastered)", null)
        assertThat(sameSong.key).isIn(vm.uiState.value.pickedKeys)
        assertThat(SeedSong("Frank Ocean", "Ivy", null).key).isNotIn(vm.uiState.value.pickedKeys)

        // ...and tapping it takes the pick out, as the tick promises.
        vm.toggleSeed(sameSong.seed)
        assertThat(vm.uiState.value.form.seeds).isEmpty()
    }

    // ------------------------------------------------------------------
    // Helpers
    // ------------------------------------------------------------------

    /** When the mix last followed had been refreshed before it was changed; null for a new one. */
    private var followedSince: Long? = null

    /** Follows a mix as far as showing its page. */
    private fun making(): MixMaking {
        val made = MutableStateFlow<MadeMix?>(null)
        return mock {
            on { this.made } doReturn made
            on { follow(any(), any(), anyOrNull()) } doAnswer { made.value = it.getArgument(0); followedSince = it.getArgument(2) }
        }
    }

    private fun buildVm(
        recipeDao: StashMixRecipeDao = mock(),
        musicRepository: MusicRepository = mock(),
        downloadNetworkPreference: com.stash.core.data.prefs.DownloadNetworkPreference = mock(),
        context: Context = mock(),
        mixGenerator: MixGenerator = mock(),
        savedStateHandle: SavedStateHandle = SavedStateHandle(),
        trackDao: TrackDao = mock(),
    ): MixBuilderViewModel = MixBuilderViewModel(
        savedStateHandle = savedStateHandle,
        recipeDao = recipeDao,
        musicRepository = musicRepository,
        downloadNetworkPreference = downloadNetworkPreference,
        mixGenerator = mixGenerator,
        trackDao = trackDao,
        making = making(),
        context = context,
    )
}
