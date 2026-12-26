package com.stash.core.media.equalizer.dsp

import com.stash.core.media.equalizer.EqMath
import com.stash.core.media.equalizer.EqPlan
import kotlin.math.pow

/**
 * The equalizer as it plays: the pre-gain (0 dB, or while comparing the compare level), then the ten bands, the bass
 * shelf and the treble shelf, in double precision.
 *
 * **Finished numbers only.** It is handed an [EqPlan], the settings already worked out off the playback thread (the
 * bands' gains solved, the compare level found): taking a change here is reading thirteen numbers, and the glide
 * below. Nothing on this thread solves or allocates.
 *
 * **A change glides, in eq.rs's order** (`transition`/`steps`), so no moment of it is louder than the louder of its
 * two ends:
 *  1. a pre-gain that falls goes first ([Phase.PRE_DOWN]), to the lower of the two;
 *  2. then the filters whose gain falls ([Phase.FALL]);
 *  3. then those whose gain rises ([Phase.RISE]);
 *  4. then a pre-gain that rises ([Phase.PRE_UP]).
 * A peak's dB and a gentle shelf's (Bass and Treble are Q 0.71) only grow with its gain at every frequency, and the dBs add,
 * so while the filters move the curve stays under the higher of where it was and where it goes. The pre-gain moves
 * only for "Hold to compare" (to the compare level, usually above 0, and back): the filters go flat before it rises,
 * and it is down before they rise again. What goes over full scale is the limiter's, behind ([shaping] says when).
 *
 * **A move in flight is finished first.** Settings that arrive while one plays wait for it to end, and the next move
 * goes from there to the latest of them: every move starts from a pre-gain that covers the curve playing, so the rule
 * holds across any run of changes. (Starting the order again at each new value starves it: under a dragged slider,
 * each 10 ms event would begin a new "pre-gain down first", and the band would not move until the finger stopped.
 * Finished first, the band follows a drag within half a dB.)
 *
 * Each phase takes [GLIDE_MS] for a move of [FULL_GLIDE_DB] or more, less for a smaller one, never under
 * [MIN_GLIDE_MS]. The gains move in dB, eased in and out (smoothstep: no kink where a move starts or ends, which a
 * straight line leaves; eq-calc measured a 6 dB pre-gain move under a tone at 8 times less high-frequency residue); the
 * filters are worked out again every [BLOCK] frames (one pow, sine and cosine per moving filter: nothing per sample)
 * and their coefficients move in a straight line from one block's to the next, frame by frame, so there is no step
 * anywhere for a zipper or a click. The pre-gain moves the same way.
 * A stream's start and a seek ([snap]) take the settings at once: a glide there would only be a fade-in.
 *
 * Flat and settled (every gain 0 dB, pre-gain 0 dB) it leaves the path after [TAIL_MS] more, the filters' last ring
 * played out: from then on it touches nothing.
 */
internal class EqStage {
    private enum class Phase { IDLE, PRE_DOWN, FALL, RISE, PRE_UP }

    private var rate = 0
    private var channels = 0
    private var blockFrames = BLOCK
    private var glideFrames = 1
    private var minGlideFrames = 1
    private var tailFrames = 1

    /** Whether each filter is played at this rate (below [EqMath.NYQUIST_SHARE] of it). */
    private val held = BooleanArray(EqMath.FILTERS)

    /** The latest settings asked for: where the next move goes once the one in flight has ended. */
    private val wanted = DoubleArray(EqMath.FILTERS)
    private var wantedGain = 0.0
    private var pending = false

    /** Where the move in flight goes. */
    private val target = DoubleArray(EqMath.FILTERS)
    private var targetGain = 0.0
    private val now = DoubleArray(EqMath.FILTERS)
    private var gain = 0.0

    private var phase = Phase.IDLE
    private val from = DoubleArray(EqMath.FILTERS)
    private var fromGain = 0.0
    private var low = 0.0
    private var phaseAt = 0
    private var phaseFrames = 1

    /** Where the current block's glide ends; [blockLeft] frames of it still to play. */
    private var blockLeft = 0
    private var gainLinear = 1.0
    private var gainStep = 0.0

    /** Frames still to play with the filters at 0 dB before they leave the path; 0 once out. */
    private var tailLeft = 0
    private var filtersIn = false

    private var bank = Biquads(EqMath.FILTERS, 1)
    private val scratch = DoubleArray(5)

