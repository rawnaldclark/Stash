package com.stash.data.download.prefs

import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import com.stash.core.model.QualityTier
import com.stash.data.download.jiosaavn.toJioSaavnKbps
import org.junit.Test

/** Settings, YouTube quality: which file each step really fetches. No two steps may fetch the same one. */
class QualityTierFilesTest {

    /** YouTube's audio files of an ordinary song: format id to its real rate in kbps. */
    private val song = mapOf("139" to 48, "140" to 128, "249" to 50, "250" to 70, "251" to 160)

    /** The same song for an account that is offered the 256 kbps AAC too. */
    private val premium = song + ("141" to 256)

    private val opus = setOf("249", "250", "251")

    /** What yt-dlp takes for "-f a/b/c": the first one the video has; "bestaudio" is the highest rate. */
    private fun List<String>.pick(files: Map<String, Int>): String = this[indexOf("-f") + 1].split("/")
        .firstNotNullOf { wanted ->
            when {
                wanted in files -> wanted
                wanted == "bestaudio[acodec=opus]" -> files.filterKeys { it in opus }.maxByOrNull { it.value }?.key
                wanted.startsWith("bestaudio") -> files.maxBy { it.value }.key
                else -> null
            }
        }

    @Test fun `with downloads on Opus each step is a file of its own`() {
        assertThat(QualityTier.entries.associateWith { it.toOpusYtDlpArgs().pick(song) }).containsExactly(
            QualityTier.MAX, "251",
            QualityTier.NORMAL, "250",
            QualityTier.LOW, "249",
        )
        // Opus stays Opus where the 256 kbps AAC is on offer.
        assertThat(QualityTier.MAX.toOpusYtDlpArgs().pick(premium)).isEqualTo("251")
    }

    @Test fun `as the last way for lossless and AAC downloads each step is a file of its own too`() {
        assertThat(QualityTier.entries.associateWith { it.toYtDlpArgs().pick(song) }).containsExactly(
            QualityTier.MAX, "251",
            QualityTier.NORMAL, "250",
            QualityTier.LOW, "249",
        )
        assertThat(QualityTier.MAX.toYtDlpArgs().pick(premium)).isEqualTo("141")
    }

    @Test fun `each step has a JioSaavn file of its own`() {
        assertThat(QualityTier.entries.map { it.toJioSaavnKbps() }).containsNoDuplicates()
    }

    @Test fun `the rate a step names is the rate of the file it fetches`() {
        QualityTier.entries.forEach {
            assertWithMessage(it.name).that(song[it.toOpusYtDlpArgs().pick(song)]).isEqualTo(it.bitrateKbps)
            assertWithMessage(it.name).that(song[it.toYtDlpArgs().pick(song)]).isEqualTo(it.bitrateKbps)
        }
    }

    @Test fun `a video without the picked file still downloads`() {
        val onlyAac = mapOf("140" to 128)
        QualityTier.entries.forEach {
            assertWithMessage(it.name).that(it.toOpusYtDlpArgs().pick(onlyAac)).isEqualTo("140")
            assertWithMessage(it.name).that(it.toYtDlpArgs().pick(onlyAac)).isEqualTo("140")
        }
    }
}
