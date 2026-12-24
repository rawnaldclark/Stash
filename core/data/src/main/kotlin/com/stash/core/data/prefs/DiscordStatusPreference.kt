package com.stash.core.data.prefs

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import javax.inject.Inject
import javax.inject.Singleton

/** Dedicated DataStore for how the Discord status reads (a settings backup carries it; the login is elsewhere). */
private val Context.discordStatusDataStore: DataStore<Preferences> by preferencesDataStore(
    name = "discord_status_preference",
    corruptionHandler = ReplaceFileCorruptionHandler { emptyPreferences() },
)

/** The word a Discord status opens with: "Listening to ..." or "Playing ...". */
enum class DiscordStatusVerb { LISTENING, PLAYING }

/** What follows it in the short status friends see in the member list. */
enum class DiscordStatusLine { TITLE, SONG, ARTIST }

/**
 * How the Discord status reads. The defaults are how it read before there was a choice: "Listening to Stash".
 *
 * @property title The profile card's top line in the listener's own words; empty means "Stash".
 */
data class DiscordStatusOptions(
    val verb: DiscordStatusVerb = DiscordStatusVerb.LISTENING,
    val line: DiscordStatusLine = DiscordStatusLine.TITLE,
    val title: String = "",
)

/** Settings > Accounts & Sync > Discord: how the status reads while a song plays. */
@Singleton
class DiscordStatusPreference @Inject constructor(
    @ApplicationContext private val context: Context,
) {
    private val verbKey = stringPreferencesKey("verb")
    private val lineKey = stringPreferencesKey("line")
    private val titleKey = stringPreferencesKey("title")

    val options: Flow<DiscordStatusOptions> = context.discordStatusDataStore.data.map { prefs ->
        DiscordStatusOptions(
            verb = DiscordStatusVerb.entries.firstOrNull { it.name == prefs[verbKey] } ?: DiscordStatusVerb.LISTENING,
            line = DiscordStatusLine.entries.firstOrNull { it.name == prefs[lineKey] } ?: DiscordStatusLine.TITLE,
            title = cleanTitle(prefs[titleKey].orEmpty()),
        )
    }.distinctUntilChanged()

    suspend fun setVerb(value: DiscordStatusVerb) {
        context.discordStatusDataStore.edit { it[verbKey] = value.name }
    }

    suspend fun setLine(value: DiscordStatusLine) {
        context.discordStatusDataStore.edit { it[lineKey] = value.name }
    }

    /** Stores the title as Discord takes it ([cleanTitle]); an empty one goes back to "Stash". */
    suspend fun setTitle(value: String) {
        context.discordStatusDataStore.edit { it[titleKey] = cleanTitle(value) }
    }

    companion object {
        /** The longest activity name Discord takes. */
        const val TITLE_MAX = 128

        /** One line without stray spaces, cut to [TITLE_MAX] (never through the middle of an emoji's two halves). */
        fun cleanTitle(value: String): String {
            val cut = value.replace(Regex("\\s+"), " ").trim().take(TITLE_MAX)
            return (if (cut.lastOrNull()?.isHighSurrogate() == true) cut.dropLast(1) else cut).trimEnd()
        }
    }
}
