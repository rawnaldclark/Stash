package com.stash.core.data.weblink.merge

import com.google.common.truth.Truth.assertThat
import com.stash.core.data.weblink.handoff.WireSong
import com.stash.core.model.weblink.Hlc
import org.junit.Test

/** [LikesMerge.diff]: the default is today's rule; [resend] lifts the "account says not liked" guard for named external likes only. */
class LikesMergeResendTest {
    private fun s(t: String) = WireSong(t, "Artist")
    private val me = "d_me000000"
    private val at = Hlc(5_000, 0, me)
    private val old = Hlc(1_000, 0, me)

    @Test fun `an external like the account says not liked is not sent back, as before`() {
        val base = listOf(LikeRec(s("X"), false, old))
        assertThat(LikesMerge.diff(base, listOf(LikedSong(s("X"), external = true)), at)).isEmpty()
    }

    @Test fun `a named external like is sent again over an account unlike`() {
        val base = listOf(LikeRec(s("X"), false, old), LikeRec(s("Y"), false, old))
        val liked = listOf(LikedSong(s("X"), external = true), LikedSong(s("Y"), external = true))
        val ops = LikesMerge.diff(base, liked, at) { it.title == "X" }
        assertThat(ops.map { it.s.title to it.on }).containsExactly("X" to true)
    }

    @Test fun `a Stash like is sent again over an unlike whatever resend says`() {
        val base = listOf(LikeRec(s("X"), false, old))
        assertThat(LikesMerge.diff(base, listOf(LikedSong(s("X"))), at).map { it.on }).containsExactly(true)
    }
}
