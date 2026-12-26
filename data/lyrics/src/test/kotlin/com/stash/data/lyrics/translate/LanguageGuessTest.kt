package com.stash.data.lyrics.translate

import com.google.common.truth.Truth.assertThat
import org.junit.Test
import java.io.File

/** The guesser with the app's own table, on lines written for these tests. */
class LanguageGuessTest {
    private val guess = LanguageGuess(File("src/main/assets/translate/languages.txt").readText())

    private fun of(vararg lines: String) = guess.guess(lines.toList())

    @Test fun `languages in Latin letters are told apart by their words`() {
        assertThat(of("dale mami muevete pa'ca", "que toa la noche vamo a bailar", "yo quiero perrear contigo bebe")).isEqualTo("es")
        assertThat(of("wesh mon frère on est dans la place", "j'ai la tête ailleurs mais j'laisse des traces")).isEqualTo("fr")
        assertThat(of("digga was los in der stadt heut nacht", "wir fahren im benz ja der motor lacht")).isEqualTo("de")
        assertThat(of("yeah yeah I'm on my grind, ain't no stopping", "pull up in the whip, diamonds dripping")).isEqualTo("en")
        assertThat(of("te quiero mucho mi amor")).isEqualTo("es")
    }

    @Test fun `letters of their own settle a language at once`() {
        assertThat(of("널 사랑해 정말 보고 싶어", "오늘 밤 내게 와줘")).isEqualTo("ko")
        assertThat(of("君のことを忘れないよ", "夜の海を歩いて行く")).isEqualTo("ja")
        assertThat(of("ฉันรักเธอมากกว่าใคร", "คืนนี้เต้นรำกับฉัน")).isEqualTo("th")
        assertThat(of("σ' αγαπώ πιο πολύ απ' όλα", "έλα κοντά μου απόψε")).isEqualTo("el")
    }

    @Test fun `Russian isn't Ukrainian and Arabic isn't Persian`() {
        assertThat(of("Я буду ждать тебя у моря", "Не хочу идти домой этой ночью")).isEqualTo("ru")
        assertThat(of("Я чекатиму тебе біля моря", "Не хочу йти додому цієї ночі")).isEqualTo("uk")
        assertThat(of("سأنتظرك عند البحر", "لا أريد العودة إلى البيت هذه الليلة")).isEqualTo("ar")
        assertThat(of("کنار دریا منتظرت می‌مانم", "امشب نمی‌خواهم به خانه برگردم")).isEqualTo("fa")
    }

    @Test fun `an English chorus doesn't make a Korean song English`() {
        assertThat(of("Baby baby, dance with me tonight", "oh yeah, I want you to stay", "널 사랑해 정말", "보고 싶어 오늘 밤", "come on")).isEqualTo("ko")
        assertThat(guess.couldBe("ko", "Baby, dance with me tonight")).isFalse()
        assertThat(guess.couldBe("ko", "널 사랑해 baby")).isTrue()
        assertThat(guess.couldBe("es", "te quiero")).isTrue()
    }

    @Test fun `it doesn't guess at languages it wasn't taught, or at next to nothing`() {
        // Hindi and Japanese in our letters, Swahili, Welsh.
        assertThat(of("mera dil tumhare liye dhadakta hai", "main tujhse door nahi reh sakta", "aaj ki raat hum saath chalenge", "teri yaad mein so nahi paata")).isNull()
        assertThat(of("kimi no koto wo wasurenai yo", "yoru no umi wo aruite iku", "itsumo soba ni ite kure")).isNull()
        assertThat(of("ninakupenda sana mpenzi wangu", "usiku huu tutacheza pamoja", "moyo wangu unalia kwa ajili yako")).isNull()
        assertThat(of("rwy'n dy garu di fy nghariad", "dere adref gyda mi heno", "mae'r mor yn canu yn y nos")).isNull()
        assertThat(of("oh oh oh")).isNull()
        assertThat(of("♪")).isNull()
        assertThat(of()).isNull()
    }
}
