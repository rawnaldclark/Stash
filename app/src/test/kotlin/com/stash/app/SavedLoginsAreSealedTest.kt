package com.stash.app

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Every login Stash saves is sealed (README: "your logins stay encrypted on your phone"). Qobuz, Last.fm, ListenBrainz and
 * three passes once were not, and nothing said so. This reads the sources: a file that declares a saved preference named like
 * a login must seal it, or be listed here with the reason it is not one.
 */
class SavedLoginsAreSealedTest {

    private val notLogins = mapOf(
        "LosslessSourcePreferences.kt" to "keys of removed sources, only ever deleted, and the old own-server token that OwnTidalServerMigration moves into the sealed add-on store",
        "AddonIndexFetcher.kt" to "a public key, in debug builds",
    )

    @Test fun `a saved preference named like a login is sealed`() {
        val root = generateSequence(File("").absoluteFile) { it.parentFile }.first { File(it, "settings.gradle.kts").exists() }
        val named = Regex("""(string|byteArray)PreferencesKey\(\s*"[^"]*(token|secret|session|password|passwd|cookie|credential|email|pubkey|_key|"pass|opus_pass")[^"]*"?""", RegexOption.IGNORE_CASE)
        val sources = listOf("app", "core", "data", "feature").flatMap { top ->
            File(root, top).walkTopDown()
                .onEnter { it.name != "build" && it.name != "test" && it.name != "androidTest" }
                .filter { it.extension == "kt" }
        }
        assertTrue("sources found from $root", sources.size > 500)
        val holders = sources.filter { named.containsMatchIn(it.readText()) }
        val readable = holders.filterNot { f -> f.readText().let { "LoginSeal" in it || "TinkEncryptionManager" in it } }
        assertEquals("saved readable; seal them with LoginSeal", notLogins.keys, readable.map { it.name }.toSet())
        // The rule sees the ones it was written for.
        for (known in listOf("QbdlxCredentialStore.kt", "LastFmSessionPreference.kt", "ListenBrainzPreference.kt", "CommunityKeyStore.kt", "SupporterRepository.kt")) {
            assertTrue("$known is looked at", holders.any { it.name == known })
        }
    }
}
