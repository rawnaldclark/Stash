package com.stash.core.data.weblink.account

import com.google.common.truth.Truth.assertThat
import com.stash.core.data.weblink.DeviceAuth
import com.stash.core.data.weblink.RotateBody
import com.stash.core.data.weblink.SyncApiClient
import com.stash.core.data.weblink.SyncEnvelope
import com.stash.core.data.weblink.SyncErrorCode
import com.stash.core.data.weblink.SyncResult
import com.stash.core.data.weblink.WebLinkConfig
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Test

/**
 * The account routes on the wire (MP3APK `infra/sync-worker/README.md` "Accounts"): method, path, who signs, the
 * `X-Stash-Space` header on a member's routes, what a body carries and leaves out, and the new errors.
 */
class AccountApiClientTest {
    private val web = MockWebServer()
    private val client = SyncApiClient(OkHttpClient(), WebLinkConfig(web.url("/").toString().trimEnd('/'), enabled = true, accounts = true))
    private val auth = DeviceAuth("d_P7x2Lk9QwZr4Tn8M", ByteArray(32) { 7 })
    private val env = SyncEnvelope(1, "AAAAAAAAAAAAAAAA", "c".repeat(40), "p".repeat(87))
    private val kdf = AccountKdf(m = 65536, t = 3, p = 1, salt = "AAECAwQFBgcICQoLDA0ODw")
    private val vault = AccountVault("QEFCQ0RFRkdISUpL", "v".repeat(40))
    private val key = "k".repeat(43)

    @After fun stop() = web.shutdown()

    private fun json(code: Int, body: String) = MockResponse().setResponseCode(code).setHeader("Content-Type", "application/json").setBody(body)
    private fun body(text: String) = Json.parseToJsonElement(text).jsonObject

    @Test fun `start and login are anyone's - no device header, no space header`() = runTest {
        web.enqueue(json(200, """{"kdf":{"alg":"argon2id","m":32768,"t":4,"p":1,"salt":"EBESExQVFhcYGRobHB0eHw"}}"""))
        val start = (client.accountStart("listener_one") as SyncResult.Ok).value
        assertThat(start.kdf).isEqualTo(AccountKdf("argon2id", 32768, 4, 1, "EBESExQVFhcYGRobHB0eHw"))
        var req = web.takeRequest()
        assertThat(req.method + " " + req.path).isEqualTo("POST /v1/account/start")
        assertThat(req.getHeader("Authorization")).isNull()
        assertThat(body(req.body.readUtf8()).toString()).isEqualTo("""{"name":"listener_one"}""")

        web.enqueue(json(200, """{"vault":{"n":"QEFCQ0RFRkdISUpL","c":"abc"},"envelope":null,"older":[],"epoch":3,"spaceId":"s_x","pub":"P","ticket":null,"record":{"on":true,"at":5,"wording":"w"},"recovery":true}"""))
        val device = NewDevice(auth.deviceId, "phone", "pub", "hash")
        val login = (client.accountLogin(AccountLoginBody("listener_one", authKey = key, device = device)) as SyncResult.Ok).value
        assertThat(login.envelope).isNull()
        assertThat(login.ticket).isNull()
        assertThat(login.epoch).isEqualTo(3)
        assertThat(login.record).isEqualTo(AccountRecord(true, 5, "w"))
        req = web.takeRequest()
        assertThat(req.method + " " + req.path).isEqualTo("POST /v1/account/login")
        assertThat(req.getHeader("Authorization")).isNull()
        assertThat(req.getHeader("X-Stash-Space")).isNull()
        val sent = body(req.body.readUtf8())
        // Exactly one proof, and a device with no label.
        assertThat(sent.keys).containsExactly("name", "authKey", "device")
        assertThat(sent.getValue("device").jsonObject.keys).containsExactly("id", "type", "pub", "tokenHash")
    }

    @Test fun `sign-up is signed by the device and names its space in the body, not in a header`() = runTest {
        web.enqueue(json(201, """{"name":"listener_one","spaceId":"s_x","epoch":1,"keyEpoch":1,"createdAt":10,"expiresAt":20}"""))
        val created = client.accountCreate(
            auth,
            AccountCreateBody("listener_one", kdf, key, vault, "pub", record = RecordChoice(false, "2026-11-29"), envelope = env, space = AccountSpace(id = "s_x")),
        )
        assertThat((created as SyncResult.Ok).value.expiresAt).isEqualTo(20)
        val req = web.takeRequest()
        assertThat(req.method + " " + req.path).isEqualTo("POST /v1/account")
        assertThat(req.getHeader("Authorization")).isEqualTo(auth.header)
        assertThat(req.getHeader("X-Stash-Space")).isNull()
        val sent = body(req.body.readUtf8())
        // No recovery code: its two fields are left out, never sent as null. Nor is the unused half of `space`.
        assertThat(sent.keys).containsExactly("name", "kdf", "authKey", "vaultPw", "pub", "record", "envelope", "space")
        assertThat(sent.getValue("space").toString()).isEqualTo("""{"id":"s_x"}""")
        assertThat(sent.getValue("record").toString()).isEqualTo("""{"on":false,"wording":"2026-11-29"}""")
    }

