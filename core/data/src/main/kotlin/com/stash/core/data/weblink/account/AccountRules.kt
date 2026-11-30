package com.stash.core.data.weblink.account

import java.text.Normalizer

/**
 * The rules a Stash name and a password are held to on the device (design 2026-11-28 §4.1, §4.2). The server checks the
 * name's shape again and alone knows whether a name is taken or reserved (`409 taken`); the password never reaches it, so
 * these are the only checks a password gets.
 */
object AccountRules {
    const val NAME_MIN = 3
    const val NAME_MAX = 24
    const val PASSWORD_MIN = 10

    /** Upper bound on what the field takes: Argon2id hashes any length, this only keeps a paste from being megabytes. */
    const val PASSWORD_MAX = 256

    private val NAME = Regex("^[a-z0-9_]{$NAME_MIN,$NAME_MAX}$")

    /** A name as typed: lower-cased, everything outside `a-z 0-9 _` dropped, cut to 24 (what the field shows). */
    fun cleanName(typed: String): String = typed.lowercase().filter { it in 'a'..'z' || it in '0'..'9' || it == '_' }.take(NAME_MAX)

    /** `^[a-z0-9_]{3,24}$`. */
    fun isName(name: String): Boolean = NAME.matches(name)

    /** What is wrong with a password, or null when it may be used. */
    sealed interface PasswordProblem {
        /** [left] more characters are needed (code points of the NFC form, the form that is hashed). */
        data class TooShort(val left: Int) : PasswordProblem

        /** It is the Stash name. */
        data object IsTheName : PasswordProblem

        /** It is one of the commonest passwords. */
        data object TooCommon : PasswordProblem
    }

    /** The length the rule counts: code points of the NFC form. */
    fun passwordLength(password: String): Int {
        val nfc = Normalizer.normalize(password, Normalizer.Form.NFC)
        return nfc.codePointCount(0, nfc.length)
    }

    /**
     * At least 10 characters, not the Stash name, not on the embedded list of the commonest passwords. No composition
     * rules: a short sentence passes, `Password123!` does not need to.
     */
    fun checkPassword(password: String, name: String): PasswordProblem? {
        val length = passwordLength(password)
        if (length < PASSWORD_MIN) return PasswordProblem.TooShort(PASSWORD_MIN - length)
        val folded = Normalizer.normalize(password, Normalizer.Form.NFC).lowercase()
        if (name.isNotEmpty() && folded == name.lowercase()) return PasswordProblem.IsTheName
        if (isCommon(folded)) return PasswordProblem.TooCommon
        return null
    }

    /** On the list, or one character repeated (every such string is on the long lists the short one is cut from). */
    private fun isCommon(folded: String): Boolean = folded in CommonPasswords.set || folded.all { it == folded[0] }
}
