package com.stash.core.media.service

import android.graphics.Bitmap
import android.net.Uri
import androidx.media3.common.MediaMetadata
import androidx.media3.common.util.BitmapLoader
import androidx.media3.common.util.UnstableApi
import com.google.common.util.concurrent.ListenableFuture
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.guava.await
import kotlinx.coroutines.guava.future

/**
 * The artwork hand-off's wait, at the session's outermost loader — kept as the wiring seam, but
 * PERMANENTLY DIRECT now (punto 5, and the widgets-and-system switch's full removal in rama
 * «Transiciones de carátulas 2»): the notification, the floating island and the control centre
 * take each new cover at once, so nothing waits here any more and [holdMs] is fed null.
 *
 * [holdMs] returns a wait in ms, or null when nothing waits: the load then lands at once, as
 * before. The first artwork in a process, and a repeat load of the URI on screen, are never
 * held — there is no old cover for them to wait out, and the delegate chain's own cache makes
 * a repeat instant.
 *
 * The wait would happen here, at the outermost loader, so every surface the session serves
 * artwork to sees the same timing; what sits inside (safe copy → cache → sized fetch) is
 * untouched, and the future media3 gets behaves like any other load: the notification keeps
 * the previous artwork until this one completes, then updates itself in place.
 *
 * In-line artwork data in the metadata is not a cover change: it loads at once.
 */
@UnstableApi
internal class CaratulasArtBitmapLoader(
    private val delegate: BitmapLoader,
    private val scope: CoroutineScope,
    private val holdMs: () -> Long?,
) : BitmapLoader by delegate {

    /** The artwork URI this loader is serving now (or holding for): a repeat load never waits. */
    @Volatile private var servedUri: Uri? = null

    override fun loadBitmap(uri: Uri): ListenableFuture<Bitmap> {
        val previous = servedUri
        servedUri = uri
        val hold = holdMs()?.takeIf { it > 0L }
        if (hold == null || previous == null || uri == previous) {
            return delegate.loadBitmap(uri)
        }
        return scope.future {
            delay(hold)
            delegate.loadBitmap(uri).await()
        }
    }

    override fun loadBitmapFromMetadata(metadata: MediaMetadata): ListenableFuture<Bitmap>? {
        if (metadata.artworkData != null) return delegate.loadBitmapFromMetadata(metadata)
        return metadata.artworkUri?.let { loadBitmap(it) }
    }
}
