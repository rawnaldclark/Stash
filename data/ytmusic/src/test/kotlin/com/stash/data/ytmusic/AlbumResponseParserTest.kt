package com.stash.data.ytmusic

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * An album page's songs are the album's recordings (#971). Signed out, YouTube Music lists
 * a song that has a music video by that video; the row's "View song credits" item names
 * the album song. The fixture is a real signed-out browse of Radiohead's OK Computer
 * (captured 2026-12-09), trimmed to four rows: Airbag (an album song) and three songs
 * with videos (Paranoid Android, Karma Police, No Surprises).
 */
class AlbumResponseParserTest {

    private fun fixture(): JsonObject = Json.parseToJsonElement(
        this::class.java.classLoader!!.getResourceAsStream("fixtures/album_ok_computer_signed_out.json")!!
            .bufferedReader().use { it.readText() },
    ).jsonObject

    @Test fun `a song with a music video is listed by its album recording`() {
        val album = AlbumResponseParser.parse("MPREb_yXhSI4FCUo6", fixture())

        assertEquals(
            listOf("Airbag", "Paranoid Android", "Karma Police", "No Surprises"),
            album.tracks.map { it.title },
        )
        // The rows play the videos fHiGbolFFGw, 1uYWYWPc9HU and u5CVsCnxyXg.
        assertEquals(
            listOf("jNY_wLukVW0", "YTH8cxXBGBo", "4IJI6soiQhI", "LBt60dfwEBY"),
            album.tracks.map { it.videoId },
        )
    }

    @Test fun `the rest of an album row is kept, and the video's type goes with the video`() {
        val album = AlbumResponseParser.parse("MPREb_yXhSI4FCUo6", fixture())
        val (airbag, _, karmaPolice) = album.tracks

        assertEquals("ATV", airbag.musicVideoType)
        assertNull(karmaPolice.musicVideoType)
        assertEquals("Radiohead", karmaPolice.artist)
        assertEquals(265.0, karmaPolice.durationSeconds, 0.0)
        assertEquals("OK Computer", album.title)
        assertEquals("Radiohead", album.artist)
    }

    @Test fun `an album song row is its own recording`() {
        assertNull(albumRowSongVideoId(row(videoId = "jNY_wLukVW0", type = "MUSIC_VIDEO_TYPE_ATV", credits = "MPTCjNY_wLukVW0")))
        // An ATV row is never swapped, whatever its credits say.
        assertNull(albumRowSongVideoId(row(videoId = "jNY_wLukVW0", type = "MUSIC_VIDEO_TYPE_ATV", credits = "MPTC4IJI6soiQhI")))
    }

    @Test fun `a video row takes the song its credits name`() {
        assertEquals(
            "4IJI6soiQhI",
            albumRowSongVideoId(row(videoId = "1uYWYWPc9HU", type = "MUSIC_VIDEO_TYPE_OMV", credits = "MPTC4IJI6soiQhI")),
        )
        // No type on the row: the credits still name the song.
        assertEquals(
            "4IJI6soiQhI",
            albumRowSongVideoId(row(videoId = "1uYWYWPc9HU", type = null, credits = "MPTC4IJI6soiQhI")),
        )
    }

    @Test fun `a row whose credits name nothing usable keeps its own id`() {
        assertNull(albumRowSongVideoId(row(videoId = "1uYWYWPc9HU", type = "MUSIC_VIDEO_TYPE_OMV", credits = null)))
        assertNull(albumRowSongVideoId(row(videoId = "1uYWYWPc9HU", type = "MUSIC_VIDEO_TYPE_OMV", credits = "MPTC4IJI6so")))
        assertNull(albumRowSongVideoId(row(videoId = "1uYWYWPc9HU", type = "MUSIC_VIDEO_TYPE_OMV", credits = "MPTC1uYWYWPc9HU")))
        assertNull(albumRowSongVideoId(row(videoId = "1uYWYWPc9HU", type = "MUSIC_VIDEO_TYPE_OMV", credits = "UC4IJI6soiQhI")))
    }

    /** An album tracklist row as InnerTube ships it, with only the fields the swap reads. */
    private fun row(videoId: String, type: String?, credits: String?): JsonObject = buildJsonObject {
        putJsonObject("playlistItemData") { put("videoId", videoId) }
        putJsonObject("overlay") {
            putJsonObject("musicItemThumbnailOverlayRenderer") {
                putJsonObject("content") {
                    putJsonObject("musicPlayButtonRenderer") {
                        putJsonObject("playNavigationEndpoint") {
                            putJsonObject("watchEndpoint") {
                                put("videoId", videoId)
                                if (type != null) {
                                    putJsonObject("watchEndpointMusicSupportedConfigs") {
                                        putJsonObject("watchEndpointMusicConfig") { put("musicVideoType", type) }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
        putJsonObject("menu") {
            putJsonObject("menuRenderer") {
                putJsonArray("items") {
                    addJsonObject {
                        putJsonObject("menuNavigationItemRenderer") {
                            putJsonObject("navigationEndpoint") {
                                putJsonObject("watchEndpoint") {
                                    put("videoId", videoId)
                                    put("playlistId", "RDAMVM$videoId")
                                }
                            }
                        }
                    }
                    if (credits != null) {
                        addJsonObject {
                            putJsonObject("menuNavigationItemRenderer") {
                                putJsonObject("navigationEndpoint") {
                                    putJsonObject("browseEndpoint") { put("browseId", credits) }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
