package com.stash.core.data.weblink.mirror

import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import com.stash.core.data.weblink.Base64Url
import com.stash.core.data.weblink.SyncCrypto
import com.stash.core.data.weblink.SyncCryptoException
import com.stash.core.data.weblink.SyncEnvelope
import com.stash.core.data.weblink.SyncVectors
import com.stash.core.model.weblink.Hlc
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put
import org.junit.Assert.assertThrows
import org.junit.Test

/**
 * The playlist-cover vectors (stash-player `src/lib/sync/fixtures/cover-vectors.json`, a byte-for-byte copy here; sync-v1 §12): the
 * sealed picture and its refusals, the JPEG check, `plCover` ops and snapshot `covers` read and written back, the merge, deleted
 * playlists, read-back, what a snapshot and an echo carry, and what one playlist's cover needs on a run. The web runs the same file
 * in `vectors.test.ts`. Key order is not part of the contract: documents compare as parsed values; lists whose order means nothing
 * are compared sorted by id.
 */
class MirrorCoverVectorsTest {
    private val raw = SyncVectors.bytes("cover-vectors.json")
    private val v = Json.parseToJsonElement(raw.toString(Charsets.UTF_8)).jsonObject

    private fun obj(e: JsonElement?) = e!!.jsonObject
    private fun arr(e: JsonElement?) = e!!.jsonArray
    private fun str(e: JsonElement?) = e!!.jsonPrimitive.content
    private fun parse(text: String) = Json.parseToJsonElement(text)

    private fun hlc(e: JsonElement?): Hlc = MirrorWire.readHlc(e)!!

    private fun hlcJson(h: Hlc) = MirrorWire.hlcJson(h)

    private fun ref(e: JsonElement?): CoverRef? = if (e == null || e is JsonNull) null else obj(e).let {
        CoverRef(str(it["cid"]), str(it["k"]), str(it["sha"]), it["w"]!!.jsonPrimitive.long.toInt(), it["h"]!!.jsonPrimitive.long.toInt())
    }

    private fun refJson(c: CoverRef?): JsonElement = if (c == null) JsonNull else buildJsonObject {
        put("cid", c.cid); put("k", c.k); put("sha", c.sha); put("w", c.w); put("h", c.h)
    }

    private fun recs(e: JsonElement?): Map<String, CoverRec> =
        obj(e).mapValues { (_, x) -> obj(x).let { CoverRec(hlc(it["at"]), ref(it["cover"]), it["seq"]!!.jsonPrimitive.long) } }

    private fun recsJson(m: Map<String, CoverRec>): JsonElement =
        JsonObject(m.mapValues { (_, r) -> buildJsonObject { put("at", hlcJson(r.at)); put("cover", refJson(r.cover)); put("seq", r.seq) } })

    private fun ins(e: JsonElement?): List<CoverIn> = arr(e).map { x -> obj(x).let { CoverIn(str(it["id"]), hlc(it["at"]), ref(it["cover"])) } }

    private fun inJson(x: CoverIn): JsonElement = buildJsonObject { put("id", x.id); put("at", hlcJson(x.at)); put("cover", refJson(x.cover)) }

    private fun byId(a: JsonElement): List<JsonElement> = a.jsonArray.sortedBy { x -> x.jsonObject["id"]!!.jsonPrimitive.content }

    private fun env(e: JsonElement?) = obj(e).let {
        SyncEnvelope(it["e"]!!.jsonPrimitive.long.toInt(), str(it["n"]), str(it["c"]), (it["p"] as? JsonPrimitive)?.takeIf { p -> p.isString }?.content)
    }

    @Test fun `the file is the pinned copy`() {
        assertThat(SyncVectors.sha256(raw)).isEqualTo(COVER_SHA256)
    }

    @Test fun `the cap and the grace`() {
        assertThat(v["maxCoverBytes"]!!.jsonPrimitive.long).isEqualTo(MirrorCovers.MAX_COVER_BYTES.toLong())
        assertThat(v["deleteGraceMs"]!!.jsonPrimitive.long).isEqualTo(MirrorCovers.DELETE_GRACE_MS)
    }

