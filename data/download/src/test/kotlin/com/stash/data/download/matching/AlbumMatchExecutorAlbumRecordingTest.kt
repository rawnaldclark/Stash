package com.stash.data.download.matching

import com.stash.core.data.sync.TrackMatcher
import com.stash.data.ytmusic.InnerTubeClient
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import org.junit.Assert.assertEquals
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever

/**
 * A song found through its album is the album recording (#971). Signed out, the album page
 * lists a song that has a music video by the video; the matcher takes the album song its
 * "View song credits" item names. `album_ok_computer_signed_out.json` is a real signed-out
 * browse of Radiohead's OK Computer (2026-12-09), trimmed to four rows.
 */
class AlbumMatchExecutorAlbumRecordingTest {

    private fun fixture(name: String) = Json.parseToJsonElement(
        this::class.java.classLoader!!.getResourceAsStream("fixtures/$name")!!
            .bufferedReader().use { it.readText() },
    ).jsonObject

    /** A search answer whose top card is the album. */
    private val searchAnswer: JsonObject = buildJsonObject {
        putJsonObject("contents") {
            putJsonObject("tabbedSearchResultsRenderer") {
                putJsonArray("tabs") {
                    addJsonObject {
                        putJsonObject("tabRenderer") {
                            putJsonObject("content") {
                                putJsonObject("sectionListRenderer") {
                                    putJsonArray("contents") {
                                        addJsonObject {
                                            putJsonObject("musicCardShelfRenderer") {
                                                putJsonObject("title") {
                                                    putJsonArray("runs") {
                                                        addJsonObject {
                                                            put("text", "OK Computer")
                                                            putJsonObject("navigationEndpoint") {
                                                                putJsonObject("browseEndpoint") {
                                                                    put("browseId", "MPREb_yXhSI4FCUo6")
                                                                }
                                                            }
                                                        }
                                                    }
                                                }
                                                putJsonObject("subtitle") {
                                                    putJsonArray("runs") {
                                                        addJsonObject { put("text", "Album") }
                                                        addJsonObject { put("text", " • ") }
                                                        addJsonObject { put("text", "Radiohead") }
                                                    }
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    private suspend fun executor(): AlbumMatchExecutor {
        val innerTube = mock<InnerTubeClient>()
        whenever(innerTube.search(any(), anyOrNull())).thenReturn(searchAnswer)
        whenever(innerTube.browse(any(), anyOrNull())).thenReturn(fixture("album_ok_computer_signed_out.json"))
        return AlbumMatchExecutor(innerTube, TrackMatcher())
    }

    private suspend fun AlbumMatchExecutor.find(title: String, durationMs: Long) = findTrackInAlbum(
        targetTitle = title,
        targetArtist = "Radiohead",
        targetAlbum = "OK Computer",
        targetDurationMs = durationMs,
    )

    @Test
    fun `a song with a music video is matched to its album recording`() = runTest {
        val match = executor().find("Karma Police", 265_000L)!!

        // The album row plays the video 1uYWYWPc9HU.
        assertEquals("4IJI6soiQhI", match.id)
        assertEquals("https://www.youtube.com/watch?v=4IJI6soiQhI", match.webpageUrl)
    }

    @Test
    fun `an album song row is matched to itself`() = runTest {
        assertEquals("jNY_wLukVW0", executor().find("Airbag", 288_000L)!!.id)
    }
}
