package com.stash.core.data.tipjar

import com.google.common.truth.Truth.assertThat
import org.junit.Test

class TipJarAnnouncementsTest {
    private fun parse(raw: String) = TipJarRepository.JSON.decodeFromString<TipJarPayload>(raw).toState()

    @Test
    fun `an old payload without the fields leaves announcements null`() {
        val s = parse("""{"supporters":[{"name":"Ann","amountUsd":5,"message":"hi"}]}""")
        assertThat(s.announcements).isNull()
        assertThat(s.every).isNull()
        assertThat(s.supporters).hasSize(1)
    }

    @Test
    fun `announcements and every are read, with unknown fields ignored`() {
        val s = parse(
            """{"supporters":[],"every":4,"future":1,"announcements":[
              {"id":"a","text":" One ","from":"2026-12-01","until":"2026-12-31","apps":["android"],"extra":true},
              {"id":"b","text":"Two"}]}""",
        )
        assertThat(s.every).isEqualTo(4)
        assertThat(s.announcements!!.map { it.text }).containsExactly("One", "Two").inOrder()
        assertThat(s.announcements!![0].from).isEqualTo("2026-12-01")
        assertThat(s.announcements!![0].apps).containsExactly("android")
    }

    @Test
    fun `an empty list stays empty, which is not the same as absent`() {
        assertThat(parse("""{"supporters":[],"announcements":[]}""").announcements).isEmpty()
    }

    @Test
    fun `one odd entry does not fail the payload and blank or repeated ones are dropped`() {
        val s = parse(
            """{"supporters":[{"name":"Ann","amountUsd":5}],"announcements":[
              {"id":"a"},{"id":"b","text":"  "},{"id":"c","text":"Keep"},{"id":"c","text":"Again"}]}""",
        )
        assertThat(s.supporters).hasSize(1)
        assertThat(s.announcements!!.map { it.text }).containsExactly("Keep")
    }

    @Test
    fun `an overlong text is cut and a silly cadence ignored`() {
        val long = "x".repeat(400)
        val s = parse("""{"supporters":[],"every":0,"announcements":[{"id":"a","text":"$long"}]}""")
        assertThat(s.announcements!![0].text).hasLength(MAX_ANNOUNCEMENT_CHARS)
        assertThat(s.every).isNull()
        assertThat(parse("""{"supporters":[],"every":999}""").every).isNull()
    }
}
