package com.stash.core.media.service

import android.graphics.Bitmap
import android.net.Uri
import androidx.media3.common.util.BitmapLoader
import androidx.media3.common.util.UnstableApi
import com.google.common.truth.Truth.assertThat
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.guava.await
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * The MediaSession artwork hand-off's wait (rama `configuracion`), on its own: a changed URI
 * waits out the hold before the delegate is asked; the first artwork in the process, a repeat
 * of the URI on screen, and a null or zero hold never wait. The delegate's other paths
 * (in-line artwork data, decode) pass straight through.
 *
 * Runs on Robolectric (the module's other Android-environment harness, [com.stash.core.media.equalizer.EqStoreTest],
 * does the same): on the plain JVM android.jar android.net.Uri and android.graphics.Bitmap are
 * returnDefaultValues stubs, and every Uri.parse call died with "parse(...) must not be null"
 * (run 51755852964, 2026-12-25 — the class first ran at all only once the full-suite job could
 * finish inside its cap; it had been cancelled at 20 minutes since 2026-12-17).
 */
@OptIn(UnstableApi::class)
@RunWith(RobolectricTestRunner::class)
class CaratulasArtBitmapLoaderTest {

    private class FakeLoader : BitmapLoader {
        val loads = mutableListOf<Uri>()
        var decodeLoads = 0

        override fun supportsMimeType(mimeType: String): Boolean = true

        override fun loadBitmap(uri: Uri): ListenableFuture<Bitmap> {
            loads += uri
            return Futures.immediateFuture(Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888))
        }

        override fun decodeBitmap(data: ByteArray): ListenableFuture<Bitmap> {
            decodeLoads++
            return Futures.immediateFuture(Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888))
        }
    }

    private fun loader(delegate: FakeLoader, hold: Long?): CaratulasArtBitmapLoader =
        CaratulasArtBitmapLoader(delegate, CoroutineScope(Dispatchers.Default)) { hold }

    @Test fun `a changed uri waits out the hold`() = runBlocking {
        val delegate = FakeLoader()
        val loader = loader(delegate, hold = 200L)
        loader.loadBitmap(Uri.parse("https://art/old")) // the first cover: served at once
        assertThat(delegate.loads).hasSize(1)

        val started = System.nanoTime()
        withTimeout(5_000) { loader.loadBitmap(Uri.parse("https://art/new")).await() }
        val waitedMs = (System.nanoTime() - started) / 1_000_000

        assertThat(delegate.loads)
            .containsExactly(Uri.parse("https://art/old"), Uri.parse("https://art/new"))
            .inOrder()
        assertThat(waitedMs).isAtLeast(200L)
    }

    @Test fun `a repeat of the uri on screen never waits`() = runBlocking {
        val delegate = FakeLoader()
        val loader = loader(delegate, hold = 5_000L)
        loader.loadBitmap(Uri.parse("https://art/one"))
        val started = System.nanoTime()
        loader.loadBitmap(Uri.parse("https://art/one")).get()
        val waitedMs = (System.nanoTime() - started) / 1_000_000

        assertThat(waitedMs).isAtMost(1_000L)
        assertThat(delegate.loads).hasSize(2)
    }

    @Test fun `a null or zero hold loads at once`() = runBlocking {
        val delegate = FakeLoader()
        loader(delegate, hold = null).loadBitmap(Uri.parse("https://art/a")).get()
        loader(delegate, hold = 0L).loadBitmap(Uri.parse("https://art/b")).get()
        assertThat(delegate.loads).containsExactly(Uri.parse("https://art/a"), Uri.parse("https://art/b")).inOrder()
    }

    @Test fun `in-line artwork data passes straight through`() = runBlocking {
        val delegate = FakeLoader()
        val loader = loader(delegate, hold = 5_000L)
        val metadata = androidx.media3.common.MediaMetadata.Builder()
            .setArtworkData(ByteArray(4), androidx.media3.common.MediaMetadata.PICTURE_TYPE_FRONT_COVER)
            .build()

        assertThat(loader.loadBitmapFromMetadata(metadata)).isNotNull()
        assertThat(delegate.decodeLoads).isEqualTo(1)
        assertThat(delegate.loads).isEmpty()
    }

    @Test fun `the metadata uri path goes through the hold`() = runBlocking {
        val delegate = FakeLoader()
        val loader = loader(delegate, hold = 100L)
        val metadata = androidx.media3.common.MediaMetadata.Builder()
            .setArtworkUri(Uri.parse("https://art/meta"))
            .build()

        withTimeout(5_000) { loader.loadBitmapFromMetadata(metadata)!!.await() }
        assertThat(delegate.loads).containsExactly(Uri.parse("https://art/meta")).inOrder()
    }
}
