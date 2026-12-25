package com.inputleaf.android.service

/** Help for following the pointer on slow screens, such as e-ink (#79). All off by default. */
data class PointerAids(
    /** Slow hand movements move the pointer less; see SlowMoves. */
    val slowMoves: Boolean = false,
    /** A ripple in the arrow's shape when the pointer stops. */
    val stopRipple: Boolean = false,
    /** Copies of the pointer left behind while it moves. */
    val trail: Boolean = false,
) {
    /** Whether anything has to be drawn on the screen. */
    val drawn: Boolean get() = stopRipple || trail
}
