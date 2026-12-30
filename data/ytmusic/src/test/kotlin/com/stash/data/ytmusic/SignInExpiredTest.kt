package com.stash.data.ytmusic

import com.stash.data.ytmusic.InnerTubeClient.RequestOutcome
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever

/**
 * [YTMusicApiClient.isSignInExpired] (ParaliyzedEvo/Stash#481). library_playlists_signed_out.json is YouTube's real
 * answer to the library's playlists page with a sign-in that no longer works, 2026-12-25: a 200, no error, no playlists.
 */
class SignInExpiredTest {

    private val signedOutPage: JsonObject = Json.parseToJsonElement(
        this::class.java.classLoader!!.getResourceAsStream("fixtures/library_playlists_signed_out.json")!!
            .bufferedReader().use { it.readText() },
    ).jsonObject

    private fun expired(outcome: RequestOutcome): Boolean = runBlocking {
        val inner = mock<InnerTubeClient>()
        whenever(inner.browseOutcome(any(), anyOrNull())).thenReturn(outcome)
        YTMusicApiClient(inner).isSignInExpired()
    }

    @Test fun `YouTube's answer to a dead sign-in counts as expired`() {
        assertEquals(false, signedInMark(signedOutPage))
        assertTrue(expired(RequestOutcome(signedOutPage, 200)))
    }

    @Test fun `a refused sign-in counts as expired`() {
        // A dead sign-in with a Brand Account profile picked: 401 UNAUTHENTICATED.
        assertTrue(expired(RequestOutcome(body = null, statusCode = 401)))
    }

    @Test fun `an account with no playlists is not an expired sign-in`() {
        // Many people connect YouTube only as a download source.
        val empty = page(loggedIn = "1")
        assertEquals(true, signedInMark(empty))
        assertFalse(expired(RequestOutcome(empty, 200)))
    }

    @Test fun `a page that lists a playlist is never an expired sign-in`() {
        assertFalse(expired(RequestOutcome(page(loggedIn = "1", playlist = "VLPLmine"), 200)))
        assertFalse("whatever the mark says", expired(RequestOutcome(page(loggedIn = "0", playlist = "VLPLmine"), 200)))
    }

    @Test fun `no answer, another refusal or an answer without the mark says nothing`() {
        assertFalse("offline", expired(RequestOutcome(body = null, statusCode = RequestOutcome.STATUS_NETWORK_ERROR)))
        for (status in listOf(400, 403, 429, 500, 503)) {
            assertFalse("HTTP $status", expired(RequestOutcome(body = null, statusCode = status)))
        }
        assertNull(signedInMark(page(loggedIn = null)))
        assertFalse("no mark", expired(RequestOutcome(page(loggedIn = null), 200)))
        assertNull("a mark YouTube might write another day", signedInMark(page(loggedIn = "yes")))
        assertNull(signedInMark(JsonObject(emptyMap())))
    }

    @Test fun `only the library's first page is asked for, once`() = runTest {
        val asked = mutableListOf<String>()
        val inner = mock<InnerTubeClient>()
        whenever(inner.browseOutcome(any(), anyOrNull())).thenAnswer {
            asked += it.getArgument<String>(0)
            RequestOutcome(page(loggedIn = "1", playlist = "VLPLmine"), 200)
        }

        YTMusicApiClient(inner).isSignInExpired()

        assertEquals(listOf("FEmusic_liked_playlists"), asked)
    }

    /** The playlists page as a signed-in account gets it: a grid with [playlist], or the "nothing here yet" message. */
    private fun page(loggedIn: String?, playlist: String? = null): JsonObject {
        val mark = loggedIn?.let { """{"key": "logged_in", "value": "$it"}""" } ?: """{"key": "browse_id", "value": "x"}"""
        val section = if (playlist == null) {
            """{"itemSectionRenderer": {"contents": [{"messageRenderer": {"text": {"runs": [{"text": "No playlists"}]}}}]}}"""
        } else {
            """{"gridRenderer": {"items": [{"musicTwoRowItemRenderer": {
                "title": {"runs": [{"text": "Mine"}]},
                "navigationEndpoint": {"browseEndpoint": {"browseId": "$playlist"}}}}]}}"""
        }
        return Json.parseToJsonElement(
            """{"responseContext": {"serviceTrackingParams": [
                {"service": "CSI", "params": [{"key": "c", "value": "WEB_REMIX"}]},
                {"service": "GFEEDBACK", "params": [$mark]}]},
              "contents": {"singleColumnBrowseResultsRenderer": {"tabs": [{"tabRenderer": {"content":
                {"sectionListRenderer": {"contents": [$section]}}}}]}}}""",
        ).jsonObject
    }
}
