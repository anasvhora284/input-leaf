package com.inputleaf.android.service

import com.inputleaf.android.inject.NativePointerState

/**
 * Deterministic overlay vs native-pointer arbitration. Pure function so Enter/Leave
 * and async attach callbacks cannot disagree.
 */
internal object CursorOverlayPolicy {

    fun shouldShowOverlay(
        cursorSettingEnabled: Boolean,
        onScreen: Boolean,
        mouseEnabled: Boolean,
        native: NativePointerState,
        expectsNativePointer: Boolean,
    ): Boolean {
        if (!onScreen || !cursorSettingEnabled || !mouseEnabled) return false
        return when (native) {
            NativePointerState.PENDING, NativePointerState.ACTIVE -> false
            NativePointerState.FALLBACK -> true
            NativePointerState.NONE -> !expectsNativePointer
        }
    }

    /** The ripple and trail around Android's own pointer. The overlay is on the phone's screen only. */
    fun shouldShowAidsOnly(
        aids: PointerAids,
        onScreen: Boolean,
        mouseEnabled: Boolean,
        native: NativePointerState,
        onPhoneDisplay: Boolean,
    ): Boolean = aids.drawn && onScreen && mouseEnabled && onPhoneDisplay && native == NativePointerState.ACTIVE
}
