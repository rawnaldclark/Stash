package com.stash.core.data.recs

import com.stash.core.data.db.dao.ArtistFamilyDao
import com.stash.core.data.db.entity.ArtistFamilyEntity
import com.stash.core.data.musicbrainz.MusicBrainzClient
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ArtistFamiliesTest {

    private class MemDao : ArtistFamilyDao {
        val rows = HashMap<String, ArtistFamilyEntity>()
        override suspend fun upsert(entity: ArtistFamilyEntity) { rows[entity.artistKey] = entity }
        override suspend fun get(key: String): ArtistFamilyEntity? = rows[key]
        override suspend fun prune(olderThanMs: Long) { rows.values.removeIf { it.fetchedAt < olderThanMs } }
    }

    private fun obj(s: String): JsonObject = Json.parseToJsonElement(s).jsonObject

    private fun search(vararg artists: Triple<String, String, Int>, type: String = "Person") = obj(
        """{"artists":[${artists.joinToString(",") { (id, n, score) -> """{"id":"$id","name":"$n","score":$score,"type":"$type"}""" }}]}""",
    )

    private fun rel(type: String, id: String, name: String, artistType: String) =
        """{"type":"$type","artist":{"id":"$id","name":"$name","type":"$artistType"}}"""

    private fun artist(id: String, name: String, type: String, vararg rels: String) =
        obj("""{"id":"$id","name":"$name","type":"$type","relations":[${rels.joinToString(",")}]}""")

    // Deftones (a group): its members, then each member's other bands. Shapes as MusicBrainz answers them.
    private val mb = mockk<MusicBrainzClient>().also {
        coEvery { it.searchArtists("Deftones") } returns search(Triple("deftones", "Deftones", 100), type = "Group")
        coEvery { it.artistRels("deftones") } returns artist(
            "deftones", "Deftones", "Group",
            rel("member of band", "chino", "Chino Moreno", "Person"),
            rel("member of band", "stef", "Stephen Carpenter", "Person"),
            rel("supporting musician", "session", "A Session Player", "Person"),
        )
        coEvery { it.artistRels("chino") } returns artist(
            "chino", "Chino Moreno", "Person",
            rel("member of band", "deftones", "Deftones", "Group"),
            rel("member of band", "teamsleep", "Team Sleep", "Group"),
            rel("member of band", "crosses", "†††", "Group"),
        )
        coEvery { it.artistRels("stef") } returns artist(
            "stef", "Stephen Carpenter", "Person",
            rel("member of band", "sol", "Sol Invicto", "Group"),
        )
    }

    private fun families(dao: ArtistFamilyDao = MemDao(), client: MusicBrainzClient = mb) =
        ArtistFamilies(client, dao).also { it.now = { NOW } }

    @Test fun `a band's family reaches its members' other bands`() = runTest {
        val deftones = families().of("Deftones")
        assertTrue(deftones.fromMusicBrainz)
        assertTrue("Team Sleep" in deftones)
        assertTrue("†††" in deftones)
        assertTrue("Chino Moreno" in deftones)
        assertTrue("Sol Invicto" in deftones)
        assertTrue("Deftones feat. Someone" in deftones)
    }

    @Test fun `session players and strangers are not family`() = runTest {
        val deftones = families().of("Deftones")
        assertFalse("A Session Player" in deftones)
        assertFalse("Slowdive" in deftones)
    }

    @Test fun `a family is looked up once, then read from the table`() = runTest {
        val dao = MemDao()
        families(dao).of("Deftones")
        val again = families(dao).of("Deftones") // a new instance: nothing in memory, the row answers
        assertTrue("Team Sleep" in again)
        coVerify(exactly = 1) { mb.searchArtists("Deftones") }
    }

    @Test fun `an artist MusicBrainz doesn't know is stored as not found, and the name rules decide`() = runTest {
        val client = mockk<MusicBrainzClient>()
        coEvery { client.searchArtists("bsd.u") } returns obj("""{"artists":[]}""")
        val dao = MemDao()
        val fam = families(dao, client).of("bsd.u")
        assertFalse(fam.fromMusicBrainz)
        assertTrue("[bsd.u]" in fam)
        assertEquals(false, dao.rows[ArtistKey.of("bsd.u")]?.found)
    }

    @Test fun `a failed lookup is never stored, so it is tried again`() = runTest {
        val client = mockk<MusicBrainzClient>()
        coEvery { client.searchArtists("Nujabes") } returns null // a 503 MusicBrainz didn't recover from
        val dao = MemDao()
        val fam = families(dao, client).of("Nujabes")
        assertFalse(fam.fromMusicBrainz)
        assertTrue(dao.rows.isEmpty())
        families(dao, client).of("Nujabes")
        coVerify(exactly = 2) { client.searchArtists("Nujabes") }
    }

    @Test fun `a stale row is looked up again`() = runTest {
        val dao = MemDao()
        dao.upsert(ArtistFamilyEntity(ArtistKey.of("Deftones"), "[]", found = true, fetchedAt = NOW - ArtistFamilies.FOUND_TTL_MS - 1))
        assertTrue("Team Sleep" in families(dao).of("Deftones"))
        coVerify(exactly = 1) { mb.searchArtists("Deftones") }
    }

    @Test fun `known never waits on MusicBrainz`() = runTest {
        val client = mockk<MusicBrainzClient>() // any call would throw: nothing is stubbed
        val fam = families(MemDao(), client).known("MF DOOM")
        assertTrue("MF DOOM feat. Ghostface Killah" in fam)
        assertFalse(fam.fromMusicBrainz)
    }

    @Test fun `within gives the MusicBrainz family when it answers in time`() = runTest {
        val f = families().also { it.lookupContext = Dispatchers.Unconfined }
        assertTrue("Team Sleep" in f.within("Deftones", waitMs = 3_000))
    }

    /** A station can't wait 14 seconds for MusicBrainz: it starts on the name rules, and the lookup still lands. */
    @Test fun `within stops waiting but the lookup carries on and is kept`() = runTest {
        val gate = CompletableDeferred<Unit>()
        val slow = mockk<MusicBrainzClient>().also {
            coEvery { it.searchArtists("Deftones") } coAnswers { gate.await(); mb.searchArtists("Deftones") }
            coEvery { it.artistRels(any()) } coAnswers { mb.artistRels(firstArg()) }
        }
        val dao = MemDao()
        val f = families(dao, slow).also { it.lookupContext = Dispatchers.Unconfined }

        val first = f.within("Deftones", waitMs = 100)
        assertFalse(first.fromMusicBrainz)
        assertFalse("Team Sleep" in first)

        gate.complete(Unit)
        assertTrue("Team Sleep" in f.known("Deftones"))
        assertTrue(dao.rows.containsKey(ArtistKey.of("Deftones")))
        coVerify(exactly = 1) { slow.searchArtists("Deftones") }
    }

    @Test fun `the exact name wins over a higher scored other name`() {
        val answer = search(Triple("other", "Nas & Damian Marley", 100), Triple("nas", "Nas", 98))
        assertEquals("nas", ArtistFamilies.pickArtist(answer, ArtistKey.of("Nas")))
    }

    @Test fun `no exact name and no confident match is not found`() {
        val answer = search(Triple("x", "Somebody Else", 80))
        assertEquals(null, ArtistFamilies.pickArtist(answer, ArtistKey.of("Nobody")))
    }

    private companion object {
        const val NOW = 1_800_000_000_000L
    }
}
