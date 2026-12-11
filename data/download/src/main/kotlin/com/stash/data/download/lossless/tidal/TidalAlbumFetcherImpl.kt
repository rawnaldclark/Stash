package com.stash.data.download.lossless.tidal

import android.util.Log
import com.stash.addons.contract.Resource
import com.stash.core.addons.AddonRegistry
import com.stash.core.addons.AddonResult
import com.stash.core.addons.HttpAddonClient
import com.stash.core.addons.InstalledAddon
import com.stash.core.addons.NamedRungAddons
import com.stash.core.data.db.dao.AddonRefDao
import com.stash.core.data.discography.TidalAlbumException
import com.stash.core.data.discography.TidalAlbumException.Reason
import com.stash.core.data.discography.TidalAlbumFetcher
import com.stash.data.ytmusic.model.AlbumDetail
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.cancellation.CancellationException

/**
 * Tidal albums for the album page, from the first-party Tidal add-on's `album` and `track` routes ([HttpAddonClient],
 * which signs and paces the call as it does every other: no token is held here). Never streams, and never searches:
 * each song of the page is also written to the add-on's ref cache under its own `td:` id, so playing it asks `/stream`
 * for exactly that song ([TidalAlbumMapper.refFor]).
 */
@Singleton
class TidalAlbumFetcherImpl @Inject constructor(
    private val registry: AddonRegistry,
    private val client: HttpAddonClient,
    private val wires: TidalWires,
    private val refs: AddonRefDao,
) : TidalAlbumFetcher {

    override suspend fun getAlbum(albumId: String): AlbumDetail {
        val addon = addon(Resource.ALBUM)
        val album = when (val r = client.album(addon, "td:$albumId")) {
            is AddonResult.Ok -> r.value
            is AddonResult.Failed -> throw failed("album", r)
        }
        val detail = TidalAlbumMapper.toDetail(album)
        seedRefs(detail)
        return detail
    }

    override suspend fun albumIdOfTrack(trackId: String): String {
        val addon = addon(Resource.TRACK)
        val item = when (val r = client.track(addon, "td:$trackId")) {
            is AddonResult.Ok -> r.value
            // An add-on kept from before it listed `track`: later, once its manifest is read again.
            is AddonResult.Failed -> throw failed(
                "track",
                r,
                over = if (r.failure == com.stash.core.addons.AddonFailure.NotOffered) Reason.FAILED else null,
            )
        } ?: throw TidalAlbumException(Reason.NOT_FOUND)
        return item.albumId?.let(TidalAlbumMapper::bare)?.takeIf { ID.matches(it) }
            ?: throw TidalAlbumException(Reason.NOT_FOUND)
    }

    /** The Tidal add-on that lists [resource]; throws why there is none (switched off, or not on this install). */
    private suspend fun addon(resource: Resource): InstalledAddon {
        if (wires.switchedOff()) throw TidalAlbumException(Reason.SWITCHED_OFF)
        return registry.firstParty(NamedRungAddons.TIDAL)?.takeIf { it.offers(resource) }
            ?: throw TidalAlbumException(Reason.NO_ADDON)
    }

    private fun failed(what: String, r: AddonResult.Failed, over: Reason? = null): TidalAlbumException {
        val reason = over ?: TidalAlbumMapper.reasonOf(r.failure)
        // The kind of failure only: the add-on's address and token never reach a log.
        Log.w(TAG, "tidal $what failed: ${r.failure.javaClass.simpleName} -> $reason")
        return TidalAlbumException(reason)
    }

    /** Best effort: a row that cannot be written only costs the first play a search. */
    private suspend fun seedRefs(detail: AlbumDetail) {
        val now = System.currentTimeMillis()
        try {
            for (t in detail.tracks) {
                val row = TidalAlbumMapper.refFor(t, detail.title, now) ?: continue
                // Keep what is known of the same song under the same id (its misses stand, they say what Tidal has).
                if (refs.get(row.addonId, row.songKey)?.remoteId == row.remoteId) continue
                refs.upsert(row)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "seeding the album's songs failed: ${e.javaClass.simpleName}")
        }
    }

    private companion object {
        const val TAG = "TidalAlbumFetcher"
        val ID = Regex("[0-9]{1,10}")
    }
}
