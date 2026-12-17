package com.stash.core.data.supporter

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import com.google.common.truth.Truth.assertThat
import com.stash.core.data.FakeKeystore
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import java.io.File
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SupporterRepositoryTest {

    @get:Rule val tmp = TemporaryFolder()

    private val server = MockWebServer()
    private val phone = FakeKeystore()
    private val scopes = mutableListOf<CoroutineScope>()
    private lateinit var repo: SupporterRepository

    @Before fun setUp() {
        server.start()
        // The tip-jar URL as BuildConfig has it: the bare Worker, sometimes with a trailing path.
        repo = SupporterRepository(null, OkHttpClient(), server.url("/supporters.json").toString(), phone.seal)
    }

    @After fun tearDown() {
        server.shutdown()
        scopes.forEach { it.cancel() }
    }

    private fun json(code: Int, body: String) =
        MockResponse().setResponseCode(code).setHeader("Content-Type", "application/json").setBody(body)

    @Test fun `start posts the trimmed, lower-cased email to the tip jar's root route`() = runBlocking {
        server.enqueue(json(202, """{"ok":true}"""))

        assertThat(repo.claimStart("  Fan@Example.COM ")).isEqualTo(ClaimResult.CodeSent)

        val req = server.takeRequest(2, TimeUnit.SECONDS)!!
        assertThat(req.method).isEqualTo("POST")
        assertThat(req.path).isEqualTo("/claim/email/start")
        assertThat(req.getHeader("Content-Type")).startsWith("application/json")
        assertThat(req.body.readUtf8()).isEqualTo("""{"email":"fan@example.com"}""")
    }

    @Test fun `start sorts the tip jar's refusals`() = runBlocking {
        server.enqueue(json(400, """{"error":"bad_email"}"""))
        server.enqueue(json(429, """{"error":"rate_limited"}""").setHeader("Retry-After", "120"))
        server.enqueue(json(503, """{"error":"not_configured"}"""))
        server.enqueue(json(500, "oops"))

        assertThat(repo.claimStart("a@b.co")).isEqualTo(ClaimResult.BadEmail)
        assertThat(repo.claimStart("a@b.co")).isEqualTo(ClaimResult.RateLimited(120))
        assertThat(repo.claimStart("a@b.co")).isEqualTo(ClaimResult.NotConfigured)
        assertThat(repo.claimStart("a@b.co")).isEqualTo(ClaimResult.Unreachable)
    }

    @Test fun `an email that cannot be one is refused without a request`() = runBlocking {
        for (bad in listOf("", "fan", "fan@", "@x.com", "a@b@c.com", "fan@localhost", "fan @x.com")) {
            assertThat(repo.claimStart(bad)).isEqualTo(ClaimResult.BadEmail)
        }
        assertThat(server.requestCount).isEqualTo(0)
    }

    @Test fun `a right code stores the token`() = runBlocking {
        server.enqueue(json(200, """{"token":"eyJ0aWVyIjoic3VwcG9ydGVyIn0.c2ln"}"""))

        assertThat(repo.claimVerify("fan@example.com", "123 456")).isEqualTo(ClaimResult.Unlocked)
        assertThat(repo.tokenNow()).isEqualTo("eyJ0aWVyIjoic3VwcG9ydGVyIn0.c2ln")
        assertThat(repo.token.value).isEqualTo("eyJ0aWVyIjoic3VwcG9ydGVyIn0.c2ln")

        val req = server.takeRequest(2, TimeUnit.SECONDS)!!
        assertThat(req.path).isEqualTo("/claim/email/verify")
        assertThat(req.body.readUtf8()).isEqualTo("""{"email":"fan@example.com","code":"123456"}""")
    }

    @Test fun `verify sorts refused, rate-limited and unconfigured answers and stores nothing`() = runBlocking {
        // Wrong, expired, never asked for and too many tries all answer 401 bad_code now.
        server.enqueue(json(401, """{"error":"bad_code"}"""))
        server.enqueue(json(410, """{"error":"expired"}""")) // a tip jar from before that change
        server.enqueue(json(429, """{"error":"rate_limited"}""").setHeader("Retry-After", "60"))
        server.enqueue(json(429, """{"error":"too_many_tries"}"""))
        server.enqueue(json(503, """{"error":"not_configured"}"""))

        assertThat(repo.claimVerify("a@b.co", "111111")).isEqualTo(ClaimResult.BadCode)
        assertThat(repo.claimVerify("a@b.co", "111111")).isEqualTo(ClaimResult.BadCode)
        // 429 is only ever the rate limiter, whatever its body says.
        assertThat(repo.claimVerify("a@b.co", "111111")).isEqualTo(ClaimResult.RateLimited(60))
        assertThat(repo.claimVerify("a@b.co", "111111")).isEqualTo(ClaimResult.RateLimited(null))
        assertThat(repo.claimVerify("a@b.co", "111111")).isEqualTo(ClaimResult.NotConfigured)
        assertThat(repo.tokenNow()).isNull()
    }

    @Test fun `a code that is not six digits is refused without a request`() = runBlocking {
        assertThat(repo.claimVerify("a@b.co", "12345")).isEqualTo(ClaimResult.BadCode)
        assertThat(repo.claimVerify("a@b.co", "1234567")).isEqualTo(ClaimResult.BadCode)
        assertThat(server.requestCount).isEqualTo(0)
    }

    @Test fun `a 200 without a header-safe token is not stored`() = runBlocking {
        server.enqueue(json(200, """{"token":"bad\r\nX-Evil: 1"}"""))
        server.enqueue(json(200, """{"nope":1}"""))

        assertThat(repo.claimVerify("a@b.co", "123456")).isEqualTo(ClaimResult.Unreachable)
        assertThat(repo.claimVerify("a@b.co", "123456")).isEqualTo(ClaimResult.Unreachable)
        assertThat(repo.tokenNow()).isNull()
    }

    @Test fun `no tip-jar URL in the build is not configured, with no request`() = runBlocking {
        val bare = SupporterRepository(null, OkHttpClient(), "", phone.seal)
        assertThat(bare.claimStart("a@b.co")).isEqualTo(ClaimResult.NotConfigured)
        assertThat(bare.claimVerify("a@b.co", "123456")).isEqualTo(ClaimResult.NotConfigured)
    }

    @Test fun `an unreachable tip jar says so`() = runBlocking {
        server.shutdown()
        assertThat(repo.claimStart("a@b.co")).isEqualTo(ClaimResult.Unreachable)
    }

    @Test fun `the token survives a restart and clear removes it`() = runBlocking {
        val file = File(tmp.root, "supporter.preferences_pb")
        fun open(): SupporterRepository {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO).also { scopes += it }
            val store = PreferenceDataStoreFactory.create(scope = scope) { file }
            return SupporterRepository(store, OkHttpClient(), server.url("/").toString(), phone.seal, scope)
        }
        val first = open()
        server.enqueue(json(200, """{"token":"tok.en"}"""))
        assertThat(first.claimVerify("a@b.co", "123456")).isEqualTo(ClaimResult.Unlocked)
        scopes.removeAt(0).coroutineContext[Job]!!.cancelAndJoin() // the "process" ends; one DataStore per file
        assertThat(file.readText(Charsets.ISO_8859_1)).doesNotContain("tok.en")

        val second = open()
        assertThat(second.tokenNow()).isEqualTo("tok.en")
        second.clear()
        assertThat(second.tokenNow()).isNull()
        scopes.removeAt(0).coroutineContext[Job]!!.cancelAndJoin()

        assertThat(open().tokenNow()).isNull()
    }

    @Test fun `a token an older version saved readable still works, and is sealed`() = runBlocking {
        val file = File(tmp.root, "supporter.preferences_pb")
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO).also { scopes += it }
        val store = PreferenceDataStoreFactory.create(scope = scope) { file }
        store.edit { it[stringPreferencesKey("token")] = "tok.old" }
        val repo = SupporterRepository(store, OkHttpClient(), server.url("/").toString(), phone.seal, scope)
        assertThat(repo.tokenNow()).isEqualTo("tok.old")
        kotlinx.coroutines.withTimeout(5_000) { while ("tok.old" in file.readText(Charsets.ISO_8859_1)) kotlinx.coroutines.delay(10) }
        assertThat(repo.tokenNow()).isEqualTo("tok.old")
    }

    @Test fun `a pass is asked for with the token, kept while it holds, and asked for again when it has run out or is refused`() = runBlocking {
        assertThat(repo.opusPass()).isEqualTo(OpusPass.None)
        server.enqueue(json(200, """{"token":"tok.sig"}"""))
        repo.claimVerify("fan@example.com", "123456")
        server.takeRequest(2, TimeUnit.SECONDS)

        server.enqueue(json(200, """{"pass":"p1.sig","exp":2000}"""))
        assertThat(repo.opusPass(nowMs = 1_000_000)).isEqualTo(OpusPass.Ok("p1.sig"))
        val req = server.takeRequest(2, TimeUnit.SECONDS)!!
        assertThat(req.path).isEqualTo("/claim/pass")
        assertThat(req.body.readUtf8()).isEqualTo("""{"token":"tok.sig"}""")
        // Still good: no request.
        assertThat(repo.opusPass(nowMs = 1_500_000)).isEqualTo(OpusPass.Ok("p1.sig"))
        assertThat(server.requestCount).isEqualTo(2)
        // About to run out, then refused by the Worker: a new one each time.
        server.enqueue(json(200, """{"pass":"p2.sig","exp":9000}"""))
        assertThat(repo.opusPass(nowMs = 1_950_000)).isEqualTo(OpusPass.Ok("p2.sig"))
        server.enqueue(json(200, """{"pass":"p3.sig","exp":9000}"""))
        assertThat(repo.opusPass(fresh = true, nowMs = 1_950_000)).isEqualTo(OpusPass.Ok("p3.sig"))

        server.enqueue(json(403, """{"error":"lapsed","until":1700}"""))
        assertThat(repo.opusPass(fresh = true)).isEqualTo(OpusPass.Lapsed(1700))
        server.enqueue(json(401, """{"error":"reclaim"}"""))
        assertThat(repo.opusPass()).isEqualTo(OpusPass.Reclaim)
        server.enqueue(json(503, """{"error":"unavailable"}"""))
        assertThat(repo.opusPass()).isEqualTo(OpusPass.Unknown)
        // A new claim starts over: the old pass is not another token's.
        server.enqueue(json(200, """{"pass":"p4.sig","exp":99999999999}"""))
        assertThat(repo.opusPass()).isEqualTo(OpusPass.Ok("p4.sig"))
        server.enqueue(json(200, """{"token":"tok2.sig"}"""))
        repo.claimVerify("fan@example.com", "123456")
        server.enqueue(json(403, """{"error":"lapsed","until":5}"""))
        assertThat(repo.opusPass()).isEqualTo(OpusPass.Lapsed(5))
    }
}
