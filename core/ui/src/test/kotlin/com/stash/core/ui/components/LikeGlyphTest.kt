package com.stash.core.ui.components

import com.google.common.truth.Truth.assertThat
import org.junit.Test

class LikeGlyphTest {
    @Test fun `reduced motion snaps, otherwise a toggle animates`() {
        assertThat(likeGlyphShouldAnimate(reducedMotion = true)).isFalse()
        assertThat(likeGlyphShouldAnimate(reducedMotion = false)).isTrue()
    }

    @Test fun `the check is drawn in over the dash and is whole before the dash ends`() {
        val len = 12.2f // the check's real length in the 24 box
        assertThat(checkVisibleFraction(0f, len)).isEqualTo(0f)
        assertThat(checkVisibleFraction(1f, len)).isEqualTo(1f)
        assertThat(checkVisibleFraction(0.5f, len)).isWithin(1e-4f).of(0.5f * 14f / len)
        assertThat(checkVisibleFraction(2f, len)).isEqualTo(1f)
        assertThat(checkVisibleFraction(0.5f, 0f)).isEqualTo(0f)
    }

    @Test fun `the vector forms parse`() {
        assertThat(LikeIcons.Add.name).isEqualTo("LikeAdd")
        assertThat(LikeIcons.Added.name).isEqualTo("LikeAdded")
    }
}
