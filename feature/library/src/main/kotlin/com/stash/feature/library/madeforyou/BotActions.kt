package com.stash.feature.library.madeforyou

import com.stash.core.data.madeforyou.Pick

/** What can be done on Stash Bot's screens. [BotSession] does it; a preview does nothing. */
interface BotActions {
    // The ask
    fun setAsk(text: String)
    fun fewer()
    fun more()
    fun setBalance(balance: Balance)
    fun toggleLeaveOut(artist: String)
    fun openPicker()
    fun closePicker()
    fun setTab(tab: Int)
    fun setQuery(text: String)
    fun toggle(source: Source)

    /** Makes a playlist from what is on the ask screen; with [surprise] what was typed and picked is left out. */
    fun make(surprise: Boolean = false)

    // The making, and the playlist
    fun openPlaylist()
    fun setDraft(text: String)
    fun change(text: String)
    fun undo()

    /** Takes [pick] out. With [stay], for TalkBack, whoever is on its button stays there: the song after it moves onto its row. */
    fun drop(pick: Pick, stay: Boolean = false)
    fun swap(pick: Pick)
    fun play(from: Pick? = null, shuffled: Boolean = false)
    fun keep()
    fun askDelete()
    fun openMenu(pick: Pick)

    // Whether it is on, and who may use it
    fun askToTurnOn()
    fun turnOn()
    fun openClaim()
    fun signInAsSupporter()
    fun setEmail(text: String)
    fun setCode(text: String)
    fun sendCode()
    fun verifyCode()
    fun leaveOffer()
    fun closeClaim()
    fun dismissMessage()
    fun backToAsk()
}
