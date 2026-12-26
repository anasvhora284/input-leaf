package com.inputleaf.android.shizuku.uhid

import kotlin.math.hypot
import kotlin.math.roundToInt

/**
 * Open-loop inverse of AOSP Android 16 [CurvedVelocityControl], using [PointerVelocityModel]
 * to predict each report. There is no feedback from the real pointer. Android 15 and older
 * use AOSP's older VelocityControl instead ([legacyAcceleration], #104).
 */
internal object MousePointerCompensation {

    private val SENSITIVITY_FACTORS =
        intArrayOf(1, 2, 4, 6, 7, 8, 9, 10, 11, 12, 13, 14, 16, 18, 20)

    private const val FIRST_SEGMENT_BASE_GAIN = 3.19
    private const val SEGMENT0_MAX_SPEED_MM_PER_S = 32.002

    private val CURVE_SEGMENTS = arrayOf(
        CurveSegment(SEGMENT0_MAX_SPEED_MM_PER_S, FIRST_SEGMENT_BASE_GAIN, 0.0),
        CurveSegment(52.83, 4.79, -51.254),
        CurveSegment(119.124, 7.28, -182.737),
        CurveSegment(Double.POSITIVE_INFINITY, 15.04, -1107.556),
    )

    /**
     * The XScale Android's CursorInputMapper applies to our mouse before acceleration.
     * Since Android 16 QPR1 it is the pointer display's density / 320: 1.75 at 560 dpi (#88),
     * 1.0 on most 1080p monitors (#112). It was 1.0 before. Read from
     * `dumpsys input` by the injector process ([CursorScaleReader]); 1.0 until known.
     */
    @Volatile
    var cursorScale: Double = 1.0
        set(value) {
            field = if (value.isFinite() && value > 0.0) value else 1.0
        }

    /** Panel pixels to the resolution the app sees ([CursorScale.resolution]); scales the finished move. */
    @Volatile
    var resolutionScale: Double = 1.0
        set(value) {
            field = if (value.isFinite() && value > 0.0) value else 1.0
        }

    /**
     * True on Android before 16, which scales a mouse by `2^(pointerSpeed/4)` and speeds it up
     * linearly from 1x at 500 px/s to 3x at 3000 px/s. Measured on Android 13 and 14 emulators
     * (1.0 px/count at speed 0, 2.38 at +5, 0.42 at -5). Set once the injector knows the device.
     */
    @Volatile
    var legacyAcceleration: Boolean = false

    /** Android 16 introduced the curved pointer acceleration; Android 15 is unmeasured and treated as legacy. */
    fun usesLegacyAcceleration(sdk: Int = android.os.Build.VERSION.SDK_INT): Boolean = sdk < 36

    private const val LEGACY_LOW_PX_PER_S = 500.0
    private const val LEGACY_HIGH_PX_PER_S = 3000.0
    private const val LEGACY_MAX_ACCELERATION = 3.0

    private fun legacyScale(settingsSpeed: Int): Double =
        cursorScale * resolutionScale * Math.pow(2.0, settingsSpeed.coerceIn(-7, 7) / 4.0)

    /** AOSP's VelocityControl: pixels per count at [speedPxPerS] for a pointer speed (-7..7). */
    internal fun legacyGain(speedPxPerS: Double, settingsSpeed: Int): Double {
        val scale = Math.pow(2.0, settingsSpeed.coerceIn(-7, 7) / 4.0)
        val speed = if (speedPxPerS.isNaN()) 0.0 else speedPxPerS * scale
        val boost = when {
            speed >= LEGACY_HIGH_PX_PER_S -> LEGACY_MAX_ACCELERATION
            speed > LEGACY_LOW_PX_PER_S ->
                1.0 + (speed - LEGACY_LOW_PX_PER_S) / (LEGACY_HIGH_PX_PER_S - LEGACY_LOW_PX_PER_S) *
                    (LEGACY_MAX_ACCELERATION - 1.0)
            else -> 1.0
        }
        return cursorScale * resolutionScale * scale * boost
    }

    private data class CurveSegment(
        val maxSpeedMmPerS: Double,
        val baseGain: Double,
        val reciprocal: Double,
    )

