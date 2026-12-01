package com.stash.core.media.streaming

import android.net.Uri
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import java.io.IOException

/**
 * Opens an address with the data source its scheme names, else with the default one: a Mornye song (`stash-mornye://`)
 * with [MornyeDataSource], anything else with the add-on media client's HTTP source. One of these is made per media period,
 * as every data source is, and may be opened again at a byte position (a seek): each open picks the source afresh.
 */
@UnstableApi
class SchemeRoutingDataSource(
    private val default: DataSource,
    private val routes: Map<String, DataSource>,
) : DataSource {
    private var active: DataSource? = null

    override fun addTransferListener(transferListener: TransferListener) {
        default.addTransferListener(transferListener)
        routes.values.forEach { it.addTransferListener(transferListener) }
    }

    override fun open(dataSpec: DataSpec): Long {
        val source = routes[dataSpec.uri.scheme?.lowercase()] ?: default
        active = source
        return source.open(dataSpec)
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int =
        active?.read(buffer, offset, length) ?: throw IOException("The source is not open")

    override fun getUri(): Uri? = active?.uri

    override fun getResponseHeaders(): Map<String, List<String>> = active?.responseHeaders ?: emptyMap()

    override fun close() {
        val source = active
        active = null
        source?.close()
    }

    /** [default]'s factory, with [routes] (scheme to factory) taking their schemes. */
    class Factory(
        private val default: DataSource.Factory,
        private val routes: Map<String, DataSource.Factory>,
    ) : DataSource.Factory {
        override fun createDataSource(): DataSource =
            SchemeRoutingDataSource(default.createDataSource(), routes.mapValues { it.value.createDataSource() })
    }
}
