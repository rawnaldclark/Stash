package com.stash.data.download.lossless.tidal

import android.util.Log
import com.stash.addons.contract.Resource
import com.stash.core.addons.AddonFailure
import com.stash.core.addons.AddonResult
import com.stash.core.addons.HttpAddonClient
import com.stash.core.addons.InTreeAddonRegistry
import com.stash.core.addons.NamedRungAddons
import com.stash.core.data.db.dao.AddonRefDao
import com.stash.core.data.discography.TidalAlbumException
import com.stash.core.data.discography.TidalAlbumException.Reason
import com.stash.core.data.discography.TidalAlbumFetcher
import com.stash.data.ytmusic.model.AlbumDetail
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.cancellation.CancellationException

/**
 * Tidal albums for the album page, from the first-party Tidal add-on's `album` and `track` routes ([HttpAddonClient], which
 * authenticates the call as it does every other: no token is held here). It never streams and never searches: each song of
 * the page is also written, in the background and in one transaction, to the add-on's ref cache under its own `td:` id, so
 * playing it asks `/stream` for exactly that song ([TidalAlbumMapper.refFor]). The add-on is found, waited for and its
 * manifest refreshed by [TidalAddonFinder].
 */
@Singleton
class TidalAlbumFetcherImpl @Inject constructor(
    private val registry: InTreeAddonRegistry,
    private val client: HttpAddonClient,
    private val wires: TidalWires,
    private val refs: AddonRefDao,
) : TidalAlbumFetcher {

    private val finder = TidalAddonFinder(
        addons = registry.addons,
        switchedOff = wires::switchedOff,
        // Not settled while the registry is still reading either: the config is applied a moment before its add-on is published.
        settled = { wires.offSettled() && !registry.reading.value },
        // Only Stash's own Tidal manifest, and the registry's retry schedule is left alone.
        refresh = { registry.refreshFirstParty(NamedRungAddons.TIDAL) },
    )

    private val seeding = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override suspend fun getAlbum(albumId: String): AlbumDetail {
        require(ID.matches(albumId)) { "not a Tidal id" }
        val addon = finder.find(Resource.ALBUM)
        // Off the caller's thread: the reply is read and checked where this resumes, and that is not the main thread's work.
        val detail = withContext(Dispatchers.Default) {
            when (val r = client.album(addon, "td:$albumId")) {
                is AddonResult.Ok -> TidalAlbumMapper.toDetail(r.value)
                is AddonResult.Failed -> throw failed("album", r)
            }
        }
        // The page shows first; the rows follow.
        seeding.launch { seed(refs, detail) }
        return detail
    }

    override suspend fun albumIdOfTrack(trackId: String): String {
        require(ID.matches(trackId)) { "not a Tidal id" }
        val addon = finder.find(Resource.TRACK)
        val item = withContext(Dispatchers.Default) {
            when (val r = client.track(addon, "td:$trackId")) {
                is AddonResult.Ok -> r.value
                is AddonResult.Failed -> throw failed("track", r)
            }
        } ?: throw TidalAlbumException(Reason.NOT_FOUND)
        return item.albumId?.let(TidalAlbumMapper::bare)?.takeIf { ID.matches(it) }
            ?: throw TidalAlbumException(Reason.NOT_FOUND)
    }

    private fun failed(what: String, r: AddonResult.Failed): TidalAlbumException {
        // A manifest that said it had the route and then did not take the call is an add-on still updating.
        val reason = if (r.failure == AddonFailure.NotOffered) Reason.UPDATING else TidalAlbumMapper.reasonOf(r.failure)
        // The kind of failure only: the add-on's address and token never reach a log.
        Log.w(TAG, "tidal $what failed: ${r.failure.javaClass.simpleName} -> $reason")
        return TidalAlbumException(reason)
    }

    companion object {
        private const val TAG = "TidalAlbumFetcher"
        private val ID = Regex("[1-9][0-9]{0,9}")

        /**
         * Writes the rows [TidalAlbumMapper.rowsToWrite] says are new or changed, in one transaction. Best effort: a row that
         * cannot be written only costs the first play a search.
         */
        internal suspend fun seed(refs: AddonRefDao, detail: AlbumDetail, nowMs: Long = System.currentTimeMillis()) {
            try {
                val rows = detail.tracks.mapNotNull { TidalAlbumMapper.refFor(it, detail.title, nowMs) }
                if (rows.isEmpty()) return
                val known = refs.getAll(rows.first().addonId, rows.map { it.songKey })
                val fresh = TidalAlbumMapper.rowsToWrite(rows, known)
                if (fresh.isNotEmpty()) refs.upsertAll(fresh)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "seeding the album's songs failed: ${e.javaClass.simpleName}")
            }
        }
    }
}
