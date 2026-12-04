package com.stash.data.spotify

import com.stash.data.spotify.model.SpotifyTrackItem
import com.stash.data.spotify.model.SpotifyTrackObject
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

/**
 * Order contract for Spotify Liked Songs (issue #410).
 *
 * The sync stores list index as playlist position and the Liked Songs screen
 * renders `ORDER BY position ASC`, so whatever order leaves this module is
 * exactly what the user sees. `fetchLibraryTracks` is called without an
 * `order` variable, so these tests pin that the order comes from the add date
 * Spotify reports rather than from the position in the response.
 */
class SpotifyLikedSongsOrderTest {

    private fun wrapper(json: String): JsonObject =
        Json.parseToJsonElement(json) as JsonObject

    private fun item(name: String, addedAt: String?) = SpotifyTrackItem(
        track = SpotifyTrackObject(
            id = name.lowercase(),
            name = name,
            uri = "spotify:track:${name.lowercase()}",
        ),
        addedAt = addedAt,
    )

    private val List<SpotifyTrackItem>.names: List<String>
        get() = map { it.track!!.name }

    // ── parseLibraryAddedAt ──────────────────────────────────────────────

    @Test
    fun `reads the nested addedAt isoString the library response carries`() {
        val added = parseLibraryAddedAt(
            wrapper("""{"addedAt":{"isoString":"2024-05-03T12:00:00Z"},"track":{}}""")
        )

        assertEquals("2024-05-03T12:00:00Z", added)
    }

    @Test
    fun `falls back to a flat addedAt string and to the web api added_at`() {
        assertEquals(
            "2024-05-03T12:00:00Z",
            parseLibraryAddedAt(wrapper("""{"addedAt":"2024-05-03T12:00:00Z"}""")),
        )
        assertEquals(
            "2022-03-01T09:15:00Z",
            parseLibraryAddedAt(wrapper("""{"added_at":"2022-03-01T09:15:00Z"}""")),
        )
    }

    @Test
    fun `yields null instead of throwing when no add date is present`() {
        assertNull(parseLibraryAddedAt(wrapper("""{"track":{"name":"Euphoria"}}""")))
        // A shape that moved under us must not take the whole item down.
        assertNull(parseLibraryAddedAt(wrapper("""{"addedAt":{"unexpected":1}}""")))
    }

    // ── sortLikedSongsByAddedAtDesc ──────────────────────────────────────

    @Test
    fun `orders newest saved first regardless of the order the endpoint returned`() {
        // #410 exactly: a track saved two years ago handed back at index 0.
        val fetched = listOf(
            item("Euphoria", "2024-05-03T12:00:00Z"),
            item("Saved Yesterday", "2026-08-01T10:00:00Z"),
            item("Saved Long Ago", "2022-03-01T09:15:00Z"),
        )

        val ordered = sortLikedSongsByAddedAtDesc(fetched)

        assertEquals(
            listOf("Saved Yesterday", "Euphoria", "Saved Long Ago"),
            ordered.names,
        )
    }

    @Test
    fun `leaves the page untouched when no item reports an add date`() {
        val fetched = listOf(item("First", null), item("Second", null))

        val ordered = sortLikedSongsByAddedAtDesc(fetched)

        // Same instance: an endpoint that stops reporting add dates must
        // degrade to the previous behaviour, not to a scrambled library.
        assertSame(fetched, ordered)
    }

    @Test
    fun `sinks undated and unparseable items to the end in their original order`() {
        val fetched = listOf(
            item("No Date A", null),
            item("Older", "2022-03-01T09:15:00Z"),
            item("Unparseable", "last tuesday"),
            item("Newer", "2026-08-01T10:00:00Z"),
            item("No Date B", null),
        )

        val ordered = sortLikedSongsByAddedAtDesc(fetched)

        assertEquals(
            listOf("Newer", "Older", "No Date A", "Unparseable", "No Date B"),
            ordered.names,
        )
    }

    // ── #920: the order holds from one sync to the next ──────────────────

    private fun uris(vararg names: String) = names.map { "spotify:track:${it.lowercase()}" }

    @Test
    fun `with no add dates the last sync's order holds and songs liked since go on top`() {
        // Spotify handed the same library back in another order: without dates it used to be stored as handed back.
        val fetched = listOf(item("C", null), item("New", null), item("A", null), item("B", null))

        val ordered = sortLikedSongsByAddedAtDesc(fetched, previousOrder = uris("A", "B", "C"))

        assertEquals(listOf("New", "A", "B", "C"), ordered.names)
    }

    @Test
    fun `the same library handed back in two orders comes out in one`() {
        val before = uris("A", "B", "C", "D")
        val one = listOf(item("D", null), item("B", null), item("A", null), item("C", null))
        val two = listOf(item("B", null), item("C", null), item("D", null), item("A", null))

        assertEquals(
            sortLikedSongsByAddedAtDesc(one, before).names,
            sortLikedSongsByAddedAtDesc(two, before).names,
        )
        assertEquals(listOf("A", "B", "C", "D"), sortLikedSongsByAddedAtDesc(two, before).names)
    }

    @Test
    fun `songs saved in the same second keep the last sync's order, below newer and above older ones`() {
        val same = "2025-01-10T08:00:00Z"
        val fetched = listOf(
            item("Old", "2020-01-01T00:00:00Z"),
            item("Y", same),
            item("Newest", "2026-01-01T00:00:00Z"),
            item("X", same),
            item("Z", same),
        )

        val ordered = sortLikedSongsByAddedAtDesc(fetched, previousOrder = uris("Newest", "Z", "X", "Y", "Old"))

        assertEquals(listOf("Newest", "Z", "X", "Y", "Old"), ordered.names)
    }

    @Test
    fun `dates still decide over the last sync's order`() {
        val fetched = listOf(item("Was Top", "2021-01-01T00:00:00Z"), item("Liked Today", "2026-12-04T10:00:00Z"))

        val ordered = sortLikedSongsByAddedAtDesc(fetched, previousOrder = uris("Was Top", "Liked Today"))

        assertEquals(listOf("Liked Today", "Was Top"), ordered.names)
    }

    @Test
    fun `reads an add date with an offset or as epoch milliseconds or seconds`() {
        val at = java.time.Instant.parse("2024-05-03T12:00:00Z")
        assertEquals(at, libraryAddedInstant("2024-05-03T12:00:00Z"))
        assertEquals(at, libraryAddedInstant("2024-05-03T14:00:00+02:00"))
        assertEquals(at, libraryAddedInstant(at.toEpochMilli().toString()))
        assertEquals(at, libraryAddedInstant(at.epochSecond.toString()))
        assertNull(libraryAddedInstant("last tuesday"))
    }

    @Test
    fun `counts the songs whose add date can be read`() {
        val fetched = listOf(item("A", "2024-05-03T12:00:00Z"), item("B", null), item("C", "last tuesday"), item("D", "1714737600000"))

        assertEquals(2, countLikedSongsDated(fetched))
    }
}
