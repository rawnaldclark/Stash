package com.stash.core.addons

import com.google.common.truth.Truth.assertThat
import com.stash.addons.contract.AddonKind
import com.stash.addons.contract.Delivery
import com.stash.addons.contract.Resource
import com.stash.addons.contract.StreamRequest
import com.stash.addons.contract.Tier
import com.stash.core.mornye.MornyeAccess
import com.stash.core.mornye.MornyeDownload
import com.stash.core.mornye.MornyeException
import com.stash.core.mornye.MornyeExtension
import com.stash.core.mornye.MornyeSong
import com.stash.core.mornye.MornyeTrouble
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import org.junit.Test

class MornyeAddonsTest {
    private fun extension(
        key: String = "jio",
        enabled: Boolean = true,
        playable: Boolean = true,
        ready: Boolean = true,
        qualities: String = "[]",
    ) = MornyeExtension(
        key = key, name = "jiosaavn", displayName = "JioSaavn", version = "1.0.10", description = "Songs", enabled = enabled,
        playable = playable, methods = listOf("searchTracks", "download"), repository = "official", installedAt = 1,
        settings = JsonNull, qualityOptions = Json.parseToJsonElement(qualities), globalActions = JsonNull,
        access = MornyeAccess(if (ready) "none" else "verification", ready, emptyList(), ready),
    )

    @Test fun `a ready extension is an add-on of its own dialect that searches and streams`() {
        val addon = MornyeAddons.toAddon(extension(), emptySet())!!
        assertThat(addon.id).isEqualTo("mornye.jio")
        assertThat(addon.dialect).isEqualTo(AddonDialect.MORNYE)
        assertThat(addon.base).isEqualTo("mornye://jio")
        assertThat(MornyeAddons.keyOf(addon)).isEqualTo("jio")
        assertThat(addon.manifest.name).isEqualTo("JioSaavn")
        assertThat(addon.manifest.kind).isEqualTo(AddonKind.PHONE)
        assertThat(addon.offers(Resource.SEARCH)).isTrue()
        assertThat(addon.offers(Resource.STREAM)).isTrue()
        // Keeping a song comes later: it is not a download source yet, nor lyrics, albums or a quota.
        assertThat(addon.offers(Resource.DOWNLOAD)).isFalse()
        assertThat(addon.offers(Resource.RESOLVE)).isFalse()
        assertThat(addon.userAdded).isTrue()
        assertThat(addon.trust).isEqualTo(Trust.UNOFFICIAL)
        assertThat(addon.manifest.stream!!.knownManifests).containsExactly(Delivery.NONE)
        // The log line of an add-on names no address.
        assertThat(addon.toString()).doesNotContain("mornye://")
    }

    @Test fun `an extension that is not ready, is off, or cannot play is no source`() {
        assertThat(MornyeAddons.toAddon(extension(ready = false), emptySet())).isNull()
        assertThat(MornyeAddons.toAddon(extension(enabled = false), emptySet())).isNull()
        assertThat(MornyeAddons.toAddon(extension(playable = false), emptySet())).isNull()
        // Switched off in the play order (the same switches the default add-ons have).
        assertThat(MornyeAddons.toAddon(extension(), setOf("mornye.jio"))).isNull()
        assertThat(MornyeAddons.toAddon(extension(), setOf("mornye.other"))).isNotNull()
    }

    @Test fun `a lossless quality makes it a lossless source and nothing else makes it a lossy one`() {
        val lossless = MornyeAddons.toAddon(extension(qualities = """[{"id":"HI_RES_LOSSLESS","kind":"lossless"},{"id":"HIGH"}]"""), emptySet())!!
        assertThat(lossless.manifest.stream!!.knownTiers).containsExactly(Tier.HIGH, Tier.HIRES)
        val flac = MornyeAddons.toAddon(extension(qualities = """[{"id":"FLAC"}]"""), emptySet())!!
        assertThat(flac.manifest.stream!!.knownTiers.all { it.isLossless }).isTrue()
        val lossy = MornyeAddons.toAddon(extension(qualities = """[{"id":"320","kind":"lossy"}]"""), emptySet())!!
        assertThat(lossy.manifest.stream!!.knownTiers).containsExactly(Tier.HIGH)
        assertThat(MornyeAddons.toAddon(extension(qualities = "null"), emptySet())!!.manifest.stream!!.knownTiers).containsExactly(Tier.HIGH)
    }