    @Test fun `a sealed cover - the exact envelope with the fixture nonce, opened back to the JPEG, its hash and size, and every refusal`() {
        val s = obj(v["seal"])
        val jpeg = Base64Url.decode(str(s["jpeg"]))
        val k = Base64Url.decode(str(s["k"]))
        val spaceId = str(s["spaceId"])
        val cid = str(s["cid"])
        assertThat(SyncCrypto.aad(spaceId, 0, SyncCrypto.Place.cover(cid))).isEqualTo(str(s["aad"]))
        assertThat(SyncCrypto.sealCoverWithNonce(k, spaceId, cid, jpeg, Base64Url.decode(str(s["nonce"]))))
            .isEqualTo(env(s["env"]))
        val opened = SyncCrypto.openCover(k, spaceId, cid, env(s["env"]))
        assertThat(Base64Url.encode(opened)).isEqualTo(str(s["jpeg"]))
        assertThat(Base64Url.encode(SyncCrypto.sha256(opened))).isEqualTo(str(s["sha"]))
        assertThat(MirrorCovers.jpegSize(opened)).isEqualTo(JpegSize(s["w"]!!.jsonPrimitive.long.toInt(), s["h"]!!.jsonPrimitive.long.toInt()))
        for (r in arr(s["refuse"])) {
            val o = obj(r)
            assertWithMessage(str(o["name"])).that(runCatching { SyncCrypto.openCover(Base64Url.decode(str(o["k"])), spaceId, str(o["cid"]), env(o["env"])) }.exceptionOrNull())
                .isInstanceOf(SyncCryptoException::class.java)
        }
    }

    @Test fun `a minted cover id is the form the service takes`() {
        repeat(200) { assertThat(SyncCrypto.mintCoverId()).matches(MirrorWire.COVER_ID.pattern) }
    }

    @Test fun `jpegSize`() {
        for (c in arr(v["jpegSize"])) {
            val o = obj(c)
            val got = MirrorCovers.jpegSize(Base64Url.decode(str(o["jpeg"])))
            val want = o["expect"]
            val gotJson: JsonElement = got?.let { buildJsonObject { put("w", it.w); put("h", it.h) } } ?: JsonNull
            assertWithMessage(str(o["name"])).that(gotJson).isEqualTo(want)
        }
    }

    @Test fun `plCover ops - read, written back`() {
        for (c in arr(obj(v["ops"])["read"])) {
            val b = MirrorWire.readOps(obj(c)["doc"].toString())
            assertWithMessage(str(obj(c)["name"])).that(parse(MirrorWire.opsJson(b.device, b.ops))).isEqualTo(obj(c)["expect"])
        }
    }

    @Test fun `snapshot covers - read, written back (compared sorted by id)`() {
        for (c in arr(obj(v["state"])["read"])) {
            val out = parse(MirrorWire.stateJson(MirrorWire.readState(obj(c)["doc"].toString()))).jsonObject
            val expect = obj(obj(c)["expect"])
            val got = if (out["covers"] != null) JsonObject(out + ("covers" to JsonArray(byId(out["covers"]!!)))) else out
            val want = if (expect["covers"] != null) JsonObject(expect + ("covers" to JsonArray(byId(expect["covers"]!!)))) else expect
            assertWithMessage(str(obj(c)["name"])).that(got).isEqualTo(want)
        }
    }

    @Test fun `the merge - last write wins, the tie rule, removals, and the covers that become dead`() {
        for (c in arr(v["merge"])) {
            val o = obj(c)
            val r = MirrorCovers.applyCovers(recs(o["state"]), o["seq"]!!.jsonPrimitive.long, ins(o["incoming"]))
            val e = obj(o["expect"])
            assertWithMessage(str(o["name"])).that(recsJson(r.recs)).isEqualTo(e["recs"])
            assertWithMessage(str(o["name"])).that(r.dead.sorted()).isEqualTo(arr(e["dead"]).map { str(it) }.sorted())
        }
    }

    @Test fun `deleted playlists - their covers kept through the grace, then dropped`() {
        for (c in arr(v["expire"])) {
            val o = obj(c)
            val deleted = obj(o["deleted"]).mapValues { (_, x) -> hlc(x) }
            val r = MirrorCovers.expireCovers(recs(o["state"]), { deleted[it] }, o["now"]!!.jsonPrimitive.long)
            val e = obj(o["expect"])
            assertWithMessage(str(o["name"])).that(recsJson(r.recs)).isEqualTo(e["recs"])
            assertWithMessage(str(o["name"])).that(r.dead.sorted()).isEqualTo(arr(e["dead"]).map { str(it) }.sorted())
        }
    }

    private fun base(e: JsonElement?): CoverBase? = if (e == null || e is JsonNull) null else obj(e).let {
        CoverBase(hlc(it["at"]), (it["cid"] as? JsonPrimitive)?.takeIf { p -> p.isString }?.content, (it["sha"] as? JsonPrimitive)?.takeIf { p -> p.isString }?.content)
    }

    private fun baseJson(b: CoverBase?): JsonElement = if (b == null) JsonNull else buildJsonObject {
        put("at", hlcJson(b.at))
        put("cid", b.cid?.let(::JsonPrimitive) ?: JsonNull)
        put("sha", b.sha?.let(::JsonPrimitive) ?: JsonNull)
    }

