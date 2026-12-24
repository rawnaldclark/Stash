package com.stash.core.data.discord

import com.stash.core.auth.TokenManager
import com.stash.core.auth.model.AuthState
import com.stash.core.auth.model.UserInfo
import com.stash.core.data.prefs.DiscordStatusLine
import com.stash.core.data.prefs.DiscordStatusOptions
import com.stash.core.data.prefs.DiscordStatusPreference
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/** [DiscordRpcCoordinator] against canned Discord answers: when a changed option reaches the profile. */
class DiscordRpcCoordinatorTest {

    /** The body of every presence sent, in order. */
    private val sent = LinkedBlockingQueue<String>()
    private val options = MutableStateFlow(DiscordStatusOptions())

    private val http = OkHttpClient.Builder().addInterceptor { chain ->
        val path = chain.request().url.encodedPath
        val answer = when {
            path.endsWith("/oauth2/authorize") -> """{"location":"https://example.invalid/?code=abc&state=undefined"}"""
            path.endsWith("/oauth2/token") -> """{"access_token":"access"}"""
            path.endsWith("/headless-sessions") -> {
                sent += Buffer().also { chain.request().body!!.writeTo(it) }.readUtf8()
                """{"token":"activity"}"""
            }
            else -> "{}"
        }
        Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("canned")
            .body(answer.toResponseBody("application/json".toMediaType())).build()
    }.build()

    private fun connected(): DiscordRpcCoordinator {
        val tokens = mockk<TokenManager>(relaxed = true)
        every { tokens.discordAuthState } returns MutableStateFlow(AuthState.Connected(UserInfo("1", "Listener")))
        coEvery { tokens.getDiscordUserToken() } returns "user-token"
        val preference = mockk<DiscordStatusPreference>()
        every { preference.options } returns options
        val coordinator = DiscordRpcCoordinator(tokens, preference)
        coordinator.http = this.http
        coordinator.start()
        return coordinator
    }

    private fun DiscordRpcCoordinator.play(isPlaying: Boolean = true) =
        updateNowPlaying("Song", "Artist", "Album", null, positionMs = 0, durationMs = 60_000, isPlaying = isPlaying)

    /** Starts the song again until the login (on its own thread) is ready to show it. */
    private fun DiscordRpcCoordinator.playUntilShown(): String {
        repeat(5) {
            play()
            sent.poll(3, TimeUnit.SECONDS)?.let { return it }
        }
        error("the song never reached Discord")
    }

    @Test
    fun `an option changed while a song plays shows on that song`() {
        val coordinator = connected()
        assertTrue("\"status_display_type\"" !in coordinator.playUntilShown())

        options.value = DiscordStatusOptions(line = DiscordStatusLine.SONG)

        val update = sent.poll(5, TimeUnit.SECONDS)
        assertTrue("sent: $update", update!!.contains("\"status_display_type\":2"))
        assertTrue("the same status is updated, not a second one added", update.contains("\"token\":\"activity\""))
    }

    @Test
    fun `an option changed while paused puts nothing on the profile`() {
        val coordinator = connected()
        coordinator.playUntilShown()
        coordinator.play(isPlaying = false)

        options.value = DiscordStatusOptions(title = "my records")

        assertNull(sent.poll(3, TimeUnit.SECONDS))
        assertEquals(0, sent.size)
    }
}
