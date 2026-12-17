package com.stash.core.media.equalizer

import com.google.common.truth.Truth.assertThat
import org.junit.Test

/** The built-in looks (the shared spec §2): their ids, names and bands are the same in every app. */
class EqLooksTest {

  @Test fun `six looks, in order, with the spec's ids and names`() {
    assertThat(EqLooks.builtIn.map { it.id }).containsExactly("flat", "bass", "warm", "bright", "vocal", "quiet").inOrder()
    assertThat(EqLooks.builtIn.map { it.name })
      .containsExactly("Flat", "Bass", "Warm", "Bright", "Vocal", "Quiet listening").inOrder()
  }

  @Test fun `their bands are the spec's`() {
    fun bands(id: String) = EqLooks.builtIn(id)!!.bands
    assertThat(bands("flat")).containsExactlyElementsIn(List(10) { 0.0 })
    assertThat(bands("bass")).containsExactly(4.5, 4.5, 3.5, 1.5, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0).inOrder()
    assertThat(bands("warm")).containsExactly(2.0, 2.0, 2.0, 1.5, 0.5, 0.0, -0.5, -1.0, -1.5, -2.0).inOrder()
    assertThat(bands("bright")).containsExactly(-0.5, -0.5, 0.0, 0.0, 0.0, 0.0, 1.0, 2.0, 3.0, 3.5).inOrder()
    assertThat(bands("vocal")).containsExactly(-2.0, -2.0, -1.5, -0.5, 1.0, 2.5, 3.0, 2.0, 0.5, 0.0).inOrder()
    assertThat(bands("quiet")).containsExactly(4.0, 3.5, 2.0, 0.5, 0.0, 0.0, 0.0, 1.0, 2.0, 2.5).inOrder()
  }

  @Test fun `every look is within the sliders' range and on their grid`() {
    for (look in EqLooks.builtIn) {
      assertThat(look.bands).hasSize(10)
      assertThat(EqState.bandsWithin(look.bands)).containsExactlyElementsIn(look.bands).inOrder()
    }
  }

  @Test fun `a look is found by id, built in or saved, and bands match a built-in exactly or not at all`() {
    val saved = listOf(Look("u_1", "Car", List(10) { 1.0 }))
    assertThat(EqLooks.find("warm", saved)?.name).isEqualTo("Warm")
    assertThat(EqLooks.find("u_1", saved)?.name).isEqualTo("Car")
    assertThat(EqLooks.find("u_2", saved)).isNull()
    assertThat(EqLooks.matching(EqLooks.builtIn("vocal")!!.bands)).isEqualTo("vocal")
    assertThat(EqLooks.matching(List(10) { -0.0 })).isEqualTo("flat")
    assertThat(EqLooks.matching(List(10) { 0.5 })).isNull()
    assertThat(EqLooks.isSaved("u_1")).isTrue()
    assertThat(EqLooks.isSaved("flat")).isFalse()
    assertThat(EqLooks.isSaved(null)).isFalse()
  }
}
