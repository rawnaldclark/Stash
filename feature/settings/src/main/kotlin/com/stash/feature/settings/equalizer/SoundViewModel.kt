package com.stash.feature.settings.equalizer

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.stash.core.media.PlayerRepository
import com.stash.core.media.cast.BrowserOutputs
import com.stash.core.media.cast.CastConnection
import com.stash.core.media.cast.CastDevices
import com.stash.core.media.cast.WebCastRemote
import com.stash.core.media.computer.ComputerRemote
import com.stash.core.media.equalizer.BitPerfectDac
import com.stash.core.media.equalizer.EqController
import com.stash.core.media.equalizer.EqDacGate
import com.stash.core.media.equalizer.EqLooks
import com.stash.core.media.equalizer.EqMath
import com.stash.core.media.equalizer.EqState
import com.stash.core.media.equalizer.Look
import com.stash.core.media.equalizer.LoudnessController
import com.stash.core.media.equalizer.SongVolumes
import com.stash.core.media.tidal.TidalApp
import com.stash.core.model.shownTitle
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn

/** Why the volume boost, and a song's own volume, can't reach what plays now. */
sealed interface BoostOut {
    /** [device] plays the music itself: a speaker cast to, a linked browser or computer. */
    data class Elsewhere(val device: String) : BoostOut

    /** The song plays in the phone's own Tidal app. */
    data object TidalApp : BoostOut

    /** The DAC [name] is kept bit-perfect ([EqController.keepsBitPerfect]). */
    data class BitPerfect(val name: String) : BoostOut
}

/** The song that plays, for "This song": its number, its name as Now Playing shows it, and the volume it was given, in dB. */
data class SoundSong(val id: Long, val title: String, val db: Float = 0f)

/**
 * The Sound sheet as it shows: the settings, the switch as it stands where the music goes now, "Hold to compare", and
 * what stops the equalizer from reaching the sound (a cast, a DAC kept bit-perfect). The volume boost and the playing
 * song's own volume beside it, which work with the equalizer on or off, and what stops those.
 */
data class SoundUiState(
    /** The switch: the equalizer's own, or on a bit-perfect DAC that DAC's answer ([EqDacGate]). */
    val on: Boolean = false,
    val bands: List<Double> = EqState.FLAT,
    val bass: Double = 0.0,
    val treble: Double = 0.0,
    /** The look the bands are, or null (custom: no chip chosen). */
    val look: String? = EqLooks.FLAT_ID,
    val savedLooks: List<Look> = emptyList(),
    val comparing: Boolean = false,
    /** The DAC the music goes to that could play bit-perfect, or null. */
    val dac: BitPerfectDac? = null,
    /** The receiver a cast plays on, or null: the equalizer can't change a cast. */
    val castingTo: String? = null,
    /** The volume boost, in dB; 0 is off. */
    val boostDb: Float = 0f,
    /** Why the boost and the song's own volume can't reach what plays now, or null: they can. */
    val boostOut: BoostOut? = null,
    /** The song that plays, or null with nothing playing. */
    val song: SoundSong? = null,
) {
    /** Another look can be saved (at most [EqLooks.MAX_SAVED]). */
    val canSave: Boolean get() = savedLooks.size < EqLooks.MAX_SAVED

    /** The saved look the bands are now, if any: the save button says so. */
    val savedLook: Look? get() = look?.let { id -> savedLooks.firstOrNull { it.id == id } }
}

