package com.stash.feature.nowplaying

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.stash.core.data.prefs.LyricsPreference
import com.stash.data.lyrics.translate.LyricsTranslation
import com.stash.data.lyrics.translate.LyricsTranslator
import com.stash.feature.nowplaying.ui.LyricsViewState
import com.stash.feature.nowplaying.ui.lyricsBodyFor
import com.stash.feature.nowplaying.ui.lyricsCopyBlocked
import com.stash.feature.nowplaying.ui.lyricsHaveText
import com.stash.feature.nowplaying.ui.lyricsRowAt
import com.stash.feature.nowplaying.ui.lyricsRows
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import java.util.Locale
import javax.inject.Inject

/**
 * The translation under Now Playing's lyrics. [show] says what the lyrics page shows (null while it is closed); with
 * "Translate lyrics" on, [translation] follows how far those lyrics are. Nothing is fetched until [download].
 */
@HiltViewModel
class LyricsTranslationViewModel @Inject constructor(
    private val translator: LyricsTranslator,
    private val preference: LyricsPreference,
) : ViewModel() {
    /** [keep] false where the lyrics' provider lets Stash hold on to nothing of them. */
    private data class Page(val lines: List<String>, val keep: Boolean)

    private val page = MutableStateFlow<Page?>(null)

    /** Which of the page's lines is being sung now: the translating starts there. */
    @Volatile private var sung: () -> Int = { 0 }

    /** False on phones that can't translate: the menu then says nothing about it. */
    val available: StateFlow<Boolean> = translator.available.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), false)

    val on: StateFlow<Boolean> = preference.translateLyrics.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), false)

    /** The languages the lyrics can be in, for the reader to say which. */
    val sources: StateFlow<List<String>> = flow { emit(translator.sources()) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    @OptIn(ExperimentalCoroutinesApi::class)
    val translation: StateFlow<LyricsTranslation> = combine(
        page,
        preference.translateLyrics,
        preference.translateInto.map { it ?: translator.targetFor(Locale.getDefault()) },
        translator.available,
    ) { page, on, into, available -> if (page != null && on && available) page to into else null }
        .distinctUntilChanged()
        .flatMapLatest { asked ->
            if (asked == null) flowOf(LyricsTranslation.None)
            // Another song starts with nothing under its lines.
            else flow<LyricsTranslation> { emit(LyricsTranslation.None); translator.translate(asked.first.lines, asked.second, asked.first.keep) { sung() }.collect { emit(it) } }
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(2_000), LyricsTranslation.None)

    private val _justAsked = MutableStateFlow(false)

    /** The switch was turned on just now: what stands in the way (a download, an unknown language) is asked at once. */
    val justAsked: StateFlow<Boolean> = _justAsked

    /** [positionMs] is where the lyrics are, their offset included. */
    fun show(state: LyricsViewState?, positionMs: () -> Long) {
        if (state == null || !lyricsHaveText(state)) {
            page.value = null
            sung = { 0 }
            return
        }
        val body = lyricsBodyFor(state)
        sung = { lyricsRowAt(body, positionMs()) }
        page.value = Page(lyricsRows(body), keep = !lyricsCopyBlocked(state))
    }

    fun turn(on: Boolean) {
        _justAsked.value = on
        viewModelScope.launch { preference.setTranslateLyrics(on) }
    }

    fun answered() {
        _justAsked.value = false
    }

    fun download(from: String, to: String) = translator.download(from, to)

    fun cancelDownload(from: String, to: String) = translator.cancelDownload(from, to)

    fun retry(failed: LyricsTranslation.Failed) = translator.retry(failed)

    /** The reader says which language these lyrics are in. */
    fun choose(from: String) {
        val lines = page.value?.lines ?: return
        _justAsked.value = true
        translator.choose(lines, from)
    }
}
