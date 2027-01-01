package com.stash.data.download.lossless.soulseek

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.stash.core.auth.crypto.LoginSeal
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map

private val Context.soulseekDataStore: DataStore<Preferences> by preferencesDataStore("soulseek_login")

data class SoulseekAccountState(val username: String?)

/** The user's own Soulseek login, sealed like every other login Stash keeps. */
@Singleton
class SoulseekCredentialStore @Inject constructor(
    @ApplicationContext private val context: Context,
    private val seal: LoginSeal,
) {
    private val usernameKey = stringPreferencesKey("soulseek_username")
    private val passwordKey = stringPreferencesKey("soulseek_password")

    val state: Flow<SoulseekAccountState> = context.soulseekDataStore.data.map {
        SoulseekAccountState(username = it[usernameKey])
    }

    /** Signed in. The on/off switch is the play order's, as for Tidal. */
    suspend fun isUsable(): Boolean = state.first().username != null

    suspend fun load(): Pair<String, String>? {
        val saved = context.soulseekDataStore.data.first()
        val user = saved[usernameKey] ?: return null
        val password = seal.openOrNull(saved[passwordKey]) ?: return null
        return user to password
    }

    suspend fun save(username: String, password: String) {
        val sealed = seal.seal(password)
        context.soulseekDataStore.edit {
            it[usernameKey] = username
            it[passwordKey] = sealed
        }
    }

    suspend fun clear() {
        context.soulseekDataStore.edit { it.clear() }
    }
}