    @Test fun `an id is made of what a play-order key can hold`() {
        assertThat(MornyeAddons.idOf("qobuz-2_x")).isEqualTo("mornye.qobuz-2_x")
        // A key that loses something in a slug gets its own hex id: no two keys share an id.
        val ids = listOf("Qobuz 2/x", "qobuz 2/x", "Qobuz2x", "qobuz2x", "A", "a").map(MornyeAddons::idOf)
        assertThat(ids.toSet()).hasSize(ids.size)
        assertThat(MornyeAddons.idOf("A")).startsWith("mornye.")
        assertThat(MornyeAddons.isMornyeId(MornyeAddons.idOf("A"))).isTrue()
        assertThat(MornyeAddons.isMornyeId("mornye.jio")).isTrue()
        assertThat(MornyeAddons.isMornyeId("tidal")).isFalse()
        assertThat(MornyeAddons.isMornyeId(null)).isFalse()
    }

    // ---- what the engine's songs come to as an add-on's

    @Test fun `a search row is a track, and one with no title or artist is dropped`() {
        fun song(name: String = "Kesariya", artists: String = "Arijit", art: String? = "https://x.test/a.jpg") = MornyeSong(
            id = "t1", name = name, artists = artists, album = " ", durationMs = 268000, isrc = "", trackNumber = null, discNumber = null,
            year = null, quality = null, codec = null, bitDepth = null, sampleRate = null, artwork = art, atmos = false,
        )
        val track = EngineMornyeTransport.trackOf(song())!!
        assertThat(track.title).isEqualTo("Kesariya")
        assertThat(track.artist).isEqualTo("Arijit")
        assertThat(track.album).isNull()
        assertThat(track.isrc).isNull()
        assertThat(track.durationMs).isEqualTo(268000)
        assertThat(track.artwork!!.single().url).isEqualTo("https://x.test/a.jpg")
        assertThat(EngineMornyeTransport.trackOf(song(art = "http://x.test/a.jpg"))!!.artwork).isNull()
        assertThat(EngineMornyeTransport.trackOf(song(name = " "))).isNull()
        assertThat(EngineMornyeTransport.trackOf(song(artists = ""))).isNull()
    }

    private fun download(codec: String?, depth: Int? = null, rate: Int? = null, bitrate: Long? = null, total: Long? = null, ms: Long? = null) =
        MornyeDownload(
            token = "t", key = "jio", id = "t1", stage = null, percent = null, message = null, playable = true, finished = false, done = false,
            written = 0, total = total, codec = codec, contentType = "audio/mp4", container = null, sampleRate = rate, bitDepth = depth,
            durationMs = ms, bitrate = bitrate, file = null, quality = "HIGH", failure = null,
        )

    @Test fun `the tier follows what the file is`() {
        fun tier(d: MornyeDownload, declared: List<Tier> = listOf(Tier.HIGH)) =
            EngineMornyeTransport.streamInfoOf("stash-mornye://play/h", d, declared).tier
        assertThat(tier(download("flac", 16, 44100))).isEqualTo(Tier.LOSSLESS)
        assertThat(tier(download("flac", 24, 96000))).isEqualTo(Tier.HIRES)
        assertThat(tier(download("flac"))).isEqualTo(Tier.LOSSLESS)
        assertThat(tier(download("aac", bitrate = 320_000))).isEqualTo(Tier.HIGH)
        assertThat(tier(download("aac", bitrate = 128_000))).isEqualTo(Tier.LOW)
        // Still coming in: the length over the song's says its rate (10 MB over 268 s is about 300 kbps).
        assertThat(tier(download("aac", total = 10_000_000, ms = 268_000))).isEqualTo(Tier.HIGH)
        // Nothing to go by: the best lossy tier the extension declares.
        assertThat(tier(download("aac"), declared = listOf(Tier.HIGH))).isEqualTo(Tier.HIGH)
    }

