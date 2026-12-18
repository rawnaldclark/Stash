package com.stash.core.media.equalizer

import com.google.common.truth.Truth.assertThat
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Test

class EqStateTest {
  private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

  @Test fun `the default is off, flat, Flat, nothing saved`() {
    val s = EqState()
    assertThat(s.v).isEqualTo(2)
    assertThat(s.on).isFalse()
    assertThat(s.bands).containsExactlyElementsIn(List(10) { 0.0 })
    assertThat(s.bass).isEqualTo(0.0)
    assertThat(s.treble).isEqualTo(0.0)
    assertThat(s.look).isEqualTo("flat")
    assertThat(s.looks).isEmpty()
  }

  @Test fun `the record is the shared one - v, on, bands, bass, treble, look, looks`() {
    val s = EqState(on = true, bands = EqLooks.builtIn("warm")!!.bands, bass = 1.5, treble = -2.0, look = "warm",
      looks = listOf(Look("u_1", "Car", List(10) { 1.0 })))
    val encoded = json.encodeToString(EqState.serializer(), s)
    assertThat(json.parseToJsonElement(encoded).jsonObject.keys)
      .containsExactly("v", "on", "bands", "bass", "treble", "look", "looks")
    assertThat(json.decodeFromString(EqState.serializer(), encoded)).isEqualTo(s)
  }

  @Test fun `a custom look is null in the record`() {
    val encoded = json.encodeToString(EqState.serializer(), EqState(look = null))
    assertThat(encoded).contains("\"look\":null")
    assertThat(json.decodeFromString(EqState.serializer(), encoded).look).isNull()
  }

  @Test fun `whatever was read comes back within the rules`() {
    val s = EqState(
      bands = listOf(13.0, -20.0, 0.3, 0.2, Double.NaN, 1.0),
      bass = 9.0,
      treble = -6.4,
      look = "gone",
      looks = List(14) { Look("u_$it", "x".repeat(30), listOf(30.0)) } + Look("u_0", "dup", EqState.FLAT),
    ).sanitized()
    assertThat(s.bands).containsExactly(12.0, -12.0, 0.5, 0.0, 0.0, 1.0, 0.0, 0.0, 0.0, 0.0).inOrder()
    assertThat(s.bass).isEqualTo(6.0)
    assertThat(s.treble).isEqualTo(-6.0)
    assertThat(s.look).isNull()
    assertThat(s.looks).hasSize(EqLooks.MAX_SAVED)
    assertThat(s.looks.first().name).hasLength(EqLooks.NAME_MAX)
    assertThat(s.looks.first().bands.first()).isEqualTo(12.0)
    assertThat(s.looks.first().bands).hasSize(10)
  }

  @Test fun `a saved look that exists stays chosen`() {
    val s = EqState(look = "u_1", looks = listOf(Look("u_1", "Car", EqState.FLAT))).sanitized()
    assertThat(s.look).isEqualTo("u_1")
  }

  @Test fun `the v1 record still reads - for the migration`() {
    val raw = """{"schemaVersion":1,"enabled":true,"presetId":"rock","gainsDb":[4.0,2.0,-1.0,2.0,3.0],"preampDb":-2.0,"bassBoostDb":5.0,"customPresets":[{"id":"u1","name":"My Mix","gainsDb":[2.0,0.0,0.0,0.0,2.0],"preampDb":0.0}]}"""
    val v1 = json.decodeFromString(EqStateV1.serializer(), raw)
    assertThat(v1.enabled).isTrue()
    assertThat(v1.gainsDb.toList()).containsExactly(4f, 2f, -1f, 2f, 3f).inOrder()
    assertThat(v1.customPresets.single().name).isEqualTo("My Mix")
  }
}