    /** Pixels per HID count at low speed, for a settings pointer speed (-7..7). */
    fun firstSegmentGain(settingsSpeed: Int): Double =
        if (legacyAcceleration) legacyScale(settingsSpeed)
        else cursorScale * resolutionScale * segmentBaseGainFromEffectiveSpeed(settingsSpeed)

    /** Sensitivity scale factor for a pointer speed (-7..7). */
    internal fun commonFactorFromEffectiveSpeed(effectiveSpeed: Int): Double {
        val speed = effectiveSpeed.coerceIn(-7, 7)
        return 0.64 * SENSITIVITY_FACTORS[speed + 7] / 10.0
    }

    /** First-segment base gain of AOSP's curve, without [cursorScale]. */
    internal fun segmentBaseGainFromEffectiveSpeed(effectiveSpeed: Int): Double {
        return commonFactorFromEffectiveSpeed(effectiveSpeed) * FIRST_SEGMENT_BASE_GAIN
    }

    fun gainForSpeedMmPerS(speedMmPerS: Double, settingsSpeed: Int): Double {
        if (speedMmPerS.isNaN() || speedMmPerS <= 0.0) {
            return firstSegmentGain(settingsSpeed)
        }
        val factor = cursorScale * resolutionScale * commonFactorFromEffectiveSpeed(settingsSpeed)
        val segment = CURVE_SEGMENTS.firstOrNull { speedMmPerS <= it.maxSpeedMmPerS } ?: CURVE_SEGMENTS.last()
        val base = factor * segment.baseGain
        val reciprocal = factor * segment.reciprocal
        return if (reciprocal == 0.0) base else base + reciprocal / speedMmPerS
    }

    /** One report: HID counts and the pixels Android will move the pointer for them. */
    data class Move(val hidX: Int, val hidY: Int, val dx: Double, val dy: Double) {
        val isNoOp: Boolean get() = hidX == 0 && hidY == 0
    }

    /**
     * Counts that move Android's pointer by about [errX],[errY] px when sent at [nowNs].
     * More counts mean more speed and so more gain, so it searches the counts per pixel.
     * ponytail: assumes the move grows with the counts, which holds unless the pointer
     * reverses inside Android's 100 ms window; the next report corrects any miss.
     */
    fun plan(errX: Double, errY: Double, model: PointerVelocityModel, nowNs: Long, settingsSpeed: Int): Move {
        val want = hypot(errX, errY)
        if (want < 0.5) return Move(0, 0, 0.0, 0.0)
        var lo = 0.0
        var hi = 1.0 / firstSegmentGain(settingsSpeed) // the curve never goes below this gain
        repeat(BISECT_STEPS) {
            val k = (lo + hi) / 2
            val (mx, my) = model.predict(nowNs, errX * k, errY * k, settingsSpeed)
            if (hypot(mx, my) < want) lo = k else hi = k
        }
        val k = (lo + hi) / 2
        val hidX = (errX * k).roundToInt().coerceIn(HidMouse.MIN_DELTA, HidMouse.MAX_DELTA)
        val hidY = (errY * k).roundToInt().coerceIn(HidMouse.MIN_DELTA, HidMouse.MAX_DELTA)
        if (hidX == 0 && hidY == 0) return Move(0, 0, 0.0, 0.0)
        val (dx, dy) = model.predict(nowNs, hidX.toDouble(), hidY.toDouble(), settingsSpeed)
        return Move(hidX, hidY, dx, dy)
    }

    private const val BISECT_STEPS = 30

    fun screenDeltaToHid(screenDelta: Int, gain: Double): Int {
        if (screenDelta == 0 || gain <= 0.0) return 0
        return (screenDelta / gain).roundToInt().coerceIn(HidMouse.MIN_DELTA, HidMouse.MAX_DELTA)
    }

    /** Scale a pointer coordinate when display size changes (same display, new bounds). */
    fun scaleCoord(value: Int, oldMax: Int, newMax: Int): Int {
        if (oldMax <= 0 || newMax <= 0) return value.coerceIn(0, newMax)
        return ((value.toLong() * newMax) / oldMax).toInt().coerceIn(0, newMax)
    }
}
