package com.stash.core.media.streaming

import android.net.Uri
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import com.google.common.truth.Truth.assertThat
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** The scheme picks the source, afresh at every open, and close reaches only the one that was opened. */
@RunWith(RobolectricTestRunner::class)
class SchemeRoutingDataSourceTest {
    private class Recording(val name: String) : DataSource {
        val log = mutableListOf<String>()
        override fun addTransferListener(transferListener: TransferListener) { log += "listener" }
        override fun open(dataSpec: DataSpec): Long { log += "open"; return 7 }
        override fun read(buffer: ByteArray, offset: Int, length: Int): Int { log += "read"; return 1 }
        override fun getUri(): Uri? = Uri.parse("x://$name")
        override fun close() { log += "close" }
    }

    @Test fun `a Mornye address goes to its source, anything else to the default, and each open picks again`() {
        val default = Recording("default")
        val mornye = Recording("mornye")
        val source = SchemeRoutingDataSource(default, mapOf("stash-mornye" to mornye))
        source.open(DataSpec(Uri.parse("stash-mornye://play/h")))
        source.read(ByteArray(1), 0, 1)
        source.close()
        source.open(DataSpec(Uri.parse("https://x.test/a")))
        source.close()
        assertThat(mornye.log).containsExactly("open", "read", "close").inOrder()
        assertThat(default.log).containsExactly("open", "close").inOrder()
    }

    @Test fun `reading before an open is an error, and a close with nothing open touches nothing`() {
        val default = Recording("default")
        val source = SchemeRoutingDataSource(default, emptyMap())
        source.close()
        assertThat(default.log).isEmpty()
        org.junit.Assert.assertThrows(java.io.IOException::class.java) { source.read(ByteArray(1), 0, 1) }
    }

    @Test fun `a transfer listener reaches every source`() {
        val default = Recording("default")
        val mornye = Recording("mornye")
        SchemeRoutingDataSource(default, mapOf("stash-mornye" to mornye)).addTransferListener(object : TransferListener {
            override fun onTransferInitializing(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean) {}
            override fun onTransferStart(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean) {}
            override fun onBytesTransferred(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean, bytesTransferred: Int) {}
            override fun onTransferEnd(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean) {}
        })
        assertThat(default.log).containsExactly("listener")
        assertThat(mornye.log).containsExactly("listener")
    }
}