    @Test fun `read back - the device's own ops move its base and end its pending upload`() {
        for (c in arr(v["readBack"])) {
            val o = obj(c)
            val r = MirrorCovers.readBack(base(o["base"]), ref(o["pending"]), str(o["me"]), obj(o["x"]).let { x -> CoverIn(str(x["id"]), hlc(x["at"]), ref(x["cover"])) })
            val e = obj(o["expect"])
            assertWithMessage(str(o["name"])).that(baseJson(r.base)).isEqualTo(e["base"])
            assertWithMessage(str(o["name"])).that(refJson(r.pending)).isEqualTo(e["pending"])
        }
    }

    @Test fun `what a snapshot and an echo carry`() {
        for (c in arr(v["snapshotOut"])) {
            val o = obj(c)
            val got = JsonArray(MirrorCovers.coversOut(recs(o["state"]), o["since"]!!.jsonPrimitive.long).map(::inJson))
            assertWithMessage(str(o["name"])).that(byId(got)).isEqualTo(byId(o["expect"]!!))
        }
        for (c in arr(v["echo"])) {
            val o = obj(c)
            val inSnap = o["inSnapshot"]?.takeIf { it !is JsonNull }?.let(::ins)
            val got = JsonArray(
                MirrorCovers.echoOps(recs(o["state"]), o["since"]!!.jsonPrimitive.long, o["uptoSeq"]!!.jsonPrimitive.long, inSnap).map { x ->
                    buildJsonObject { put("t", "plCover"); put("id", x.id); put("at", hlcJson(x.at)); put("cover", refJson(x.cover)) }
                },
            )
            assertWithMessage(str(o["name"])).that(byId(got)).isEqualTo(byId(o["expect"]!!))
        }
    }

    @Test fun `one playlist's cover on a run - take, send, agree or nothing`() {
        val cases = arr(v["decide"])
        assertThat(cases.size).isAtLeast(20)
        for (c in cases) {
            val o = obj(c)
            val rec = o["rec"]?.takeIf { it !is JsonNull }?.let { r -> obj(r).let { CoverRec(hlc(it["at"]), ref(it["cover"]), 0) } }
            val local = (o["local"] as? JsonPrimitive)?.takeIf { it.isString }?.content
            val got = MirrorCovers.decideCover(
                rec, base(o["base"]), local,
                sends = o["sends"]!!.jsonPrimitive.content == "true", applies = o["applies"]!!.jsonPrimitive.content == "true",
                hold = o["hold"]?.jsonPrimitive?.content == "true",
            )
            assertWithMessage(str(o["name"])).that(got.name.lowercase()).isEqualTo(str(o["expect"]))
        }
    }

    @Test fun `a cover op with a key of the wrong length or an id of another form is skipped`() {
        val good = buildJsonObject {
            put("t", "plCover"); put("id", "m_4fQ8xT2mLp9ZrW1c"); put("at", hlcJson(Hlc(1, 0, "d_P7x2Lk9QwZr4Tn8M")))
            put("cover", buildJsonObject { put("cid", "c_MDEyMzQ1Njc4OTo7PD0-Pw"); put("k", "QEFCQ0RFRkdISUpLTE1OT1BRUlNUVVZXWFlaW1xdXl8"); put("sha", "4KL6Xw6CFgN11rp9hmHjNci-wxVbY3diP7c_djB6CC0"); put("w", 512); put("h", 512) })
        }
        fun read(o: JsonObject) = MirrorWire.readOps(buildJsonObject { put("kind", "stash-mirror-ops"); put("v", 1); put("device", "d_P7x2Lk9QwZr4Tn8M"); put("ops", buildJsonArray { add(o) }) }.toString()).ops
        assertThat(read(good)).hasSize(1)
        val badCover = { patch: Pair<String, JsonElement> -> JsonObject(good + ("cover" to JsonObject(obj(good["cover"]) + patch))) }
        assertThat(read(badCover("k" to JsonPrimitive("short")))).isEmpty()
        assertThat(read(badCover("cid" to JsonPrimitive("c_MDEyMzQ1Njc4OTo7PD0-PQ")))).isEmpty() // last character with unused bits set
        assertThat(read(JsonObject(good - "cover"))).isEmpty() // a missing `cover` is not a removal
    }

    companion object {
        /** Pinned on both sides (stash-player `vectors.test.ts`): change both repos together, or neither. */
        const val COVER_SHA256 = "4d3cbb39796a98974566ebcd0fc95fdec6afb509c840659c9943045d0e6ec4c4"
    }
}
