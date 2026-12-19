package com.stash.core.media.tidal

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.provider.MediaStore
import android.util.Log
import kotlinx.coroutines.delay

/** [TidalSession] over the Tidal app's media session. [access] is the listener the user gave notification access. */
internal class AndroidTidalSession(
    private val context: Context,
    private val access: ComponentName,
) : TidalSession {
    private val sessions = context.getSystemService(MediaSessionManager::class.java)
    private val main = Handler(Looper.getMainLooper())
    private var controller: MediaController? = null
    private var bound: ServiceConnection? = null

    override var onChange: (() -> Unit)? = null

    override val now: TidalNow?
        get() {
            val c = controller ?: return null
            val playback = c.playbackState
            val song = c.metadata
            return TidalNow(
                id = song?.getString(MediaMetadata.METADATA_KEY_MEDIA_ID),
                title = song?.getString(MediaMetadata.METADATA_KEY_TITLE),
                artist = song?.getString(MediaMetadata.METADATA_KEY_ARTIST),
                durationMs = song?.getLong(MediaMetadata.METADATA_KEY_DURATION) ?: 0L,
                state = when (playback?.state) {
                    PlaybackState.STATE_PLAYING -> TidalNow.State.PLAYING
                    PlaybackState.STATE_PAUSED -> TidalNow.State.PAUSED
                    PlaybackState.STATE_BUFFERING, PlaybackState.STATE_CONNECTING -> TidalNow.State.BUFFERING
                    else -> TidalNow.State.STOPPED
                },
                positionMs = playback?.position ?: 0L,
                positionAtMs = playback?.lastPositionUpdateTime ?: 0L,
            )
        }

    private val callback = object : MediaController.Callback() {
        override fun onPlaybackStateChanged(state: PlaybackState?) { onChange?.invoke() }
        override fun onMetadataChanged(metadata: MediaMetadata?) { onChange?.invoke() }
        override fun onSessionDestroyed() {
            controller?.unregisterCallback(this)
            controller = null
            onChange?.invoke()
        }
    }

    override suspend fun open(): Boolean {
        if (controller != null) return true
        if (find()) return true
        if (!start()) return false
        val from = SystemClock.elapsedRealtime()
        while (SystemClock.elapsedRealtime() - from < START_TIMEOUT_MS) {
            delay(100)
            if (find()) {
                Log.i(TAG, "started the Tidal app in ${SystemClock.elapsedRealtime() - from} ms")
                return true
            }
        }
        Log.w(TAG, "the Tidal app didn't start")
        return false
    }

    private fun find(): Boolean {
        val found = try {
            sessions.getActiveSessions(access).firstOrNull { it.packageName == TidalApp.PACKAGE }
        } catch (e: SecurityException) {
            Log.w(TAG, "no notification access")
            null
        } ?: return false
        controller = found
        found.registerCallback(callback, main)
        return true
    }

    /**
     * Binds the player service the Tidal app offers to media apps, which starts the app without showing it, and keeps it from
     * being closed while Stash plays through it. Stash connects as itself and asks that service for nothing.
     */
    private fun start(): Boolean {
        unbind()
        val service = context.packageManager
            .queryIntentServices(Intent(BROWSER_SERVICE).setPackage(TidalApp.PACKAGE), 0)
            .firstOrNull()?.serviceInfo ?: return false
        val connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, service: IBinder?) = Unit
            override fun onServiceDisconnected(name: ComponentName?) = Unit
        }
        val ok = try {
            context.bindService(
                Intent(BROWSER_SERVICE).setComponent(ComponentName(service.packageName, service.name)),
                connection,
                Context.BIND_AUTO_CREATE,
            )
        } catch (e: SecurityException) {
            false
        }
        bound = connection // also when refused: Android wants it unbound either way
        return ok
    }

    private fun unbind() {
        bound?.let { runCatching { context.unbindService(it) } }
        bound = null
    }

    override fun playSong(title: String, artist: String, album: String?) {
        val words = Bundle().apply {
            putString(MediaStore.EXTRA_MEDIA_FOCUS, MediaStore.Audio.Media.ENTRY_CONTENT_TYPE)
            putString(MediaStore.EXTRA_MEDIA_TITLE, title)
            putString(MediaStore.EXTRA_MEDIA_ARTIST, artist)
            if (!album.isNullOrBlank()) putString(MediaStore.EXTRA_MEDIA_ALBUM, album)
        }
        controller?.transportControls?.playFromSearch("$title $artist", words)
    }

    override fun play() { controller?.transportControls?.play() }
    override fun pause() { controller?.transportControls?.pause() }
    override fun seekTo(positionMs: Long) { controller?.transportControls?.seekTo(positionMs) }

    override fun close() {
        controller?.unregisterCallback(callback)
        controller = null
        unbind()
    }

    private companion object {
        const val TAG = "TidalApp"
        const val BROWSER_SERVICE = "android.media.browse.MediaBrowserService"
        const val START_TIMEOUT_MS = 10_000L
    }
}
