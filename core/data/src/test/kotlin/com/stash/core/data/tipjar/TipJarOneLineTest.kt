package com.stash.core.data.tipjar

import com.google.common.truth.Truth.assertThat
import org.junit.Test

/**
 * The Home ticker draws one line of text. A line break anywhere in it pushed every supporter after it onto a
 * second line that is never drawn, so everything the ticker is given is one line.
 */
class TipJarOneLineTest {
    // In these raw strings a backslash escape is JSON's: the parsed text holds the real character.
    private fun parse(raw: String) = TipJarRepository.JSON.decodeFromString<TipJarPayload>(raw).toState()

    private val breaks = listOf("\n", "\r", "\r\n", "\t", "\u000B", "\u000C", "\u0085", "\u2028", "\u2029", "\u0000", "\u001B")

    @Test
    fun `every kind of line break becomes one space`() {
        for (b in breaks) {
            assertThat(oneLine("Love${b}this app")).isEqualTo("Love this app")
            assertThat(oneLine("Love $b$b  this app")).isEqualTo("Love this app")
        }
    }

    @Test
    fun `the ends are trimmed and a text of breaks alone is empty`() {
        assertThat(oneLine("\n\nThanks!\n")).isEqualTo("Thanks!")
        assertThat(oneLine(" \r\n\t ")).isEmpty()
        assertThat(oneLine("")).isEmpty()
    }

    @Test
    fun `a run of plain spaces is one space too, as a web page would show it`() {
        assertThat(oneLine("so   good")).isEqualTo("so good")
    }

    @Test
    fun `text without breaks is left as it is`() {
        for (text in listOf("Amazing work!", "日本語 ありがとう", "café ☕ 🎧", "a - b · c")) {
            assertThat(oneLine(text)).isEqualTo(text)
        }
    }

    @Test
    fun `a supporter's name and message arrive on one line, and the others are untouched`() {
        val s = parse(
            """{"supporters":[
              {"name":"Ann","amountUsd":5,"message":"first"},
              {"name":"Bo\nb","amountUsd":10,"message":"Great app.\n\nKeep going!\r\nThanks\u2028again"},
              {"name":"Cy","amountUsd":3,"message":"\n"},
              {"name":"Di","amountUsd":1}]}""",
        )
        assertThat(s.supporters.map { it.name }).containsExactly("Ann", "Bo b", "Cy", "Di").inOrder()
        assertThat(s.supporters.map { it.message })
            .containsExactly("first", "Great app. Keep going! Thanks again", "", "").inOrder()
        assertThat(s.supporters.map { it.amountUsd }).containsExactly(5, 10, 3, 1).inOrder()
    }

    @Test
    fun `nothing the ticker is given holds a line break`() {
        val s = parse(
            """{"supporters":[{"name":"A\tB","amountUsd":1,"message":"x\ny\rz"}],
              "announcements":[{"id":"a","text":"One\nline"},{"id":"b","text":"\n\n"}]}""",
        )
        val all = s.supporters.flatMap { listOf(it.name, it.message) } + s.announcements!!.map { it.text }
        for (text in all) assertThat(text.any { it.isISOControl() || it == '\u2028' || it == '\u2029' }).isFalse()
        assertThat(s.announcements!!.map { it.text }).containsExactly("One line")
    }
}