    @Test fun `a stream answer names the address and what the file is`() {
        val info = EngineMornyeTransport.streamInfoOf("stash-mornye://play/h", download("aac", rate = 44100, bitrate = 320_000, ms = 268000), listOf(Tier.HIGH))
        assertThat(info.url).isEqualTo("stash-mornye://play/h")
        assertThat(info.manifest).isEqualTo(Delivery.NONE)
        assertThat(info.bitrate).isEqualTo(320_000)
        assertThat(info.sampleRate).isEqualTo(44100)
        assertThat(info.durationMs).isEqualTo(268000)
        assertThat(info.mime).isEqualTo("audio/mp4")
        assertThat(info.headers).isNull()
        assertThat(info.encrypted).isNull()
        assertThat(StreamRequest(Tier.HIGH, Tier.HIGH).allows(info)).isTrue()
        assertThat(StreamRequest(Tier.HIRES, Tier.LOSSLESS).allows(info)).isFalse()
    }

    @Test fun `each kind of trouble is filed as the failure the circuit expects`() {
        fun failure(t: MornyeTrouble) = EngineMornyeTransport.failureOf(t)
        assertThat((failure(MornyeTrouble.Failed("x")) as AddonFailure.Refused).code.wire).isEqualTo("unavailable")
        assertThat(failure(MornyeTrouble.Failed("x")).isOutage).isTrue()
        assertThat((failure(MornyeTrouble.Unavailable("x")) as AddonFailure.Refused).code.isMiss).isTrue()
        assertThat(failure(MornyeTrouble.Unavailable("x")).isOutage).isFalse()
        val limited = failure(MornyeTrouble.RateLimited(90, "slow")) as AddonFailure.Refused
        assertThat(limited.code.wire).isEqualTo("rate_limited")
        assertThat(limited.retryAfterSec).isEqualTo(90)
        assertThat((failure(MornyeTrouble.RateLimited(0, "slow")) as AddonFailure.Refused).retryAfterSec).isEqualTo(1)
        assertThat((failure(MornyeTrouble.Verify("https://x.test/v", "pass it")) as AddonFailure.Refused).code.wire).isEqualTo("unauthorized")
        assertThat(failure(MornyeTrouble.Missing("off"))).isEqualTo(AddonFailure.NotOffered)
        // No failure carries the extension's words or a page address.
        assertThat(failure(MornyeTrouble.Verify("https://x.test/v?code=1", "go to https://x.test/v?code=1")).toString()).doesNotContain("x.test")
    }

    @Test fun `with no transport every call fails as missing`() = runBlocking<Unit> {
        val addon = MornyeAddons.toAddon(extension(), emptySet())!!
        val thrown = runCatching { NoMornyeTransport.search(addon, "x", 5) }.exceptionOrNull()
        assertThat(thrown).isInstanceOf(MornyeException::class.java)
        assertThat((thrown as MornyeException).trouble).isInstanceOf(MornyeTrouble.Missing::class.java)
    }

    @Test fun `the list shows every extension that can play, with what an on one waits for, and an off one stays so its switch can come back`() {
        val ready = extension("jio", qualities = """[{"id":"flac","label":"FLAC 16-bit"}]""")
        val verify = extension("qobuz", ready = false)
        val signIn = extension("tidalx", ready = false).let { it.copy(access = it.access.copy(kind = "login")) }
        val off = extension("off", enabled = false, ready = false)
        val needsSettings = extension("cfg", ready = false).let { it.copy(access = MornyeAccess("settings", false, listOf("Region"), false)) }
        val noSearch = extension("quiet", playable = false)
        val rows = MornyeAddons.listingOf(listOf(ready, verify, signIn, off, needsSettings, noSearch)).associateBy { it.key }
        assertThat(rows["jio"]!!.needs).isNull()
        assertThat(rows["jio"]!!.enabled).isTrue()
        assertThat(rows["jio"]!!.lossless).isTrue() // only a lossless extension keeps songs
        assertThat(rows["qobuz"]!!.needs).isEqualTo(ExtraNeeds.VERIFYING)
        assertThat(rows["tidalx"]!!.needs).isEqualTo(ExtraNeeds.SIGN_IN)
        assertThat(rows["cfg"]!!.needs).isEqualTo(ExtraNeeds.SETTINGS)
        // Off in the engine: still listed, off, waiting for nothing.
        assertThat(rows["off"]!!.enabled).isFalse()
        assertThat(rows["off"]!!.needs).isNull()
        // It cannot search: it is no source and has no place in the play order (its own page lists it).
        assertThat(rows).doesNotContainKey("quiet")
    }
}
