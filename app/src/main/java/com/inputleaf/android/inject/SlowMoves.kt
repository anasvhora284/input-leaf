package com.inputleaf.android.inject

import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * "Slow down for small targets" (#79): slow hand movements move the pointer less than fast ones.
 *
 * The server owns the position, so the pointer here may only trail or lead it for a while. Slow
 * moves build up that offset and fast moves take it back, always as part of a real movement, so
 * the pointer never drifts while the mouse is still. The offset may not exceed a share of the
 * distance to the nearest edge, which brings it to zero exactly when the server reaches the edge.
 */
class SlowMoves(private val nowNs: () -> Long = System::nanoTime) {
    @Volatile var enabled = false

    private var offsetX = 0.0
    private var offsetY = 0.0
    private var lastX = 0
    private var lastY = 0
    private var lastAt = 0L
    /** Server pixels per second, averaged so a burst of late packets doesn't look like a flick. */
    private var speed = 0.0

    /** Puts the pointer back on the server's position, at server pixel ([x], [y]). */
    @Synchronized
    fun reset(x: Int, y: Int) {
        offsetX = 0.0
        offsetY = 0.0
        speed = 0.0
        lastX = x
        lastY = y
        lastAt = nowNs()
    }

    /** Where the pointer goes on a [width] x [height] screen for a position on the server's idea of it. */
    @Synchronized
    fun move(x: Int, y: Int, serverWidth: Int, serverHeight: Int, width: Int, height: Int): Pair<Int, Int> {
        if (minOf(serverWidth, serverHeight, width, height) <= 1) return x to y
        val now = nowNs()
        val elapsed = (now - lastAt) / 1e9
        speed = speed * exp(-elapsed / WINDOW_S) + hypot((x - lastX).toDouble(), (y - lastY).toDouble()) / WINDOW_S
        val fast = ((speed - SLOW) / (FAST - SLOW)).coerceIn(0.0, 1.0)

        val scaleX = (width - 1.0) / (serverWidth - 1)
        val scaleY = (height - 1.0) / (serverHeight - 1)
        offsetX = offset(offsetX, (x - lastX) * scaleX, x * scaleX, width - 1.0, fast)
        offsetY = offset(offsetY, (y - lastY) * scaleY, y * scaleY, height - 1.0, fast)
        lastX = x
        lastY = y
        lastAt = now
        return (x * scaleX + offsetX).roundToInt().coerceIn(0, width - 1) to
            (y * scaleY + offsetY).roundToInt().coerceIn(0, height - 1)
    }

    private fun offset(old: Double, moved: Double, position: Double, max: Double, fast: Double): Double {
        val held = old - moved * HOLD_BACK * (1 - fast)
        val takeBack = abs(moved) * CATCH_UP * fast
        val limit = (min(position, max - position) * HOLD_BACK).coerceAtLeast(0.0)
        return (held - held.coerceIn(-takeBack, takeBack)).coerceIn(-limit, limit)
    }

    companion object {
        /** A slow move covers 1 - HOLD_BACK of the distance. */
        const val HOLD_BACK = 0.6
        private const val CATCH_UP = 0.5

        // ponytail: thresholds in PC pixels per second, picked by reasoning, not measured on a
        // Boox; make them a setting if one value doesn't suit everyone.
        private const val SLOW = 150.0
        private const val FAST = 700.0
        private const val WINDOW_S = 0.06
    }
}
