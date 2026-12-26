package com.stash.data.lyrics.translate

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Buffer
import org.junit.After
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPOutputStream

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class TranslationModelStoreTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val server = MockWebServer()
    private val model = ByteArray(300_000) { (it * 31).toByte() }
    private val vocab = "un deux trois".toByteArray()
    private lateinit var catalogue: ModelCatalogue
    private lateinit var store: TranslationModelStore

    @Before fun setUp() {
        server.start()
        val rows = listOf("model" to model, "vocab" to vocab).map { (name, bytes) ->
            listOf("fr-en", name, packed(bytes).size, bytes.size, sha(bytes), "$name.gz").joinToString("\t")
        }
        catalogue = ModelCatalogue((listOf("# a comment", server.url("/").toString()) + rows).joinToString("\n"))
        store = TranslationModelStore(context, OkHttpClient())
    }

    @After fun tearDown() = server.shutdown()

    private fun packed(bytes: ByteArray) = ByteArrayOutputStream().also { out -> GZIPOutputStream(out).use { it.write(bytes) } }.toByteArray()
    private fun sha(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
    private fun answer(bytes: ByteArray) = MockResponse().setBody(Buffer().write(packed(bytes)))
    private val fr get() = catalogue.model("fr-en")!!

    @Test fun `a model is fetched, unpacked and there after a restart`() = runBlocking<Unit> {
        server.enqueue(answer(model))
        server.enqueue(answer(vocab))
        store.look(catalogue)
        assertThat(store.stored.value).isEmpty()

        var arrived = 0L
        store.fetch(fr) { arrived += it }

        assertThat(arrived).isEqualTo(fr.downloadBytes)
        assertThat(store.file(fr, fr.files.single { it.name == "model" }).readBytes()).isEqualTo(model)
        assertThat(store.stored.value).containsExactly("fr-en", fr.bytes)
        val again = TranslationModelStore(context, OkHttpClient()).also { it.look(catalogue) }
        assertThat(again.stored.value).containsExactly("fr-en", fr.bytes)
        // Only the files' names go out.
        val asked = List(2) { server.takeRequest() }
        assertThat(asked.map { it.path }).containsExactly("/model.gz", "/vocab.gz")
        assertThat(asked.first().headers.names()).containsExactly("Host", "Connection", "Accept-Encoding", "User-Agent")
        assertThat(asked.first().getHeader("User-Agent")).startsWith("okhttp/")
    }

    @Test fun `a file that isn't the one listed doesn't count`() = runBlocking<Unit> {
        server.enqueue(answer(ByteArray(model.size)))
        store.look(catalogue)
        try {
            store.fetch(fr) {}
            fail("a wrong file was kept")
        } catch (expected: DamagedModelException) {
        }
        assertThat(store.stored.value).isEmpty()
        assertThat(File(context.noBackupFilesDir, "translate/fr-en").listFiles()).isEmpty()
    }

    @Test fun `what arrived before a failure isn't fetched twice`() = runBlocking<Unit> {
        server.enqueue(answer(model))
        server.enqueue(MockResponse().setResponseCode(503))
        store.look(catalogue)
        try {
            store.fetch(fr) {}
            fail("503 passed")
        } catch (expected: IOException) {
        }
        server.enqueue(answer(vocab))
        var arrived = 0L
        store.fetch(fr) { arrived += it }
        assertThat(arrived).isEqualTo(fr.downloadBytes)
        assertThat(List(3) { server.takeRequest().path }).containsExactly("/model.gz", "/vocab.gz", "/vocab.gz").inOrder()
    }

    @Test fun `cancelling ends a slow transfer at once`() = runBlocking<Unit> {
        server.enqueue(answer(model).throttleBody(100, 1, TimeUnit.SECONDS))
        store.look(catalogue)
        var arrived = 0L
        val going = async(Dispatchers.IO) { store.fetch(fr) { arrived += it } }
        withTimeout(10_000) { while (arrived == 0L) kotlinx.coroutines.delay(20) }
        going.cancel()
        withTimeout(5_000) {
            try {
                going.await()
                fail("went on")
            } catch (expected: CancellationException) {
            }
        }
        assertThat(store.stored.value).isEmpty()
    }

    @Test fun `deleting takes it off the phone`() = runBlocking<Unit> {
        server.enqueue(answer(model))
        server.enqueue(answer(vocab))
        store.look(catalogue)
        store.fetch(fr) {}
        store.delete("fr-en")
        assertThat(store.stored.value).isEmpty()
        assertThat(File(context.noBackupFilesDir, "translate/fr-en").exists()).isFalse()
    }
}
