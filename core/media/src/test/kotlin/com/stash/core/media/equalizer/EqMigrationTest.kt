package com.stash.core.media.equalizer

import com.google.common.truth.Truth.assertThat
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import io.mockk.slot
import kotlinx.coroutines.runBlocking
import org.junit.Test

class EqMigrationTest {
  private val newStore = mockk<EqStore>(relaxed = true)
  private val oldStore = mockk<LegacyEqualizerStore>(relaxed = true)

  private fun v1(gains: FloatArray = FloatArray(5), bass: Float = 0f, on: Boolean = true, preamp: Float = 0f, presetId: String = "custom") =
    EqStateV1(enabled = on, presetId = presetId, gainsDb = gains, preampDb = preamp, bassBoostDb = bass)

  private suspend fun migrated(): EqState {
    val written = slot<EqState>()
    coEvery { newStore.write(capture(written)) } returns Unit
    EqMigration(newStore, oldStore).migrateIfNeeded()
    return written.captured
  }

  // ── v1 → v2 (the shared spec §5) ─────────────────────────────────────────────────────────────────────────────

  @Test fun `v1's curve is read at the ten centres at 48 kHz, to the nearest half dB`() {
    // The old Bass Boost preset (60 Hz +5, 230 Hz +3): reference values 1.77, 5.21, 2.55, 3.24, 0.84, 0.19, 0.05, ...
    assertThat(EqMigration.bandsFrom(floatArrayOf(5f, 3f, 0f, 0f, 0f), 0f))
      .containsExactly(2.0, 5.0, 2.5, 3.0, 1.0, 0.0, 0.0, 0.0, 0.0, 0.0).inOrder()
    // All five bands moved and the bass shelf half up.
    assertThat(EqMigration.bandsFrom(floatArrayOf(4f, 2f, -1f, 2f, 3f), 7.5f))
      .containsExactly(9.0, 10.5, 4.0, 2.5, 0.0, -0.5, 0.5, 2.0, 1.0, 2.5).inOrder()
  }

  @Test fun `values past 12 dB are held at 12 - the old bass shelf at its top`() {
    assertThat(EqMigration.bandsFrom(FloatArray(5), 15f))
      .containsExactly(12.0, 12.0, 5.0, 0.5, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0).inOrder()
    assertThat(EqMigration.bandsFrom(FloatArray(5) { -12f }, 0f))
      .containsExactly(-4.5, -12.0, -8.5, -12.0, -8.5, -12.0, -8.5, -12.0, -6.0, -9.0).inOrder()
  }

  @Test fun `Bass and Treble start at 0, the switch stays as it was, the preamp is dropped`() {
    val on = EqMigration.toV2(v1(floatArrayOf(5f, 3f, 0f, 0f, 0f), bass = 6f, preamp = -4f, on = true))
    assertThat(on.on).isTrue()
    assertThat(on.bass).isEqualTo(0.0)
    assertThat(on.treble).isEqualTo(0.0)
    assertThat(EqMigration.toV2(v1(floatArrayOf(5f, 3f, 0f, 0f, 0f), on = false)).on).isFalse()
  }

  @Test fun `an old Flat is Flat - and bands that are no built-in look are custom`() {
    val flat = EqMigration.toV2(v1(presetId = "flat"))
    assertThat(flat.look).isEqualTo(EqLooks.FLAT_ID)
    assertThat(flat.bands).containsExactlyElementsIn(EqState.FLAT)
    // A flat curve under another old preset id is still Flat: the bands decide.
    assertThat(EqMigration.toV2(v1(presetId = "rock")).look).isEqualTo(EqLooks.FLAT_ID)
    // The old Bass Boost is not the new Bass look.
    assertThat(EqMigration.toV2(v1(floatArrayOf(5f, 3f, 0f, 0f, 0f), presetId = "bass")).look).isNull()
  }

  @Test fun `saved v1 presets come along as saved looks - and the one in use stays chosen`() {
    val old = v1(floatArrayOf(1f, 0f, 0f, 0f, 0f), presetId = "u_1").copy(
      customPresets = listOf(
        NamedPreset("u_1", "Car", floatArrayOf(1f, 0f, 0f, 0f, 0f), -3f),
        NamedPreset("u_2", "A name much longer than twenty-four characters", floatArrayOf(0f, 0f, 0f, 0f, 6f), 0f),
      ),
    )
    val v2 = EqMigration.toV2(old)
    assertThat(v2.looks.map { it.id }).containsExactly("u_1", "u_2").inOrder()
    assertThat(v2.looks[0].bands).containsExactly(0.5, 1.0, 0.5, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0).inOrder()
    assertThat(v2.looks[1].name).hasLength(EqLooks.NAME_MAX)
    assertThat(v2.look).isEqualTo("u_1")
  }

