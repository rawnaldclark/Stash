package com.stash.core.data.weblink

/** What the screen shows (spec §2.2, §2.6, §12; sync-v1 §3.4, §3.6). One place, so the tests check the same words. */
object WebLinkCopy {
    const val NOT_A_CODE = "That's not a Stash code."
    const val USED = "This code was already used. Show a new one on your computer."
    const val EXPIRED = "This code expired. Show a new one."
    const val UNFINISHED = "Linking didn't finish. Show a new code on your computer."
    const val OFFLINE = "Can't reach Stash right now. Try again in a minute."
    const val SLOW_DOWN = "Too many tries. Wait a minute and try again."
    const val FULL = "You've linked 4 browsers and computers. Remove one first."
    const val ALREADY_LINKED = "That browser is already linked."
    const val KEY_CHANGED = "Key changed: remove it and link it again"
    const val NOT_VERIFIED = "Not verified"
    const val CANT_READ = "Can't read your other devices: link again."
    const val UPDATE_APP = "Update Stash to keep syncing."
    const val STORE_BUSY = "Can't read this phone's link right now. Try again in a moment."

    /** The service listed a device id of no device's form (review M7): nothing is sent; the web's and the computer's words. */
    const val SOMETHING_WRONG = "Something went wrong. Try again."

    /** An account's space is full (3 phones, 7 browsers and computers). */
    const val ACCOUNT_FULL = "Your Stash has all the devices it can hold. Sign one out first."

    /** A key change is due in an account's space and this phone doesn't hold the account's key. */
    const val SIGN_IN_TO_SYNC = "Sign in to your Stash on this phone to finish."

    /** "Unlink everything" on an account's space. */
    const val ACCOUNT_SPACE = "These devices belong to a Stash account. Sign out, or delete the account."

    fun unlinkedFrom(name: String) = "Unlinked from $name."

    /**
     * This phone's own "Sign out of this phone", finished after its answer was lost: said once when the link ends (review
     * C5), in the words the web and the desktop use for their own ("Signed out of this browser. Your library is still here.").
     */
    const val SIGNED_OUT_HERE = "Signed out of this phone. Your library is still here."

    /**
     * This phone's own "Delete account", whose answer was lost, once an account route confirmed the account is gone (`GET
     * /account` answered `no_account`, sync-v1 §11.5): the words the page says for it ("account_deleted").
     */
    const val ACCOUNT_DELETED = "Your account is deleted. This phone keeps its library."

    /**
     * This phone asked to delete its account, heard no answer, and its link ended before an account route could say whether the
     * deletion landed (`401 revoked` answers alike for a space that went with its account and a phone another device signed
     * out): only what is sure is said (review M3; the web's and the desktop's words, "… of this browser." / "… of this computer.").
     */
    const val DELETE_UNSURE = "Signed out of this phone. Your Stash may have been deleted."

    /**
     * This phone was in an account's space and another device ended its link there ("Sign out everywhere", "Delete account",
     * or signing this phone out): the web's and the desktop's words ("You were signed out of your Stash on this browser." /
     * "… on this computer.", and the desktop's "Your library is still here. Sign in again to sync it."), never "Unlinked
     * from" a device that did nothing.
     */
    const val SIGNED_OUT_ELSEWHERE = "You were signed out of your Stash on this phone. Your library is still here. Sign in again to sync it."
}

/** How far this phone trusts a member's key (sync-v1 §3.6). */
enum class DeviceTrust {
    /** Its label opened and its key is the pinned one (or this phone). */
    VERIFIED,

    /** Listed by the server, but no label this phone can open yet. */
    NOT_VERIFIED,

    /** Its label carries another key than the one pinned for that id: remove it and link it again. */
    KEY_CHANGED,
}

/** One device in the linked-devices list. */
data class LinkedDevice(
    val id: String,
    /** `phone` or `web`. */
    val type: String,
    /** Its label's name, or this phone's nickname for it. */
    val name: String,
    val isMe: Boolean,
    val trust: DeviceTrust,
    val lastSeenAt: Long,
)

/** What the Link Stash on the web screen shows. */
sealed interface WebLinkStatus {
    data object Loading : WebLinkStatus

    data object NotLinked : WebLinkStatus

    /** [serverTime] is the server's clock when the list was read, so "last used" ages don't depend on this phone's clock. */
    data class Linked(
        val devices: List<LinkedDevice>,
        val epoch: Int,
        val serverTime: Long,
        /** Set when the last refresh failed; the list is the last one read. */
        val problem: String? = null,
        /** The Stash name of the account this space belongs to; null for a plain link. */
        val account: String? = null,
    ) : WebLinkStatus {
        val browsers: List<LinkedDevice> get() = devices.filter { !it.isMe }
    }
}

/** The outcome of an action on the link (rename, remove, unlink everything, refresh). */
sealed interface WebLinkResult {
    data object Ok : WebLinkResult

    data class Failed(val message: String) : WebLinkResult

    /** This phone is no longer linked (revoked, or the space is gone): the local state was deleted. */
    data class Unlinked(val notice: String) : WebLinkResult
}

/** The user-facing words for a failed call. */
internal fun SyncResult.Error.userMessage(): String = when {
    status == 429 -> WebLinkCopy.SLOW_DOWN
    code == SyncErrorCode.EXPIRED -> WebLinkCopy.EXPIRED
    code == SyncErrorCode.USED -> WebLinkCopy.USED
    code == SyncErrorCode.FULL -> if (message.contains("account")) WebLinkCopy.ACCOUNT_FULL else WebLinkCopy.FULL
    code == SyncErrorCode.ACCOUNT -> WebLinkCopy.ACCOUNT_SPACE
    status >= 500 -> WebLinkCopy.OFFLINE
    else -> WebLinkCopy.UNFINISHED
}