@HiltViewModel
class SoundViewModel @Inject constructor(
    private val controller: EqController,
    private val dacGate: EqDacGate,
    private val loudness: LoudnessController,
    private val songVolumes: SongVolumes,
    private val player: PlayerRepository,
    castDevices: CastDevices,
    // Tests leave these: no linked browser or computer, no Tidal app.
    browsers: BrowserOutputs? = null,
    computers: ComputerRemote? = null,
    tidalApp: TidalApp? = null,
) : ViewModel() {

    /** The device that plays instead of this phone, as Now Playing names it. */
    private val elsewhere: Flow<String?> = combine(
        browsers?.session ?: flowOf(null),
        computers?.attached ?: flowOf(null),
        castDevices.connection,
    ) { browser, computer, cast ->
        browser?.takeIf { it.link != WebCastRemote.Link.STARTING }?.name ?: computer?.name ?: (cast as? CastConnection.Connected)?.deviceName
    }

    private val boostOut: Flow<BoostOut?> = combine(
        elsewhere, tidalApp?.playing ?: flowOf(false), controller.keepsBitPerfect, dacGate.dac,
    ) { device, inTidal, kept, dac ->
        when {
            device != null -> BoostOut.Elsewhere(device)
            inTidal -> BoostOut.TidalApp
            kept && dac != null -> BoostOut.BitPerfect(dac.name)
            else -> null
        }
    }

    private val equalizer: Flow<SoundUiState> = combine(
        controller.state,
        controller.comparing,
        dacGate.dac,
        dacGate.answers,
        castDevices.connection,
    ) { s, comparing, dac, answers, cast ->
        SoundUiState(
            on = EqDacGate.plays(s.on, dac, dac?.let { answers[it.key] }),
            bands = s.bands,
            bass = s.bass,
            treble = s.treble,
            look = s.look,
            savedLooks = s.looks,
            comparing = comparing,
            dac = dac,
            castingTo = (cast as? CastConnection.Connected)?.deviceName,
        )
    }

    private val song: Flow<SoundSong?> = combine(
        // A song without a number (a search preview) has nothing to keep its volume by.
        player.playerState.map { s -> s.currentTrack?.takeIf { it.id != 0L }?.let { SoundSong(it.id, it.shownTitle) } }.distinctUntilChanged(),
        songVolumes.given,
    ) { song, volumes -> song?.copy(db = volumes.of(song.id)) }

    val uiState: StateFlow<SoundUiState> = combine(
        equalizer, loudness.state.map { it.boostDb }.distinctUntilChanged(), boostOut, song,
    ) { sheet, boost, out, song ->
        sheet.copy(boostDb = boost, boostOut = out, song = song)
    }.stateIn(viewModelScope, SharingStarted.Eagerly, SoundUiState())

    /**
     * A DAC to ask "Use the equalizer on this DAC?", or null: the music goes to a DAC that can play bit-perfect, it
     * hasn't been asked, and the equalizer would shape the sound (on, a band, Bass or Treble away from 0). With the
     * equalizer off there is nothing to choose between, so nothing is asked until it is on.
     */
    val askDac: StateFlow<BitPerfectDac?> = combine(controller.state, dacGate.dac, dacGate.answers) { s, dac, answers ->
        dac?.takeIf { it.key !in answers && !EqMath.curveIsFlat(s) }
    }.stateIn(viewModelScope, SharingStarted.Eagerly, null)

    /** The switch. On a bit-perfect DAC it is that DAC's answer (and on turns the equalizer itself on too). */
    fun setOn(on: Boolean) {
        val dac = dacGate.dac.value
        if (dac != null) {
            dacGate.answer(dac, useEqualizer = on)
            if (on) controller.setOn(true)
        } else {
            controller.setOn(on)
        }
    }

    /** Band [index] to [db] (the drag's value, snapped by the controller). An edit turns the equalizer on. */
    fun setBand(index: Int, db: Double) {
        controller.setBand(index, db)
        turnOn()
    }

    fun setBass(db: Double) {
        controller.setBass(db)
        turnOn()
    }

    fun setTreble(db: Double) {
        controller.setTreble(db)
        turnOn()
    }

    fun pickLook(id: String) {
        controller.pickLook(id)
        turnOn()
    }

    fun reset() {
        controller.reset()
        turnOn()
    }

    /** The volume boost to [db]. It isn't the equalizer's: the switch stays as it is. */
    fun setBoost(db: Float) = loudness.setBoost(db)

    /** Song [id]'s own volume to [db]. Nothing where another song has started meanwhile: a drag never lands on the next one. */
    fun setSongVolume(id: Long, db: Float) {
        player.playerState.value.currentTrack?.takeIf { it.id == id }?.let { songVolumes.set(it, db) }
    }

    /** Saves the bands as a look named [name]; false when it can't be (a blank name, or 12 saved already). */
    fun saveLook(name: String): Boolean {
        val saved = controller.saveLook(name) != null
        if (saved) turnOn()
        return saved
    }

    fun renameLook(id: String, name: String) = controller.renameLook(id, name)

    fun deleteLook(id: String) = controller.deleteLook(id)

    /** "Hold to compare": the finger is down ([held]) or up. Only while the equalizer plays: off, there is no difference. */
    fun setComparing(held: Boolean) {
        controller.setComparing(held && uiState.value.on && uiState.value.castingTo == null)
    }

    /** The answer to "Use the equalizer on this DAC?" for [dac]: "Use equalizer" ([use]) or "Keep bit-perfect". */
    fun answerDac(dac: BitPerfectDac, use: Boolean) {
        dacGate.answer(dac, useEqualizer = use)
        if (use) controller.setOn(true)
    }

    /**
     * An edit means the listener wants to hear it: the equalizer on, as the sheet's every control does. On a DAC kept
     * bit-perfect, that DAC now uses the equalizer (the line under the title says so); not asked yet, the question.
     */
    private fun turnOn() {
        controller.setOn(true)
        val dac = dacGate.dac.value ?: return
        if (dacGate.answers.value[dac.key] == false) dacGate.answer(dac, useEqualizer = true)
    }

    override fun onCleared() {
        controller.setComparing(false)
    }
}
