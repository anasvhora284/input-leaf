package com.inputleaf.android.inject

import kotlin.math.abs

/** A user speed setting, as a percentage; 100% keeps what the server sends. */
open class SpeedSetting(val options: List<Int>) {
    val default = 100

    /** Snaps a stored or out-of-range value to the nearest offered option. */
    fun fromStorage(value: Int?): Int =
        if (value == null) default else options.minBy { abs(it - value) }

    fun multiplier(percent: Int): Double = fromStorage(percent) / 100.0

    fun label(percent: Int): String = when (val p = fromStorage(percent)) {
        default -> "Normal (100%)"
        else -> "$p%"
    }
}

/** Wheel distance (#19). One setting covers both axes. */
object ScrollSpeed : SpeedSetting(listOf(25, 50, 75, 100, 150, 200, 300, 400))

/**
 * Cursor speed on this device (#79). The server tracks the cursor and sends exact positions, so
 * slowing the cursor here alone would leave the screen edges in the wrong place. Instead the
 * server is told the screen is bigger (slower) or smaller (faster), and its positions are scaled back.
 */
object MouseSpeed : SpeedSetting(listOf(25, 50, 75, 100, 125, 150, 200)) {
    /** The size to tell the server for [size] real pixels. DINF carries 16-bit signed sizes. */
    fun serverSize(size: Int, percent: Int): Int =
        Math.round(size / multiplier(percent)).coerceAtMost(Short.MAX_VALUE.toLong()).toInt()

    /** Moves [value] from a [from]-pixel screen to a [to]-pixel one, last pixel onto last pixel. */
    fun rescale(value: Int, from: Int, to: Int): Int =
        if (from == to || from <= 1) value else Math.round(value.toDouble() * (to - 1) / (from - 1)).toInt()
}
