package com.stash.core.media.equalizer.dsp

import com.stash.core.media.equalizer.EqMath
import com.stash.core.media.equalizer.EqPlan
import com.stash.core.media.equalizer.EqState
import com.stash.core.media.equalizer.LoudnessState
import kotlin.math.PI
import kotlin.math.sin

/**
 * What the playback thread allocates, and how many curves it searches, taking a run of equalizer changes through a
 * [FloatDspChain]. Run in a JVM of its own ([FloatDspChainEqTest] starts one): in the tests' JVM, MockK has rewritten
 * classes other tests matched arguments of (EqState, LoudnessState: `any()`, `match {}`), and every call into a
 * rewritten class allocates there, as it never does on a phone.
 *
 * Prints `ALLOCATED=<bytes> SEARCHES=<count>`: the least of three passes over the changes, after two to warm up.
 */
internal object ChainAllocationCheck {
    private const val RATE = 48_000
    private const val BUFFER = 480

    @JvmStatic
    fun main(args: Array<String>) {
        // HotSpot's count of what this thread has allocated (reflection: the tests compile against android.jar).
        val bean = Class.forName("java.lang.management.ManagementFactory").getMethod("getThreadMXBean").invoke(null)
        val type = Class.forName("com.sun.management.ThreadMXBean")
        if (type.getMethod("isThreadAllocatedMemorySupported").invoke(bean) != true) {
            println("UNSUPPORTED")
            return
        }
        type.getMethod("setThreadAllocatedMemoryEnabled", Boolean::class.javaPrimitiveType).invoke(bean, true)
        val read = type.getMethod("getThreadAllocatedBytes", Long::class.javaPrimitiveType)
        val thread = Thread.currentThread().id
        val allocated = { read.invoke(bean, thread) as Long }

        // A drag up and back down (every glide phase: the pre-gain down and up, bands falling and rising), then the
        // EQ off past the limiter's hold and on again (its delay filling, fading in, fading out). Worked out ahead,
        // as EqController does off the playback thread.
        val drag = List(49) {
            EqState(enabled = true, gainsDb = floatArrayOf(it * 0.25f, -3f, 0f, 2f, 0f), bassBoostDb = (it % 4).toFloat(), preampDb = -(it % 7).toFloat())
        }
        val plans = (drag + drag.reversed() + List(130) { EqState() }).map { EqPlan.of(it) }.toTypedArray()
        var plan = plans[0]
        val off = LoudnessState(enabled = false)
        val chain = FloatDspChain({ plan }, { off }).apply { configure(RATE, 2) }
        val source = FloatArray(BUFFER * 2) { (0.25 * sin(2 * PI * 97.0 * (it / 2) / RATE)).toFloat() }
        val block = FloatArray(BUFFER * 2)
        fun pass() {
            var k = 0
            while (k < plans.size) {
                plan = plans[k]
                source.copyInto(block)
                // As the output stage does: through the chain while it is active, past it (noted) while not.
                if (chain.isActive()) chain.process(block, BUFFER) else chain.bypassed()
                k++
            }
        }
        pass() // every path taken once
        pass()
        val searches = EqMath.searchesOnThisThread
        // What asking costs (the reflective call boxes its argument and its answer), the call warmed up first.
        repeat(50) { allocated() }
        var asking = Long.MAX_VALUE
        repeat(5) {
            val probe = allocated()
            asking = minOf(asking, allocated() - probe)
        }
        // The least of three passes: one that allocated per change would allocate every time. (The JVM itself now and
        // then puts a few hundred bytes on the thread, its compiler swapping code under a running loop.)
        var least = Long.MAX_VALUE
        repeat(3) {
            val before = allocated()
            pass()
            least = minOf(least, allocated() - before - asking)
        }
        println("ALLOCATED=$least SEARCHES=${EqMath.searchesOnThisThread - searches} CHANGES=${plans.size}")
    }
}
