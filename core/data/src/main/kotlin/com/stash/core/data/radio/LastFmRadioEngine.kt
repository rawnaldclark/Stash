package com.stash.core.data.radio

import com.stash.core.model.Track
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Stash Classic: [RadioStationGenerator]'s Last.fm similarity graph (radio v1), wrapped in
 * the [RadioEngine] contract. Kept unchanged when v2 became the Stash engine: v1 is "pretty
 * great in its own right" (owner, 12-04), and anyone who prefers it picks it in Settings.
 *
 * A wrapper rather than making the generator implement the interface itself: the
 * generator's own tests drive it directly (and its session type is `internal`),
 * so leaving it untouched keeps that suite honest about the algorithm while this
 * class carries the adapter concern. `radioGenerator.start` is called once per
 * station; the returned [RadioStation] keeps calling `nextBatch` on the very same
 * session, so the cursor and no-repeat set live exactly where they always did.
 */
@Singleton
class LastFmRadioEngine @Inject constructor(
    private val generator: RadioStationGenerator,
) : RadioEngine {

    override val id: RadioEngineId = RadioEngineId.CLASSIC

    override suspend fun start(seed: RadioSeed): Pair<RadioStation, List<Track>> {
        // v1 knows one seed: a selection or playlist starts from its first.
        val (session, firstBatch) = generator.start(if (seed is RadioSeed.Many) seed.first() else seed)
        val station = object : RadioStation {
            override suspend fun nextBatch(): List<Track> = generator.nextBatch(session)
        }
        return station to firstBatch
    }
}
