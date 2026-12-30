package com.stash.feature.library.record

import androidx.compose.ui.unit.dp
import com.google.common.truth.Truth.assertThat
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** The record gets what the words and buttons leave, on any screen. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class StageTest {

    @Test fun `it takes the room there is, no more than it needs and never less than it can be read in`() {
        val phone = placeFor(412.dp, 740.dp, need = 500.dp)
        assertThat(phone.words).isEqualTo(240.dp)
        assertThat(phone.scale).isLessThan(1f)
        // Over the keyboard the words keep their place under a smaller record.
        val small = placeFor(360.dp, 380.dp, need = 420.dp)
        assertThat(small.words).isEqualTo(176.dp)
        // On a tablet it stops growing.
        val tablet = placeFor(1200.dp, 1600.dp, need = 420.dp)
        assertThat(tablet.words).isEqualTo(400.dp)
        assertThat(tablet.scale).isEqualTo(1f)
        for (place in listOf(phone, small, tablet)) assertThat(place.center).isLessThan(place.words)
    }

    @Test fun `less room makes a smaller record, step by step`() {
        val scales = listOf(440, 460, 480, 500, 520, 540).map { placeFor(412.dp, 740.dp, need = it.dp).scale }
        assertThat(scales).isInStrictOrder(Comparator<Float> { a, b -> b.compareTo(a) })
    }

    @Test fun `who is left out is told in one chip`() {
        val resources = RuntimeEnvironment.getApplication().resources
        assertThat(leaveOutLabel(emptyList(), resources)).isEqualTo("Leave out +")
        assertThat(leaveOutLabel(listOf("Drake"), resources)).isEqualTo("Without Drake")
        assertThat(leaveOutLabel(listOf("Drake", "Low", "Bicep"), resources)).isEqualTo("Without Drake +2")
    }
}
