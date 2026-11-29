package com.stash.feature.settings.account

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.stash.core.data.repository.MusicRepository
import com.stash.core.data.weblink.WebLinkConfig
import com.stash.core.data.weblink.account.AccountCrypto
import com.stash.core.data.weblink.account.AccountProblem
import com.stash.core.data.weblink.account.AccountRepository
import com.stash.core.data.weblink.account.AccountResult
import com.stash.core.data.weblink.account.AccountRules
import com.stash.core.data.weblink.account.AccountState
import com.stash.core.data.weblink.account.LocalAccount
import com.stash.core.data.weblink.mirror.FirstMergeChoice
import com.stash.core.data.weblink.mirror.LikesQuestion
import com.stash.core.data.weblink.mirror.MirrorEngine
import com.stash.core.data.weblink.mirror.MirrorStatus
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

/** The screens of the account flow (mockups `Main.dc.html`, `SignIn.dc.html`). */
enum class AccountScreen {
    WELCOME, NAME, PASSWORD, SHARE, CODE, DONE,
    SIGN_IN, OPENING, LIKES, WELCOME_BACK,
    NEW_PASSWORD, NEW_CODE,
}

/** Where the flow starts ([AccountFlowScreen]'s route argument). */
object AccountStart {
    const val WELCOME = "welcome"
    const val CREATE = "create"
    const val SIGN_IN = "signin"

    /** The sign-up's steps still owed on this phone (the listening choice, then the recovery code). */
    const val SETUP = "setup"

    /**
     * A new password, from the account page or its "Set a new password" notice. Where to start only: the screen lock's pass
     * is never part of the route (a route is restored from saved state hours later); it is [ScreenLockPass], checked again
     * at the action ([needsScreenLock]).
     */
    const val PASSWORD = "password"

    /** "Sign out everywhere" (or finishing one whose answer never came). The screen lock as for [PASSWORD]. */
    const val EVERYWHERE = "everywhere"
    const val NEW_CODE = "code"
    const val LIKES = "likes"
}

/** Why the "new password" screen is showing. */
enum class NewPasswordFor { AFTER_CODE, CHANGE, EVERYWHERE }

/**
 * The account flow's state: which screen, what was typed, what is busy, what went wrong. The text of every field is plain
 * Compose state set in `onValueChange` (never round-tripped through a flow: typing would drop characters). The service is
 * [AccountRepository]; the likes question is the mirror's ([MirrorEngine.status]).
 */
