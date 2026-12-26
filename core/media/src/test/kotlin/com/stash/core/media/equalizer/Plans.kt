package com.stash.core.media.equalizer

/**
 * A chain's equalizer supplier for tests that set [EqState]s: each new state worked out once, as [EqController.plan]
 * does off the playback thread (here, on the test's thread, before the chain reads it).
 */
internal fun plansOf(state: () -> EqState): () -> EqPlan {
    var last: EqState? = null
    var plan = EqPlan.OFF
    return {
        val s = state()
        if (s !== last) {
            last = s
            plan = EqPlan.of(s)
        }
        plan
    }
}