  @Test fun `a v1 record is migrated once, written under v2, and the v1 key is only read`() = runBlocking {
    coEvery { newStore.hasV2() } returns false
    coEvery { newStore.readV1() } returns v1(floatArrayOf(5f, 3f, 0f, 0f, 0f), on = true)
    val v2 = migrated()
    assertThat(v2.on).isTrue()
    assertThat(v2.bands).containsExactly(2.0, 5.0, 2.5, 3.0, 1.0, 0.0, 0.0, 0.0, 0.0, 0.0).inOrder()
    coVerify(exactly = 0) { newStore.writeV1(any()) }
    coVerify(exactly = 0) { oldStore.readLegacy() }
  }

  @Test fun `migration is idempotent - skipped once v2 is written`() = runBlocking {
    coEvery { newStore.hasV2() } returns true
    EqMigration(newStore, oldStore).migrateIfNeeded()
    coVerify(exactly = 0) { newStore.write(any()) }
    coVerify(exactly = 0) { newStore.readV1() }
    coVerify(exactly = 0) { oldStore.readLegacy() }
  }

  @Test fun `nothing at all writes the default, off, so it never runs again`() = runBlocking {
    coEvery { newStore.hasV2() } returns false
    coEvery { newStore.readV1() } returns null
    coEvery { oldStore.exists() } returns false
    assertThat(migrated()).isEqualTo(EqState())
  }

  // ── The legacy store → v1 → v2 ───────────────────────────────────────────────────────────────────────────────

  private fun legacyOnly() {
    coEvery { newStore.hasV2() } returns false
    coEvery { newStore.readV1() } returns null
    coEvery { oldStore.exists() } returns true
  }

  @Test fun `the legacy store is forced off even if it said on`() = runBlocking {
    legacyOnly()
    coEvery { oldStore.readLegacy() } returns LegacySettings(
      enabled = true, presetName = "ROCK", gains = listOf(400, 200, -100, 200, 300), bassBoostStrength = 500,
    )
    assertThat(migrated().on).isFalse()
    coVerify { newStore.writeV1(match { !it.enabled }) }
  }

  @Test fun `the legacy store keeps its gains, preset id and bass on the way through v1`() = runBlocking {
    legacyOnly()
    coEvery { oldStore.readLegacy() } returns LegacySettings(
      enabled = true, presetName = "ROCK", gains = listOf(400, 200, -100, 200, 300), bassBoostStrength = 500,
    )
    val v2 = migrated()
    coVerify {
      newStore.writeV1(match {
        it.presetId == "rock" &&
          it.gainsDb.contentEquals(floatArrayOf(4f, 2f, -1f, 2f, 3f)) &&
          it.bassBoostDb in 7.4f..7.6f // 500/1000 * 15 = 7.5
      })
    }
    assertThat(v2.bands).containsExactly(9.0, 10.5, 4.0, 2.5, 0.0, -0.5, 0.5, 2.0, 1.0, 2.5).inOrder()
  }

  @Test fun `the legacy store is deleted once migrated`() = runBlocking {
    legacyOnly()
    coEvery { oldStore.readLegacy() } returns LegacySettings(
      enabled = false, presetName = "FLAT", gains = listOf(0, 0, 0, 0, 0), bassBoostStrength = 0,
    )
    migrated()
    coVerify { oldStore.deleteLegacy() }
  }

  // Regression test for the v0.8.0 production crash. Empty legacy gains
  // ([]) hit `coerceIn(0, -1)` because `List.lastIndex` is -1 for an
  // empty list. Crashed StashPlaybackService.onCreate via the
  // runBlocking call inside EqController.<init>, killing every play
  // attempt for users with the empty-array legacy state.
  @Test fun `empty legacy gains do not crash`() = runBlocking<Unit> {
    legacyOnly()
    coEvery { oldStore.readLegacy() } returns LegacySettings(
      enabled = true, presetName = "FLAT", gains = emptyList(), bassBoostStrength = 0,
    )
    assertThat(migrated().bands).containsExactlyElementsIn(EqState.FLAT)
  }

  @Test fun `legacy gains of another count are resampled without a crash`() = runBlocking {
    legacyOnly()
    coEvery { oldStore.readLegacy() } returns LegacySettings(
      enabled = false, presetName = "FLAT", gains = listOf(300, -300, 100), bassBoostStrength = 0,
    )
    assertThat(migrated().bands).hasSize(10)
    coVerify { newStore.writeV1(match { it.gainsDb.size == 5 }) }
  }
}