    /** The plan last asked for: a new one arrives with every slider event, its numbers often the same. */
    private var asked: EqPlan? = null

    /** The pre-gain playing now, in dB (tests). */
    internal val gainDb: Double get() = gain

    /** True while it changes the signal at all. */
    val inPath: Boolean get() = filtersIn || gain != 0.0 || phase != Phase.IDLE || blockLeft > 0 || pending

    /**
     * True while something here can make a peak grow, now or where it is going: a filter away from 0 dB, or a pre-gain
     * above 0 (the compare level of a curve that boosts).
     */
    val shaping: Boolean
        get() = gain > 0.0 || targetGain > 0.0 || wantedGain > 0.0 ||
            now.any { it != 0.0 } || target.any { it != 0.0 } || wanted.any { it != 0.0 }

    fun configure(sampleRate: Int, channels: Int) {
        rate = sampleRate
        this.channels = channels
        glideFrames = (sampleRate * GLIDE_MS / 1000).coerceAtLeast(1)
        minGlideFrames = (sampleRate * MIN_GLIDE_MS / 1000).coerceIn(1, glideFrames)
        tailFrames = (sampleRate * TAIL_MS / 1000).coerceAtLeast(1)
        for (i in 0 until EqMath.FILTERS) held[i] = EqMath.holds(sampleRate.toDouble(), EqMath.filterHz(i))
        bank = Biquads(EqMath.FILTERS, channels)
        asked = null // the filters are held or left out at this rate: read the plan again
    }

    /**
     * Takes [plan] as what to play; a change starts a move there (in eq.rs's order), or, while one is in flight, is
     * where the next one goes. Reads numbers, compares them, copies them: no search, no allocation.
     */
    fun setTarget(plan: EqPlan) {
        if (plan === asked) return
        asked = plan
        val gain = plan.preGainDb
        var same = gain == wantedGain
        for (i in 0 until EqMath.FILTERS) if (plan.filterDb(i) != wanted[i]) same = false
        if (same) return
        for (i in 0 until EqMath.FILTERS) wanted[i] = plan.filterDb(i)
        wantedGain = gain
        pending = true
        if (phase == Phase.IDLE) startMove()
    }

    /** The next move: from where everything is to the latest settings asked for. */
    private fun startMove() {
        wanted.copyInto(target)
        targetGain = wantedGain
        pending = false
        plan()
    }

    /** Everything at the latest settings at once, the filters emptied: a stream's start, a seek. */
    fun snap() {
        wanted.copyInto(target)
        targetGain = wantedGain
        pending = false
        target.copyInto(now)
        gain = targetGain
        phase = Phase.IDLE
        blockLeft = 0
        gainLinear = linear(gain)
        gainStep = 0.0
        bank.reset()
        val shaped = now.any { it != 0.0 }
        filtersIn = shaped
        tailLeft = 0
        for (i in 0 until EqMath.FILTERS) setFilter(i, now[i])
        bank.settle()
    }

    /** Plays the [frames] frames from frame [from] on, in place. */
    fun process(samples: FloatArray, from: Int, frames: Int) {
        if (!inPath) return
        var at = from
        val end = from + frames
        while (at < end) {
            if (blockLeft == 0) startBlock()
            val n = minOf(blockLeft, end - at)
            if (filtersIn) bank.process(samples, at, n)
            applyGain(samples, at, n)
            blockLeft -= n
            if (blockLeft == 0) endBlock()
            at += n
        }
    }

    /** From where everything is to [target], in order (see the class comment). */
    private fun plan() {
        low = minOf(gain, targetGain)
        startPhase(
            when {
                low < gain -> Phase.PRE_DOWN
                anyFalls() -> Phase.FALL
                anyRises() -> Phase.RISE
                targetGain > gain -> Phase.PRE_UP
                else -> Phase.IDLE
            },
        )
    }

    // Plain loops here and below: a range's any/maxOf would allocate on the playback thread.
    private fun anyFalls(): Boolean {
        for (i in 0 until EqMath.FILTERS) if (target[i] < now[i]) return true
        return false
    }

    private fun anyRises(): Boolean {
        for (i in 0 until EqMath.FILTERS) if (target[i] > now[i]) return true
        return false
    }

    /** The most any filter moves from [from] to [target], down ([down]) or up, in dB. */
    private fun largestMove(down: Boolean): Double {
        var most = 0.0
        for (i in 0 until EqMath.FILTERS) most = maxOf(most, if (down) from[i] - target[i] else target[i] - from[i])
        return most
    }