    @Test fun `a member's routes carry X-Stash-Space and the device header`() = runTest {
        suspend fun check(method: String, path: String, call: suspend () -> SyncResult<*>, answer: MockResponse = MockResponse().setResponseCode(204)) {
            web.enqueue(answer)
            assertThat(call()).isInstanceOf(SyncResult.Ok::class.java)
            val req = web.takeRequest()
            assertThat(req.method + " " + req.path).isEqualTo("$method $path")
            assertThat(req.getHeader("X-Stash-Space")).isEqualTo("s_x")
            assertThat(req.getHeader("Authorization")).isEqualTo(auth.header)
        }
        check("GET", "/v1/account", { client.account(auth, "s_x") }, json(200, """{"name":"listener_one","keyEpoch":2,"pwChangedAt":9,"recovery":true,"devices":[]}"""))
        check("PUT", "/v1/account/password", { client.accountPassword(auth, "s_x", AccountPasswordBody(kdf, key, vault)) }, json(200, """{"pwChangedAt":11}"""))
        check("PUT", "/v1/account/recovery", { client.accountRecovery(auth, "s_x", AccountRecoveryBody(key, vault)) })
        check("POST", "/v1/account/reset", { client.accountReset(auth, "s_x", AccountResetBody("pub", kdf, key, vault, envelope = env, keep = auth.deviceId)) }, json(200, """{"keyEpoch":2,"removed":3}"""))
        check("PUT", "/v1/account/record", { client.accountRecord(auth, "s_x", RecordChoice(true, "w")) }, json(200, """{"record":{"on":true,"at":4,"wording":"w"}}"""))
        check("DELETE", "/v1/account", { client.accountDelete(auth, "s_x", AccountDeleteBody(key)) })
    }

    @Test fun `delete sends the password proof in its body`() = runTest {
        web.enqueue(MockResponse().setResponseCode(204))
        client.accountDelete(auth, "s_x", AccountDeleteBody(key))
        assertThat(web.takeRequest().body.readUtf8()).isEqualTo("""{"authKey":"$key"}""")
    }

    @Test fun `the join by ticket is the device's own call on the space`() = runTest {
        web.enqueue(json(201, """{"device":"d_P7x2Lk9QwZr4Tn8M","type":"phone","epoch":2}"""))
        val joined = (client.joinByTicket(auth, "s_x", TicketJoinBody(key, env)) as SyncResult.Ok).value
        assertThat(joined.epoch).isEqualTo(2)
        val req = web.takeRequest()
        assertThat(req.method + " " + req.path).isEqualTo("POST /v1/spaces/s_x/join")
        assertThat(req.getHeader("Authorization")).isEqualTo(auth.header)
        assertThat(body(req.body.readUtf8()).keys).containsExactly("ticket", "labelCt")
    }

    @Test fun `the new errors - denied, wait with how long, taken, full, account_envelope with the key epoch`() = runTest {
        val device = NewDevice(auth.deviceId, "phone", "pub", "hash")
        web.enqueue(json(401, """{"error":{"code":"denied","message":"That name and password don't match"}}"""))
        val denied = client.accountLogin(AccountLoginBody("listener_one", authKey = key, device = device)) as SyncResult.Error
        assertThat(denied.code).isEqualTo(SyncErrorCode.DENIED)
        assertThat(denied.revoked).isFalse()

        web.enqueue(json(429, """{"error":{"code":"wait","message":"Too many tries"},"retryAfter":240}""").setHeader("Retry-After", "240"))
        val wait = client.accountLogin(AccountLoginBody("listener_one", authKey = key, device = device)) as SyncResult.Error
        assertThat(wait.code).isEqualTo(SyncErrorCode.WAIT)
        assertThat(wait.waitSeconds).isEqualTo(240)
        // Without the header (a proxy dropped it) the body still says how long.
        web.enqueue(json(429, """{"error":{"code":"wait","message":"Too many tries"},"retryAfter":120}"""))
        assertThat((client.accountLogin(AccountLoginBody("listener_one", authKey = key, device = device)) as SyncResult.Error).waitSeconds).isEqualTo(120)

        for (code in listOf(SyncErrorCode.TAKEN, SyncErrorCode.HAS_ACCOUNT, SyncErrorCode.SALT, SyncErrorCode.FULL)) {
            web.enqueue(json(409, """{"error":{"code":"$code","message":"m"}}"""))
            assertThat((client.accountPassword(auth, "s_x", AccountPasswordBody(kdf, key, vault)) as SyncResult.Error).code).isEqualTo(code)
        }
        web.enqueue(json(404, """{"error":{"code":"no_account","message":"This link has no account"}}"""))
        assertThat((client.account(auth, "s_x") as SyncResult.Error).code).isEqualTo(SyncErrorCode.NO_ACCOUNT)

        web.enqueue(json(409, """{"error":{"code":"account_envelope","message":"Seal the key for the account too"},"epoch":4,"account":{"keyEpoch":2}}"""))
        val r = client.rotate(auth, "s_x", RotateBody(5, mapOf("d_a" to env, "acct" to env), accountEpoch = 1)) as SyncResult.Error
        assertThat(r.code).isEqualTo(SyncErrorCode.ACCOUNT_ENVELOPE)
        assertThat(r.epoch).isEqualTo(4)
        assertThat(r.accountKeyEpoch).isEqualTo(2)
        assertThat(body(web.takeRequest().let { web.takeRequest(); web.takeRequest(); web.takeRequest(); web.takeRequest(); web.takeRequest(); web.takeRequest(); web.takeRequest(); web.takeRequest().body.readUtf8() }).getValue("accountEpoch").toString()).isEqualTo("1")
    }

    @Test fun `the space's status says which account it belongs to, and a plain link's says nothing`() = runTest {
        web.enqueue(json(200, """{"spaceId":"s_x","me":"d_a","epoch":2,"devices":[],"account":{"name":"listener_one","keyEpoch":2,"pwChangedAt":77}}"""))
        assertThat((client.space(auth, "s_x") as SyncResult.Ok).value.account).isEqualTo(SpaceAccount("listener_one", 2, 77))
        web.enqueue(json(200, """{"spaceId":"s_x","me":"d_a","epoch":2,"devices":[]}"""))
        assertThat((client.space(auth, "s_x") as SyncResult.Ok).value.account).isNull()
    }
}
