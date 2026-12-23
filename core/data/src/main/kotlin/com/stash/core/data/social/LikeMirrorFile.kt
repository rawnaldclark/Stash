package com.stash.core.data.social

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.preferencesDataStore
import com.stash.core.data.db.LibraryBoundStore

/**
 * The like-mirroring file: the outbox ([LikeOutbox]), the likes a service already had ([LikeOwnership]) and when Spotify's Liked
 * Songs last came in full ([SpotifyLikedSongsFetch]). Its own file, so a corrupt outbox can never take the switches in
 * `like_preferences` with it. One instance per process (DataStore's rule). It knows songs by their row numbers, so it is read and
 * written only through a [LibraryBoundStore]. What a version up to 0.9.128 left in it doesn't say its library, and counts as from
 * before any restore: on a phone that had restored by then, a heart in it could be about another song, so none is sent.
 */
internal val Context.likeMirrorDataStore: DataStore<Preferences> by preferencesDataStore(
    name = "like_mirror",
    corruptionHandler = ReplaceFileCorruptionHandler { emptyPreferences() },
)