    private fun startPhase(next: Phase) {
        phase = next
        phaseAt = 0
        now.copyInto(from)
        fromGain = gain
        if (next == Phase.FALL || next == Phase.RISE) {
            filtersIn = true
            tailLeft = 0
        }
        // How far this phase moves anything, in dB: the bigger the move, the longer it takes, up to GLIDE_MS.
        val span = when (next) {
            Phase.PRE_DOWN -> gain - low
            Phase.PRE_UP -> targetGain - gain
            Phase.FALL -> largestMove(down = true)
            Phase.RISE -> largestMove(down = false)
            Phase.IDLE -> 0.0
        }
        phaseFrames = (glideFrames * (span / FULL_GLIDE_DB)).toInt().coerceIn(minGlideFrames, glideFrames)
    }

    /** The next block: where the glide is at its end, the filters set to glide there, the pre-gain to ramp there. */
    private fun startBlock() {
        val n = blockFrames
        val startGain = gainLinear
        // A move has ended: the next goes to the latest settings asked for meanwhile.
        if (phase == Phase.IDLE && pending) startMove()
        if (phase != Phase.IDLE) {
            phaseAt = minOf(phaseAt + n, phaseFrames)
            // Eased (smoothstep): the move starts and ends at rest, so neither end is a kink a high frequency hears.
            val t = ease(phaseAt.toDouble() / phaseFrames)
            when (phase) {
                Phase.PRE_DOWN -> gain = lerp(fromGain, low, t)
                Phase.PRE_UP -> gain = lerp(fromGain, targetGain, t)
                Phase.FALL, Phase.RISE -> {
                    val falling = phase == Phase.FALL
                    for (i in 0 until EqMath.FILTERS) {
                        val moves = if (falling) target[i] < from[i] else target[i] > from[i]
                        if (!moves) continue
                        now[i] = if (phaseAt == phaseFrames) target[i] else lerp(from[i], target[i], t)
                        setFilter(i, now[i], glide = true)
                    }
                }
                Phase.IDLE -> Unit
            }
            if (phaseAt == phaseFrames) {
                // Exactly on the phase's end values, then the next phase from there.
                when (phase) {
                    Phase.PRE_DOWN -> gain = low
                    Phase.PRE_UP -> gain = targetGain
                    else -> Unit
                }
                startPhase(
                    when (phase) {
                        Phase.PRE_DOWN -> if (anyFalls()) Phase.FALL else if (anyRises()) Phase.RISE else if (targetGain > gain) Phase.PRE_UP else Phase.IDLE
                        Phase.FALL -> if (anyRises()) Phase.RISE else if (targetGain > gain) Phase.PRE_UP else Phase.IDLE
                        Phase.RISE -> if (targetGain > gain) Phase.PRE_UP else Phase.IDLE
                        else -> Phase.IDLE
                    },
                )
            }
        } else if (filtersIn && tailLeft == 0 && now.all { it == 0.0 }) {
            tailLeft = tailFrames
        }
        val endGain = linear(gain)
        gainStep = (endGain - startGain) / n
        gainLinear = startGain
        blockLeft = n
    }

    private fun endBlock() {
        gainLinear = linear(gain)
        gainStep = 0.0
        bank.settle()
        if (tailLeft > 0 && phase == Phase.IDLE) {
            tailLeft = (tailLeft - blockFrames).coerceAtLeast(0)
            if (tailLeft == 0 && now.all { it == 0.0 }) {
                // The filters have rung out at 0 dB: out of the path, empty for next time.
                filtersIn = false
                bank.reset()
            }
        }
    }

    private fun applyGain(samples: FloatArray, from: Int, frames: Int) {
        var i = from * channels
        if (gainStep == 0.0) {
            if (gainLinear == 1.0) return
            val g = gainLinear.toFloat()
            val n = i + frames * channels
            while (i < n) { samples[i] *= g; i++ }
            return
        }
        var g = gainLinear
        for (f in 0 until frames) {
            val gf = g.toFloat()
            for (c in 0 until channels) { samples[i] *= gf; i++ }
            g += gainStep
        }
        gainLinear = g
    }

    private fun setFilter(i: Int, db: Double, glide: Boolean = false) {
        if (!held[i]) {
            bank.identity(i)
            return
        }
        EqMath.coefficients(EqMath.filterKind(i), EqMath.filterHz(i), EqMath.filterQ(i), db, rate.toDouble(), scratch)
        if (glide) bank.glideTo(i, scratch, blockFrames) else bank.set(i, scratch)
    }

