package com.stash.data.download.lossless.qbdlx

import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Before
import org.junit.Test

class QobuzLoginClientTest {
    private lateinit var server: MockWebServer
    private lateinit var client: QobuzLoginClient
    private val creds = QobuzWebCreds(appId = "712109809", appSecret = "589be88e4538daea11f509d29e4a23b1")

    @Before fun setUp() {
        server = MockWebServer(); server.start()
        // Fake web-creds scrape so login classification is tested without a network.
        client = QobuzLoginClient(OkHttpClient(), QobuzWebCredentialsClient(OkHttpClient())).also {
            it.baseUrl = server.url("/").toString().trimEnd('/')
            it.fetchCreds = { creds }
        }
    }
    @After fun tearDown() { server.shutdown() }

    @Test fun `paid account yields Success with the scraped signing pair`() = runTest {
        server.enqueue(MockResponse().setBody("""{"user_auth_token":"UAT123","user":{"credential":{"parameters":{"lossless_streaming":true}}}}"""))
        val r = client.login("me@example.com", "pw")
        assertThat(r).isInstanceOf(QobuzLoginResult.Success::class.java)
        val ok = r as QobuzLoginResult.Success
        assertThat(ok.token).isEqualTo("UAT123")
        assertThat(ok.appId).isEqualTo("712109809")
        assertThat(ok.appSecret).isEqualTo("589be88e4538daea11f509d29e4a23b1")
        // password is MD5-hashed on the wire, never sent in the clear
        val sent = server.takeRequest().path!!
        assertThat(sent).doesNotContain("password=pw")
        assertThat(sent).contains("app_id=712109809")
    }

    @Test fun `wrong password is InvalidCredentials`() = runTest {
        server.enqueue(MockResponse().setResponseCode(401).setBody("""{"status":"error","message":"Invalid username/email and password combination"}"""))
        assertThat(client.login("me@example.com", "bad")).isEqualTo(QobuzLoginResult.InvalidCredentials)
    }

    @Test fun `free account with null parameters is FreeAccount`() = runTest {
        server.enqueue(MockResponse().setBody("""{"user_auth_token":"UAT","user":{"credential":{"parameters":null}}}"""))
        assertThat(client.login("free@example.com", "pw")).isEqualTo(QobuzLoginResult.FreeAccount)
    }

    @Test fun `free account with empty parameters is FreeAccount`() = runTest {
        server.enqueue(MockResponse().setBody("""{"user_auth_token":"UAT","user":{"credential":{"parameters":{}}}}"""))
        assertThat(client.login("free@example.com", "pw")).isEqualTo(QobuzLoginResult.FreeAccount)
    }

    @Test fun `a 200 with no token is Error`() = runTest {
        server.enqueue(MockResponse().setBody("""{"user":{"credential":{"parameters":{"x":1}}}}"""))
        assertThat(client.login("me@example.com", "pw")).isEqualTo(QobuzLoginResult.Error)
    }

    @Test fun `a 5xx is Error`() = runTest {
        server.enqueue(MockResponse().setResponseCode(503))
        assertThat(client.login("me@example.com", "pw")).isEqualTo(QobuzLoginResult.Error)
    }

    @Test fun `a failed web-creds scrape is Error before any login call`() = runTest {
        val noCreds = QobuzLoginClient(OkHttpClient(), QobuzWebCredentialsClient(OkHttpClient())).also {
            it.baseUrl = server.url("/").toString().trimEnd('/')
            it.fetchCreds = { null }
        }
        assertThat(noCreds.login("me@example.com", "pw")).isEqualTo(QobuzLoginResult.Error)
        assertThat(server.requestCount).isEqualTo(0) // never hit login
    }

    // -- Pasted user_auth_token ---------------------------------------------------