@HiltViewModel
class AccountFlowViewModel @Inject constructor(
    private val accounts: AccountRepository,
    private val engine: MirrorEngine,
    music: MusicRepository,
    config: WebLinkConfig,
    savedState: SavedStateHandle,
) : ViewModel() {
    /** Off in release builds: the flow then shows nothing and calls nothing. */
    val enabled: Boolean = config.accounts

    private val start: String = savedState.get<String>(ARG_START) ?: AccountStart.WELCOME

    var screen by mutableStateOf(
        when (start) {
            AccountStart.CREATE -> AccountScreen.NAME
            AccountStart.SIGN_IN -> AccountScreen.SIGN_IN
            AccountStart.PASSWORD, AccountStart.EVERYWHERE -> AccountScreen.NEW_PASSWORD
            AccountStart.NEW_CODE -> AccountScreen.NEW_CODE
            AccountStart.LIKES -> AccountScreen.LIKES
            AccountStart.SETUP -> AccountScreen.SHARE
            else -> AccountScreen.WELCOME
        },
    )
        private set

    var name by mutableStateOf("")
        private set
    var password by mutableStateOf("")
        private set
    var code by mutableStateOf("")
        private set
    var useCode by mutableStateOf(false)
        private set

    /** The name the server refused as taken: the name screen says so until the listener types another. */
    var takenName by mutableStateOf<String?>(null)
        private set

    /** The taken name may be an account this phone made a moment ago (its answer was lost): the name screen offers to sign in. */
    var takenMaybeMine by mutableStateOf(false)
        private set

    /** The new recovery code is being shown after "sign out everywhere" went through (the old one no longer works). */
    var afterEverywhere by mutableStateOf(false)
        private set

    /** The listening choice: null until the listener picks one. Nothing is ever pre-selected. */
    var sharing by mutableStateOf<Boolean?>(null)
        private set

    /** The recovery code being shown (made on this phone, saved to the account only when the listener goes on). */
    var recoveryCode by mutableStateOf(AccountCrypto.newRecoveryCode())
        private set

    /** "Skip for now" was pressed once: the warning shows and the link reads "Skip anyway". */
    var skipAsked by mutableStateOf(false)
        private set

    var merge by mutableStateOf(FirstMergeChoice.COMBINE)
        private set

    var busy by mutableStateOf(false)
        private set

    var problem by mutableStateOf<AccountProblem?>(null)
        private set

    /** The flow is over: the screen closes. [SEE_YOUR_STASH]: and Your Stash opens. */
    var finished by mutableStateOf<Finished?>(null)
        private set

    enum class Finished { CLOSE, SEE_YOUR_STASH, PASSWORD_CHANGED, SIGNED_OUT_EVERYWHERE }

    var newPasswordFor by mutableStateOf(if (start == AccountStart.EVERYWHERE) NewPasswordFor.EVERYWHERE else NewPasswordFor.CHANGE)
        private set

    /** This flow's action needs a fresh screen-lock pass ([needsScreenLock]): a new password from the page, sign out everywhere. */
    private val lockGuarded: Boolean = needsScreenLock(start)

    /** The prompt's words: which of the two actions it unlocks. */
    val lockForEverywhere: Boolean = start == AccountStart.EVERYWHERE

    /**
     * The screen lock is to be asked for now: [LockAsk.ENTRY] before the screen is used (no fresh pass on arrival: a screen
     * restored later, a notice row), [LockAsk.ACTION] when the pass went stale before the button was pressed. The screen
     * shows the prompt and answers [lockPassed] or [lockRefused]. Null: nothing to ask.
     */
    var lockAsk by mutableStateOf(if (lockGuarded && !ScreenLockPass.fresh) LockAsk.ENTRY else null)
        private set

    enum class LockAsk { ENTRY, ACTION }

    /** The Stash name to show on the later screens (the account's, once there is one). */
    val shownName: String get() = (state.value as? AccountState.SignedIn)?.name ?: name

    val state: StateFlow<AccountState> = accounts.state
    val mirror: StateFlow<MirrorStatus> = engine.status

    /**
     * The listener's own covers, most-played albums first: a local file where there is one, else the cover's address.
     * Empty until read, and for an empty library: the screens then draw the theme's gradients.
     */
    val covers: StateFlow<List<String>> = music.getAllAlbums()
        .map { albums -> albums.mapNotNull { it.artPath?.takeIf(String::isNotBlank) ?: it.artUrl?.takeIf(String::isNotBlank) }.distinct().take(MAX_COVERS) }
        .catch { emit(emptyList()) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    private var job: Job? = null

    init {
        viewModelScope.launch {
            accounts.load()
            val s = accounts.state.value
            if (start == AccountStart.SETUP && s is AccountState.SignedIn) {
                screen = if (s.setup == LocalAccount.SETUP_RECOVERY) AccountScreen.CODE else AccountScreen.SHARE
                sharing = s.sharing
            }
            if (start == AccountStart.PASSWORD && s is AccountState.SignedIn && s.mustSetPassword) newPasswordFor = NewPasswordFor.AFTER_CODE
            // Signing in from the member card (added by a code, or an old key): the account's name is already known here.
            if (start == AccountStart.SIGN_IN && s is AccountState.Member && name.isEmpty()) name = s.name
        }
    }

    // -------------------------------------------------------------------------------------------- typing

    fun typeName(text: String) {
        name = AccountRules.cleanName(text)
        problem = null
        if (name != takenName) takenMaybeMine = false
    }

    fun typePassword(text: String) {
        password = text.take(AccountRules.PASSWORD_MAX)
        problem = null
    }

    fun typeCode(text: String) {
        code = text.uppercase().take(CODE_FIELD_MAX)
        problem = null
    }

    fun swapSecret() {
        useCode = !useCode
        problem = null
    }

    fun pickSharing(on: Boolean) {
        sharing = on
    }

    fun pickMerge(choice: FirstMergeChoice) {
        merge = choice
    }

    fun problemShown() {
        problem = null
    }

    // -------------------------------------------------------------------------------------------- what each screen checks

    val nameOk: Boolean get() = AccountRules.isName(name) && name != takenName

    /** What is wrong with the password as typed, against the name it would belong to. */
    fun passwordProblem(): AccountRules.PasswordProblem? = AccountRules.checkPassword(password, shownName)

    val signInReady: Boolean
        get() = name.length >= AccountRules.NAME_MIN && (if (useCode) AccountCrypto.cleanRecoveryCode(code) != null else password.isNotEmpty())

    // -------------------------------------------------------------------------------------------- moving

    fun go(to: AccountScreen) {
        if (busy) return
        problem = null
        skipAsked = false
        // Leaving a password screen backwards forgets what was typed there.
        if (to == AccountScreen.WELCOME || to == AccountScreen.SIGN_IN) password = ""
        if (to == AccountScreen.SHARE && passwordProblem() != null && state.value !is AccountState.SignedIn) return
        screen = to
    }

    fun close() {
        if (!busy) finished = Finished.CLOSE
    }

    fun seeYourStash() {
        finished = Finished.SEE_YOUR_STASH
    }

    private fun run(block: suspend () -> Unit) {
        if (busy) return
        busy = true
        problem = null
        job = viewModelScope.launch {
            try {
                block()
            } finally {
                busy = false
            }
        }
    }

    /**
     * Step 3's Continue, with a choice made: the account is made here, with the choice in it (as the web does, sync-v1
     * §11.5), so a taken name is found before the recovery code is ever shown. Signed in already (a sign-up that stopped
     * before its code, or the page's switch): only the choice is saved.
     */
    fun saveSharing() {
        val on = sharing ?: return
        if (state.value is AccountState.SignedIn) {
            run {
                when (val r = accounts.setSharing(on)) {
                    AccountResult.Ok -> {
                        recoveryCode = AccountCrypto.newRecoveryCode()
                        screen = AccountScreen.CODE
                    }
                    is AccountResult.Failed -> problem = r.problem
                }
            }
            return
        }
        if (!nameOk || passwordProblem() != null) return
        run {
            when (val r = accounts.create(name, password, on)) {
                AccountResult.Ok -> {
                    password = ""
                    recoveryCode = AccountCrypto.newRecoveryCode()
                    screen = AccountScreen.CODE
                    // The first run turns everything on for this account's space; it needn't hold the next step up.
                    viewModelScope.launch { accounts.firstSync() }
                }
                is AccountResult.Failed -> if (r.problem == AccountProblem.Taken || r.problem == AccountProblem.TakenMaybeYours) {
                    takenName = name
                    // An earlier try for this name went unanswered: it is probably this listener's own account by now.
                    takenMaybeMine = r.problem == AccountProblem.TakenMaybeYours
                    screen = AccountScreen.NAME
                } else {
                    problem = r.problem
                }
            }
        }
    }

    /** "I've saved it": the code on the card becomes the account's recovery code. */
    fun saveCode() = run {
        when (val r = accounts.saveRecoveryCode(recoveryCode)) {
            AccountResult.Ok -> when {
                afterEverywhere -> finished = Finished.SIGNED_OUT_EVERYWHERE
                start == AccountStart.NEW_CODE -> finished = Finished.CLOSE
                else -> screen = AccountScreen.DONE
            }
            is AccountResult.Failed -> problem = r.problem
        }
    }

    /** "Skip for now" warns first; "Skip anyway" goes on with no code. */
    fun skipCode() {
        if (!skipAsked) {
            skipAsked = true
            return
        }
        run {
            accounts.skipRecoveryCode()
            if (afterEverywhere) finished = Finished.SIGNED_OUT_EVERYWHERE else screen = AccountScreen.DONE
        }
    }

    /**
     * Leaves "Opening your Stash": the sign-in stops waiting at once (a slow Argon2id run is left to end by itself and its
     * answer dropped). Nothing was joined unless the join had already landed, in which case Your Stash shows it.
     */
    fun cancelOpening() {
        job?.cancel()
        job = null
        busy = false
        if (screen == AccountScreen.OPENING) screen = AccountScreen.SIGN_IN
    }

    override fun onCleared() {
        // The flow is gone: what was typed and the sign-up's draft (its proof, vault and new key) go with it.
        password = ""
        code = ""
        accounts.forgetDraft()
    }

    fun signIn() {
        if (!signInReady) return
        screen = AccountScreen.OPENING
        run {
            when (val r = accounts.signIn(name, if (useCode) code else password, useCode)) {
                AccountResult.Ok -> {
                    password = ""
                    code = ""
                    val s = accounts.state.value as? AccountState.SignedIn
                    if (s?.mustSetPassword == true) {
                        newPasswordFor = NewPasswordFor.AFTER_CODE
                        screen = AccountScreen.NEW_PASSWORD
                    } else {
                        afterSignIn()
                    }
                }
                is AccountResult.Failed -> {
                    problem = r.problem
                    screen = AccountScreen.SIGN_IN
                }
            }
        }
    }

    /** The first merge: plays and playlists combine; likes ask only when both sides hold different ones. */
    private suspend fun afterSignIn() {
        screen = AccountScreen.OPENING
        accounts.firstSync()
        screen = if (engine.status.value.question != null) AccountScreen.LIKES else AccountScreen.WELCOME_BACK
    }

    /** The likes question's Continue. */
    fun answerLikes(shown: LikesQuestion?) = run {
        if (shown != null) engine.answer(merge, shown)
        if (start == AccountStart.LIKES) finished = Finished.CLOSE else screen = AccountScreen.WELCOME_BACK
    }

    /** The screen lock was passed: the pass is recorded, and an action that waited for it goes on. */
    fun lockPassed() {
        val asked = lockAsk ?: return
        lockAsk = null
        ScreenLockPass.grant()
        if (asked == LockAsk.ACTION) setNewPassword()
    }

    /** The screen lock was refused (backed out of, or it couldn't be shown): the flow closes, nothing was sent. */
    fun lockRefused() {
        if (lockAsk == null) return
        lockAsk = null
        password = ""
        finished = Finished.CLOSE
    }

    /** The "new password" screen's button. */
    fun setNewPassword() {
        if (passwordProblem() != null || busy) return
        // Checked here, at the action, not when the screen opened: the pass may have gone stale while the listener typed.
        if (lockGuarded && !ScreenLockPass.fresh) {
            lockAsk = LockAsk.ACTION
            return
        }
        if (newPasswordFor == NewPasswordFor.EVERYWHERE) {
            // Sent with no recovery code: the old one stops working, and a new one is shown next and registered only
            // once the listener says it is saved.
            run {
                when (val r = accounts.signOutEverywhere(password)) {
                    AccountResult.Ok -> {
                        if (lockGuarded) ScreenLockPass.spend()
                        password = ""
                        recoveryCode = AccountCrypto.newRecoveryCode()
                        skipAsked = false
                        afterEverywhere = true
                        screen = AccountScreen.NEW_CODE
                    }
                    is AccountResult.Failed -> problem = r.problem
                }
            }
            return
        }
        run {
            when (val r = accounts.setPassword(password)) {
                AccountResult.Ok -> {
                    if (lockGuarded) ScreenLockPass.spend()
                    password = ""
                    if (newPasswordFor == NewPasswordFor.AFTER_CODE && start != AccountStart.PASSWORD) afterSignIn() else finished = Finished.PASSWORD_CHANGED
                }
                is AccountResult.Failed -> problem = r.problem
            }
        }
    }

    /** Leaving the new code's screen after "sign out everywhere": it is done either way, only the code is not registered. */
    fun leaveAfterEverywhere() {
        if (!busy) finished = Finished.SIGNED_OUT_EVERYWHERE
    }

    companion object {
        /** The route's argument: where the flow starts ([AccountStart]). */
        const val ARG_START = "start"
        private const val MAX_COVERS = 48

        /** 24 characters and the dashes and spaces someone may type between the groups. */
        private const val CODE_FIELD_MAX = 34
    }
}
