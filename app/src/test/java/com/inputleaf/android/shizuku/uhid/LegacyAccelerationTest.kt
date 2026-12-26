package com.inputleaf.android.shizuku.uhid

import com.google.common.truth.Truth.assertThat
import org.junit.After
import org.junit.Before
import org.junit.Test

/** Android 13 and 14 emulator measurements, #104: 1.0 px/count at speed 0, 2.38 at +5, 0.42 at -5. */
class LegacyAccelerationTest {

    @Before
    fun legacy() {
        MousePointerCompensation.cursorScale = 1.0
        MousePointerCompensation.legacyAcceleration = true
    }

    @After
    fun reset() {
        MousePointerCompensation.cursorScale = 1.0
        MousePointerCompensation.resolutionScale = 1.0
        MousePointerCompensation.legacyAcceleration = false
    }

    @Test
    fun `Android 15 and older use legacy acceleration, 16 does not`() {
        assertThat(MousePointerCompensation.usesLegacyAcceleration(35)).isTrue()
        assertThat(MousePointerCompensation.usesLegacyAcceleration(36)).isFalse()
        assertThat(MousePointerCompensation.usesLegacyAcceleration()).isTrue() // JVM SDK is 0
    }

    @Test
    fun `low speed gain is two to the pointer speed over four`() {
        assertThat(MousePointerCompensation.firstSegmentGain(0)).isWithin(1e-9).of(1.0)
        assertThat(MousePointerCompensation.firstSegmentGain(5)).isWithin(0.001).of(2.378)
        assertThat(MousePointerCompensation.firstSegmentGain(-5)).isWithin(0.001).of(0.42)
    }

    @Test
    fun `cursor scale multiplies the legacy gain`() {
        MousePointerCompensation.cursorScale = 1.75
        assertThat(MousePointerCompensation.firstSegmentGain(0)).isWithin(1e-9).of(1.75)
        assertThat(MousePointerCompensation.legacyGain(0.0, 0)).isWithin(1e-9).of(1.75)
    }

    @Test
    fun `a lowered resolution shrinks the move but not the speed Android accelerates by`() {
        fun burst(): Double {
            val model = PointerVelocityModel()
            var moved = 0.0
            for (i in 0 until 16) {
                moved += model.predict(i * 10_000_000L, 50.0, 0.0, 0).first
                model.record(i * 10_000_000L, 50, 0)
            }
            return moved
        }
        for (legacy in listOf(true, false)) {
            MousePointerCompensation.legacyAcceleration = legacy
            MousePointerCompensation.resolutionScale = 1.0
            val slow = MousePointerCompensation.firstSegmentGain(0)
            val full = burst()
            MousePointerCompensation.resolutionScale = 0.75
            assertThat(burst()).isWithin(1e-6).of(full * 0.75)
            assertThat(MousePointerCompensation.firstSegmentGain(0)).isWithin(1e-9).of(slow * 0.75)
        }
        MousePointerCompensation.resolutionScale = Double.NaN
        assertThat(MousePointerCompensation.resolutionScale).isEqualTo(1.0)
    }

    @Test
    fun `gain ramps from 1x at 500 px per s to 3x at 3000 px per s`() {
        assertThat(MousePointerCompensation.legacyGain(0.0, 0)).isWithin(1e-9).of(1.0)
        assertThat(MousePointerCompensation.legacyGain(500.0, 0)).isWithin(1e-9).of(1.0)
        assertThat(MousePointerCompensation.legacyGain(1750.0, 0)).isWithin(1e-9).of(2.0)
        assertThat(MousePointerCompensation.legacyGain(3000.0, 0)).isWithin(1e-9).of(3.0)
        assertThat(MousePointerCompensation.legacyGain(9000.0, 0)).isWithin(1e-9).of(3.0)
        assertThat(MousePointerCompensation.legacyGain(Double.NaN, 0)).isWithin(1e-9).of(1.0)
    }

    @Test
    fun `thresholds compare the scaled speed like AOSP`() {
        // At +5 the scale is 2.378, so 1262 px/s counts as 3000 and gets the full 3x boost.
        val scale = Math.pow(2.0, 5 / 4.0)
        assertThat(MousePointerCompensation.legacyGain(3000.0 / scale, 5)).isWithin(1e-6).of(3.0 * scale)
    }

    @Test
    fun `an isolated report moves the pointer one pixel per count`() {
        val moved = PointerVelocityModel().predict(0L, 300.0, 0.0, 0).first
        assertThat(moved).isWithin(1e-9).of(300.0)
    }

    @Test
    fun `a fast burst accelerates beyond one pixel per count`() {
        val model = PointerVelocityModel()
        var moved = 0.0
        var counts = 0
        for (i in 0 until 16) {
            val t = i * 10_000_000L // a report every 10 ms
            moved += model.predict(t, 50.0, 0.0, 0).first
            model.record(t, 50, 0)
            counts += 50
        }
        assertThat(moved / counts).isGreaterThan(1.3)
    }

    @Test
    fun `planning a 300 px move sends about 300 counts`() {
        val move = MousePointerCompensation.plan(300.0, 0.0, PointerVelocityModel(), 0L, 0)
        assertThat(move.hidX).isIn(com.google.common.collect.Range.closed(299, 301))
        assertThat(move.dx).isWithin(1.5).of(300.0)
    }
}
