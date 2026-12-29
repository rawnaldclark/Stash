package com.stash.core.media.streaming

import android.net.Uri
import androidx.media3.common.util.UnstableApi
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorInput
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.ExtractorsFactory
import androidx.media3.extractor.PositionHolder
import androidx.media3.extractor.SeekMap
import androidx.media3.extractor.SeekPoint
import androidx.media3.extractor.TrackOutput
import androidx.media3.extractor.mp4.FragmentedMp4Extractor

/**
 * Media3's own extractors, with one thing added: a Mornye extension's song that is an MP4 in pieces without an index can be
 * sought in ([FragmentIndex]), and so can a FLAC of its that does not say how long it is ([FlacLength]). Every other stream
 * gets exactly what [DefaultExtractorsFactory] makes.
 *
 * Media3 opens a song's data source and then, on the same thread, asks for its extractors: [MornyeDataSource.takeOpened] says
 * whether what it just opened there is a Mornye song, whatever placeholder the song was queued as.
 */
@UnstableApi
internal class MornyeExtractors(
    private val base: ExtractorsFactory = DefaultExtractorsFactory(),
    private val opened: () -> MornyeDataSource? = MornyeDataSource::takeOpened,
) : ExtractorsFactory {
    override fun createExtractors(): Array<Extractor> = base.createExtractors()

    override fun createExtractors(uri: Uri, responseHeaders: Map<String, List<String>>): Array<Extractor> {
        val extractors = base.createExtractors(uri, responseHeaders)
        val index = opened()?.makeSeekable() ?: return extractors
        return Array(extractors.size) { i ->
            val e = extractors[i]
            if (e.underlyingImplementation is FragmentedMp4Extractor) IndexedExtractor(e, index) else e
        }
    }

    /** [real], whose song can be sought in by [index] where it says itself that it cannot. */
    private class IndexedExtractor(private val real: Extractor, private val index: FragmentIndex) : Extractor {
        override fun init(output: ExtractorOutput) = real.init(
            object : ExtractorOutput {
                override fun track(id: Int, type: Int): TrackOutput = output.track(id, type)

                override fun endTracks() = output.endTracks()

                override fun seekMap(seekMap: SeekMap) =
                    output.seekMap(if (seekMap.isSeekable) seekMap else IndexSeekMap(seekMap.durationUs, index))
            },
        )

        override fun sniff(input: ExtractorInput): Boolean = real.sniff(input)

        override fun read(input: ExtractorInput, seekPosition: PositionHolder): Int = real.read(input, seekPosition)

        override fun seek(position: Long, timeUs: Long) = real.seek(position, timeUs)

        override fun release() = real.release()

        override fun getUnderlyingImplementation(): Extractor = real.underlyingImplementation
    }

    private class IndexSeekMap(private val durationUs: Long, private val index: FragmentIndex) : SeekMap {
        override fun isSeekable(): Boolean = true

        override fun getDurationUs(): Long = durationUs

        override fun getSeekPoints(timeUs: Long): SeekMap.SeekPoints {
            val piece = index.at(timeUs)
            val here = SeekPoint(index.timeUsOf(piece), index.positionOf(piece))
            if (here.timeUs >= timeUs || piece == index.size - 1) return SeekMap.SeekPoints(here)
            return SeekMap.SeekPoints(here, SeekPoint(index.timeUsOf(piece + 1), index.positionOf(piece + 1)))
        }
    }
}