    @Test fun `a paid account's token yields Success with its email`() = runTest {
        server.enqueue(MockResponse().setBody("""{"email":"me@example.com","credential":{"parameters":{"lossless_streaming":true}}}"""))
        val r = client.loginWithToken("  UAT-1.x_y  ")
        assertThat(r).isInstanceOf(QobuzLoginResult.Success::class.java)
        val ok = r as QobuzLoginResult.Success
        assertThat(ok.token).isEqualTo("UAT-1.x_y") // trimmed
        assertThat(ok.email).isEqualTo("me@example.com")
        val req = server.takeRequest()
        assertThat(req.getHeader("X-User-Auth-Token")).isEqualTo("UAT-1.x_y")
        assertThat(req.path).contains("app_id=712109809")
    }

    @Test fun `a token with a non-ASCII character is rejected before any request and never throws`() = runTest {
        // A stray character from a copy: OkHttp would throw an IllegalArgumentException quoting the token.
        assertThat(client.loginWithToken("UAT\u00e9123")).isEqualTo(QobuzLoginResult.InvalidCredentials)
        assertThat(client.loginWithToken("UAT 123")).isEqualTo(QobuzLoginResult.InvalidCredentials)
        assertThat(client.loginWithToken("UAT\n123")).isEqualTo(QobuzLoginResult.InvalidCredentials)
        assertThat(client.loginWithToken("   ")).isEqualTo(QobuzLoginResult.InvalidCredentials)
        assertThat(server.requestCount).isEqualTo(0)
    }

    @Test fun `a failed web-creds scrape is Error for a token too`() = runTest {
        client.fetchCreds = { null }
        assertThat(client.loginWithToken("UAT123")).isEqualTo(QobuzLoginResult.Error)
        assertThat(server.requestCount).isEqualTo(0)
    }

    @Test fun `an unreachable server is Error, not a crash`() = runTest {
        server.shutdown()
        assertThat(client.loginWithToken("UAT123")).isEqualTo(QobuzLoginResult.Error)
    }

    @Test fun `cleanToken keeps letters digits dash underscore and dot only`() {
        assertThat(QobuzLoginClient.cleanToken(" aZ09-_. ")).isEqualTo("aZ09-_.")
        assertThat(QobuzLoginClient.cleanToken("")).isNull()
        assertThat(QobuzLoginClient.cleanToken("a b")).isNull()
        assertThat(QobuzLoginClient.cleanToken("a\u00e9")).isNull()
        assertThat(QobuzLoginClient.cleanToken("a/b")).isNull()
        assertThat(QobuzLoginClient.cleanToken("a".repeat(513))).isNull()
    }

    @Test fun `classifyToken maps 400 and 401 to InvalidCredentials`() {
        assertThat(client.classifyToken(401, "", "t", creds)).isEqualTo(QobuzLoginResult.InvalidCredentials)
        assertThat(client.classifyToken(400, "", "t", creds)).isEqualTo(QobuzLoginResult.InvalidCredentials)
    }

    @Test fun `classifyToken maps other statuses and unreadable bodies to Error`() {
        assertThat(client.classifyToken(500, "", "t", creds)).isEqualTo(QobuzLoginResult.Error)
        assertThat(client.classifyToken(200, "not json", "t", creds)).isEqualTo(QobuzLoginResult.Error)
    }

    @Test fun `classifyToken maps a free account to FreeAccount`() {
        assertThat(client.classifyToken(200, """{"email":"a@b.c","credential":{"parameters":null}}""", "t", creds))
            .isEqualTo(QobuzLoginResult.FreeAccount)
        assertThat(client.classifyToken(200, """{"credential":{"parameters":{}}}""", "t", creds))
            .isEqualTo(QobuzLoginResult.FreeAccount)
        assertThat(client.classifyToken(200, """{"email":"a@b.c"}""", "t", creds)).isEqualTo(QobuzLoginResult.FreeAccount)
    }

    @Test fun `classifyToken keeps the token and the scraped pair for a paid account, a blank email as null`() {
        val r = client.classifyToken(200, """{"email":" ","credential":{"parameters":{"lossless_streaming":true}}}""", "tok", creds)
        assertThat(r).isEqualTo(QobuzLoginResult.Success("tok", creds.appId, creds.appSecret, null))
    }
}
