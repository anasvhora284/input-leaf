package com.inputleaf.android.service

import com.google.common.truth.Truth.assertThat
import com.inputleaf.android.inject.NativePointerState
import org.junit.Test

class CursorOverlayPolicyTest {

    @Test
    fun `native attaching hides overlay even if cursor setting is on`() {
        assertThat(
            CursorOverlayPolicy.shouldShowOverlay(
                cursorSettingEnabled = true,
                onScreen = true,
                mouseEnabled = true,
                native = NativePointerState.PENDING,
                expectsNativePointer = true,
            ),
        ).isFalse()
    }

    @Test
    fun `native attached hides overlay`() {
        assertThat(
            CursorOverlayPolicy.shouldShowOverlay(
                cursorSettingEnabled = true,
                onScreen = true,
                mouseEnabled = true,
                native = NativePointerState.ACTIVE,
                expectsNativePointer = true,
            ),
        ).isFalse()
    }

    @Test
    fun `expects native before attach completes hides overlay to avoid flash`() {
        assertThat(
            CursorOverlayPolicy.shouldShowOverlay(
                cursorSettingEnabled = true,
                onScreen = true,
                mouseEnabled = true,
                native = NativePointerState.NONE,
                expectsNativePointer = true,
            ),
        ).isFalse()
    }

    @Test
    fun `uhid failure shows fallback overlay when cursor setting is on`() {
        assertThat(
            CursorOverlayPolicy.shouldShowOverlay(
                cursorSettingEnabled = true,
                onScreen = true,
                mouseEnabled = true,
                native = NativePointerState.FALLBACK,
                expectsNativePointer = true,
            ),
        ).isTrue()
    }

    @Test
    fun `leave hides overlay regardless of native state`() {
        for (native in NativePointerState.entries) {
            assertThat(
                CursorOverlayPolicy.shouldShowOverlay(
                    cursorSettingEnabled = true,
                    onScreen = false,
                    mouseEnabled = true,
                    native = native,
                    expectsNativePointer = true,
                ),
            ).isFalse()
        }
    }

    @Test
    fun `accessibility without native pointer shows overlay`() {
        assertThat(
            CursorOverlayPolicy.shouldShowOverlay(
                cursorSettingEnabled = true,
                onScreen = true,
                mouseEnabled = true,
                native = NativePointerState.NONE,
                expectsNativePointer = false,
            ),
        ).isTrue()
    }

    @Test
    fun `cursor setting off never shows overlay`() {
        assertThat(
            CursorOverlayPolicy.shouldShowOverlay(
                cursorSettingEnabled = false,
                onScreen = true,
                mouseEnabled = true,
                native = NativePointerState.FALLBACK,
                expectsNativePointer = false,
            ),
        ).isFalse()
    }

    @Test
    fun `the ripple and trail go around Android's pointer only on the phone and while it is there`() {
        fun shown(
            aids: PointerAids = PointerAids(stopRipple = true),
            onScreen: Boolean = true,
            native: NativePointerState = NativePointerState.ACTIVE,
            onPhone: Boolean = true,
        ) = CursorOverlayPolicy.shouldShowAidsOnly(aids, onScreen, mouseEnabled = true, native, onPhone)

        assertThat(shown()).isTrue()
        assertThat(shown(aids = PointerAids(trail = true))).isTrue()
        assertThat(shown(aids = PointerAids(slowMoves = true))).isFalse()
        assertThat(shown(onScreen = false)).isFalse()
        assertThat(shown(native = NativePointerState.PENDING)).isFalse()
        assertThat(shown(onPhone = false)).isFalse()
    }
}
