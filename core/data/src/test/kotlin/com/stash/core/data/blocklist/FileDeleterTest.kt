package com.stash.core.data.blocklist

import com.google.common.truth.Truth.assertThat
import com.stash.core.data.db.entity.TrackEntity
import com.stash.core.data.files.LocalFileOps
import com.stash.core.model.MusicSource
import io.mockk.mockk
import io.mockk.verify
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** A blocked song's file is deleted wherever downloads go: the app's own storage, or a folder the listener picked. */
class FileDeleterTest {

    @get:Rule val tmp = TemporaryFolder()

    @Test fun `a plain file goes, and no path is no trouble`() {
        val file = tmp.newFile("505.flac")
        val deleter = FileDeleter(LocalFileOps(mockk(relaxed = true)))

        deleter.delete(file.path)
        deleter.delete(null)
        deleter.delete("")

        assertThat(file.exists()).isFalse()
    }

    /** `File.delete` did nothing with one: [LocalFileOps] asks the app that holds the folder, as Remove download does. */
    @Test fun `a document in the picked folder is asked to go`() {
        val ops = mockk<LocalFileOps>(relaxed = true)

        FileDeleter(ops).delete(DOCUMENT)

        verify(exactly = 1) { ops.delete(DOCUMENT) }
    }

    @Test fun `only the listener's own file keeps its place`() {
        fun song(source: MusicSource, path: String?) =
            TrackEntity(title = "505", artist = "Arctic Monkeys", source = source, filePath = path).fileToDeleteWithBlock()

        assertThat(song(MusicSource.SPOTIFY, DOCUMENT)).isEqualTo(DOCUMENT)
        assertThat(song(MusicSource.LOCAL, DOCUMENT)).isNull()
        assertThat(song(MusicSource.LOCAL, "/data/user/0/com.stash.app/files/music/505.mp3")).isNotNull()
        assertThat(song(MusicSource.DEVICE, DOCUMENT)).isNull()
        assertThat(song(MusicSource.DEVICE, "/storage/emulated/0/Music/505.mp3")).isNull()
        assertThat(song(MusicSource.YOUTUBE, null)).isNull()
        assertThat(song(MusicSource.YOUTUBE, "")).isNull()
    }

    private companion object {
        const val DOCUMENT = "content://com.android.externalstorage.documents/tree/primary%3AMusic/document/primary%3AMusic%2F505.flac"
    }
}
