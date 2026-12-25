package com.inputleaf.android.service

/** Help for following the pointer on slow screens, such as e-ink (#79). All off by default. */
data class PointerAids(
    /** Slow hand movements move the pointer less; see SlowMoves. */
    val slowMoves: Boolean = false,
    /** A ring around the pointer for a moment after it stops. */
    val stopRing: Boolean = false,
    /** Copies of the pointer left behind while it moves. */
    val trail: Boolean = false,
) {
    /** Whether anything has to be drawn on the screen. */
    val drawn: Boolean get() = stopRing || trail
}
