package com.stash.app.cast.dlna

import com.stash.core.media.cast.CastMedia
import com.stash.core.media.cast.CastRemote
import com.stash.core.media.cast.CastStatus
import com.stash.core.media.cast.CastStatus.IdleReason
import com.stash.core.media.cast.CastStatus.PlayerState
import java.io.IOException
import kotlin.math.roundToInt
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * One renderer, one transport instance. The main thread owns the queue of commands and all
 * observable state. Only one SOAP operation runs at a time, even across a skip or disconnect.
 */
internal class DlnaRemote(
    scope: CoroutineScope,
    private val control: DlnaControl,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val now: () -> Long = { System.nanoTime() / 1_000_000L },
    private val onLost: () -> Unit,
) : CastRemote {
    private enum class Command { LOAD, PLAYBACK, SEEK, VOLUME, MUTE, STOP }

    private val pending = linkedMapOf<Command, () -> Unit>()
    private val wake = Channel<Unit>(Channel.CONFLATED)
    private val listeners = mutableSetOf<() -> Unit>()
    private var released = false
    private var generation = 0L
    private var current: CastMedia? = null
    // A command can fail after reaching the speaker. Retain the URL to check ownership at disconnect.
    private var lastUrl: String? = null
    private var started = false
    private var startAt = 0L
    private var loadingSince: Long? = null
    private var volumeAt = 0L
    private var sample = CastStatus.EMPTY.copy(canSetVolume = false)
    private var sampledAt = 0L

    override val status: CastStatus
        get() {
            if (sample.playerState != PlayerState.PLAYING) return sample
            val elapsed = (now() - sampledAt).coerceAtLeast(0)
            val limit = sample.durationMs.takeIf { it > 0 } ?: Long.MAX_VALUE
            return sample.copy(positionMs = (sample.positionMs + elapsed).coerceAtMost(limit))
        }

    override fun addListener(listener: () -> Unit) { listeners.add(listener) }
    override fun removeListener(listener: () -> Unit) { listeners.remove(listener) }

    private fun publish(next: CastStatus) {
        sample = next
        sampledAt = now()
        listeners.toList().forEach { it() }
    }

    private fun enqueue(key: Command, action: () -> Unit) {
        if (released) return
        // A dragged slider or a scrub must not leave seconds of obsolete commands on the wire.
        pending[key] = action
        wake.trySend(Unit)
    }

    init {
        scope.launch {
            var failures = 0
            while (isActive) {
                val key = pending.keys.firstOrNull()
                val action = key?.let { pending.remove(it) }
                if (action == null && released) break
                val version = generation
                try {
                    if (action != null) {
                        withContext(io) { action() }
                        if (key == Command.VOLUME || key == Command.MUTE) volumeAt = 0L
                    } else if (current != null) {
                        refresh(version)
                        failures = 0
                        if (!released && pending.isEmpty()) withTimeoutOrNull(1_000) { wake.receive() }
                    } else {
                        wake.receive()
                    }
                } catch (_: IOException) {
                    if (released || generation != version) continue
                    when (key) {
                        Command.VOLUME, Command.MUTE -> publish(status.copy(canSetVolume = false))
                        Command.SEEK -> Unit // REL_TIME is optional. The next sample restores the actual position.
                        null -> {
                            if (++failures >= 3) {
                                lost()
                            } else {
                                withTimeoutOrNull(1_000) { wake.receive() }
                            }
                        }
                        else -> finish(IdleReason.ERROR)
                    }
                }
            }
        }
    }

    override fun load(media: CastMedia, startPositionMs: Long, autoplay: Boolean) {
        if (released) return
        generation++
        pending.clear()
        current = media
        lastUrl = media.url
        started = false
        startAt = startPositionMs.coerceAtLeast(0)
        loadingSince = if (autoplay) now() else null
        enqueue(Command.LOAD) { control.load(media) }
        // A skip or disconnect during SetAVTransportURI removes this pending Play.
        if (autoplay) enqueue(Command.PLAYBACK, control::play)
        publish(sample.copy(
            playerState = PlayerState.LOADING, idleReason = IdleReason.NONE, contentId = media.contentId,
            positionMs = startAt, durationMs = media.durationMs,
        ))
    }

    // SetNextAVTransportURI is optional. FINISHED and playNext=false use CastSessionPlayer's
    // normal single-item path, including shuffle, repeat and edits made while this track plays.
    override fun setNext(media: CastMedia?) = Unit
    override fun playNext() = false

    override fun play() {
        loadingSince = now()
        enqueue(Command.PLAYBACK, control::play)
    }

    override fun pause() = enqueue(Command.PLAYBACK, control::pause)

    override fun seekTo(positionMs: Long) {
        if (!started) {
            startAt = positionMs
            publish(status.copy(positionMs = positionMs))
        } else {
            enqueue(Command.SEEK) { control.seek(positionMs) }
        }
    }

    override fun setVolume(level: Float) {
        if (sample.canSetVolume && level.isFinite()) enqueue(Command.VOLUME) { control.setVolume((level * 100).roundToInt()) }
    }

    override fun setMuted(muted: Boolean) {
        if (sample.canSetVolume) enqueue(Command.MUTE) { control.setMuted(muted) }
    }

    override fun stop() {
        val url = lastUrl ?: return
        generation++
        pending.clear()
        current = null
        lastUrl = null
        enqueue(Command.STOP) {
            // Another controller may have taken over since our last sample.
            val info = control.read()
            if (info.url == url && info.state != "STOPPED") control.stop()
        }
        publish(status.copy(playerState = PlayerState.IDLE, idleReason = IdleReason.CANCELLED, contentId = null))
    }

    fun release() {
        if (released) return
        listeners.clear()
        stop()
        released = true
        wake.trySend(Unit)
    }

    private fun lost() {
        current = null
        lastUrl = null
        pending.clear()
        released = true
        onLost()
    }

    private fun finish(reason: IdleReason) {
        current = null
        if (reason != IdleReason.ERROR) lastUrl = null
        pending.clear()
        publish(status.copy(playerState = PlayerState.IDLE, idleReason = reason))
    }

    private suspend fun refresh(version: Long) {
        val media = current ?: return
        val info = withContext(io) { control.read() }
        if (released || version != generation || pending.isNotEmpty()) return
        if (info.url != null && info.url != media.url && (started || info.state == "PLAYING")) return lost()
        val previous = status
        val duration = info.durationMs ?: previous.durationMs
        val state = when (info.state) {
            "ERROR_OCCURRED" -> return finish(IdleReason.ERROR)
            "PLAYING" -> PlayerState.PLAYING
            "PAUSED_PLAYBACK" -> PlayerState.PAUSED
            "STOPPED", "NO_MEDIA_PRESENT" -> {
                if (started) {
                    // Renderers often reset RelTime to zero at EOF. An early Stop is not a skip.
                    val atEnd = duration > 0 && maxOf(previous.positionMs, info.positionMs ?: 0L) + 2_000 >= duration
                    return finish(if (atEnd) IdleReason.FINISHED else IdleReason.CANCELLED)
                }
                if (loadingSince == null) PlayerState.PAUSED else PlayerState.BUFFERING
            }
            else -> PlayerState.BUFFERING
        }
        if (state == PlayerState.BUFFERING) {
            val since = loadingSince ?: now().also { loadingSince = it }
            if (now() - since > 20_000) return finish(IdleReason.ERROR)
        } else if (state == PlayerState.PLAYING || info.state == "PAUSED_PLAYBACK") {
            loadingSince = null
            started = true
            if (startAt > 0) {
                val target = startAt
                startAt = 0L
                enqueue(Command.SEEK) { control.seek(target) }
                return
            }
        }
        publish(previous.copy(
            playerState = state,
            positionMs = if (started) info.positionMs ?: previous.positionMs else startAt,
            durationMs = duration,
        ))
        if (current !== media || released || now() < volumeAt || pending.isNotEmpty()) return
        volumeAt = now() + 5_000
        val volume = try { withContext(io) { control.volume() } } catch (_: IOException) { null }
        if (!released && current === media && volume != null && pending.isEmpty()) {
            publish(status.copy(volume = volume.level, muted = volume.muted, canSetVolume = true))
        }
    }
}
