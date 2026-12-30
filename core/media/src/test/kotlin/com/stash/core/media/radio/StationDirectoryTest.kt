package com.stash.core.media.radio

import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Test
import java.io.IOException

class StationDirectoryTest {
    private val requests = mutableListOf<HttpUrl>()
    private var discoveries = 0
    private var servers = listOf("up.api.radio-browser.info")
    private val directory = StationDirectory(OkHttpClient.Builder().addInterceptor { chain ->
        val request = chain.request()
        requests.add(request.url)
        if (request.url.host == "down.api.radio-browser.info") throw IOException("Unavailable")
        val json = when (request.url.encodedPath) {
            "/json/tags" -> """[{"name":"jazz"},{"name":"jazz"},{"name":"rock"}]"""
            "/json/countries" -> """[{"name":"The United States Of America","iso_3166_1":"US"}]"""
            "/json/languages" -> """[{"name":"french"},{"name":"english"}]"""
            else -> """[{"name":"Coast FM","url":"https://radio.example.org/live","tags":"folk,jazz","language":"english,french","countrycode":"CA"}]"""
        }
        Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
            .body(json.toResponseBody("application/json".toMediaType())).build()
    }.build()) {
        discoveries++
        servers
    }

    @Test fun `failed mirror is skipped and the working one is reused for browsing and search`() = runBlocking {
        servers = listOf("untrusted.example", "down.api.radio-browser.info", "UP.api.radio-browser.info.")
        directory.choices(StationFilter.LANGUAGE)
        directory.search(StationFilter.NAME, "")
        assertThat(requests.map { it.host }).containsExactly(
            "down.api.radio-browser.info", "up.api.radio-browser.info", "up.api.radio-browser.info",
        ).inOrder()
        assertThat(requests.all { it.isHttps }).isTrue()
        assertThat(discoveries).isEqualTo(1)
        assertThat(requests.last().queryParameter("is_https")).isEqualTo("true")
    }

    @Test fun `searches send the right field and casing, including punctuation in names`() = runBlocking {
        for ((filter, query, expected) in listOf(
            Triple(StationFilter.NAME, "  Coast & FM + 1 ", "name" to "Coast & FM + 1"),
            Triple(StationFilter.GENRE, " Jazz ", "tag" to "jazz"),
            Triple(StationFilter.LANGUAGE, "FrEnCh", "language" to "french"),
            Triple(StationFilter.COUNTRY, "canada", "countrycode" to "CA"),
            Triple(StationFilter.COUNTRY, "Uk", "countrycode" to "GB"),
            Triple(StationFilter.COUNTRY, "USA", "countrycode" to "US"),
            Triple(StationFilter.COUNTRY, "de", "countrycode" to "DE"),
            Triple(StationFilter.COUNTRY, "new zea", "country" to "New Zea"),
        )) {
            val station = directory.search(filter, query).single()
            val url = requests.last()
            assertThat(url.encodedPath).isEqualTo("/json/stations/search")
            assertThat(url.queryParameter("is_https")).isEqualTo("true")
            assertThat(url.queryParameterNames - setOf("is_https", "limit", "hidebroken", "order", "reverse")).containsExactly(expected.first)
            assertThat(url.queryParameter(expected.first)).isEqualTo(expected.second)
            if (filter == StationFilter.GENRE) assertThat(station.detail).isEqualTo("jazz · Canada")
            if (filter == StationFilter.LANGUAGE) assertThat(station.detail).isEqualTo("french · Canada")
        }
    }

    @Test fun `blank categories browse directory values and never fall back to popular stations`() = runBlocking {
        assertThat(directory.choices(StationFilter.GENRE)).containsExactly("Jazz", "Rock").inOrder()
        val country = directory.choices(StationFilter.COUNTRY).single()
        assertThat(country).isEqualTo("United States")
        assertThat(directory.choices(StationFilter.LANGUAGE)).containsExactly("French", "English").inOrder()
        directory.search(StationFilter.COUNTRY, "  ")
        assertThat(requests.map { it.encodedPath }).containsExactly("/json/tags", "/json/countries", "/json/languages").inOrder()
        directory.search(StationFilter.COUNTRY, country)
        assertThat(requests.last().queryParameter("countrycode")).isEqualTo("US")
        directory.search(StationFilter.NAME, "")
        assertThat(requests.last().queryParameter("name")).isNull()
    }

    @Test fun `pasted stream URLs never reach any directory endpoint`() = runBlocking {
        assertThat(directory.search(StationFilter.FAVOURITES, "private")).isEmpty()
        assertThat(directory.choices(StationFilter.FAVOURITES)).isEmpty()
        for (filter in StationFilter.entries - StationFilter.FAVOURITES) {
            val stream = "https://radio.example.org/feed?key=private"
            assertThat(directory.search(filter, stream).single().url).isEqualTo(stream)
        }
        assertThat(directory.search(StationFilter.NAME, "http://fm.example.org/live")).isEmpty()
        assertThat(discoveries).isEqualTo(0)
        assertThat(requests).isEmpty()
    }
}