    companion object {
        /** The filters are worked out again every this many frames while a gain glides. */
        const val BLOCK = 32

        /** How long a phase of a change takes when it moves something [FULL_GLIDE_DB] or more. */
        const val GLIDE_MS = 30

        /** A move this big, in dB, takes all of [GLIDE_MS]; a smaller one proportionally less. */
        const val FULL_GLIDE_DB = 6.0

        /**
         * The shortest a phase takes. Long enough to stay smooth, short enough that a dragged slider (an event about
         * every 10 to 16 ms) is followed: eq-calc's model of a drag 0 to +12 dB in 0.24 dB steps puts the band within
         * 0.5 dB of the finger and there 20 ms after it stops.
         */
        const val MIN_GLIDE_MS = 10

        /** How long the filters stay in at 0 dB, ringing out, before they leave the path. */
        const val TAIL_MS = 100

        private fun lerp(a: Double, b: Double, t: Double) = a + (b - a) * t

        /** 0 to 1 with no speed at either end: 3t² − 2t³. */
        private fun ease(t: Double) = t * t * (3.0 - 2.0 * t)

        private fun linear(db: Double): Double = if (db == 0.0) 1.0 else 10.0.pow(db / 20.0)
    }
}

/**
 * [bands] cascaded biquads per channel, Direct Form II Transposed, in double precision; coefficients shared across
 * channels, state per channel. A coefficient set can be glided to over the next frames ([glideTo]): each frame then
 * takes a straight-line step toward it, so a filter that moves never steps (and stays stable: the stable a1/a2
 * region is convex). A sample that is not a number is taken as silence, so it cannot poison the filters' state.
 */
internal class Biquads(private val bands: Int, private val channels: Int) {
    // b0, b1, b2, a1, a2 per band (a0 normalized to 1).
    private val coef = DoubleArray(bands * 5).also { c -> for (b in 0 until bands) c[b * 5] = 1.0 }
    private val goal = coef.copyOf()
    private val step = DoubleArray(bands * 5)
    private var gliding = false
    private var glideLeft = 0
    private val state = DoubleArray(channels * bands * 2)

    fun reset() = state.fill(0.0)

    /** Coefficients at once (b0, b1, b2, a1, a2). */
    fun set(band: Int, c: DoubleArray) {
        c.copyInto(coef, band * 5, 0, 5)
        c.copyInto(goal, band * 5, 0, 5)
        for (k in 0 until 5) step[band * 5 + k] = 0.0
    }

    /** Coefficients reached over the next [frames] frames, a straight line from where they are. */
    fun glideTo(band: Int, c: DoubleArray, frames: Int) {
        for (k in 0 until 5) {
            val at = band * 5 + k
            goal[at] = c[k]
            step[at] = (c[k] - coef[at]) / frames
        }
        gliding = true
        glideLeft = frames
    }

    fun identity(band: Int) = set(band, IDENTITY)

    /** Ends a glide exactly on its goal (rounding along the way left out). */
    fun settle() {
        if (!gliding) return
        goal.copyInto(coef)
        step.fill(0.0)
        gliding = false
        glideLeft = 0
    }

    fun process(samples: FloatArray, from: Int, frames: Int) {
        var i = from * channels
        for (f in 0 until frames) {
            for (c in 0 until channels) {
                var x = samples[i].toDouble()
                if (x.isNaN() || x.isInfinite()) x = 0.0
                var s = c * bands * 2
                var k = 0
                for (b in 0 until bands) {
                    val y = coef[k] * x + state[s]
                    state[s] = coef[k + 1] * x - coef[k + 3] * y + state[s + 1]
                    state[s + 1] = coef[k + 2] * x - coef[k + 4] * y
                    x = y
                    s += 2
                    k += 5
                }
                samples[i] = x.toFloat()
                i++
            }
            if (gliding && glideLeft > 0) {
                for (k in coef.indices) coef[k] += step[k]
                glideLeft--
            }
        }
    }

    /** Test view of one band's normalized coefficients: b0, b1, b2, a1, a2. */
    internal fun coefficients(band: Int): DoubleArray = coef.copyOfRange(band * 5, band * 5 + 5)

    private companion object {
        val IDENTITY = doubleArrayOf(1.0, 0.0, 0.0, 0.0, 0.0)
    }
}
