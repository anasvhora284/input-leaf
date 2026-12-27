package com.inputleaf.android.shizuku.uhid

import com.google.common.truth.Truth.assertThat
import org.junit.Test

class CursorScaleReaderTest {
    // Trimmed from `dumpsys input` on a OnePlus Nord 4, Android 16.
    private val dump = """
  Device 12: Logitech Mouse
    Cursor Input Mapper:
      XScale: 1.000
  Device 44: Input Leaf Mouse HID
    Sources: MOUSE
    Cursor Input Mapper:
      Parameters:
        Mode: POINTER
      XScale: 1.750
      YScale: 1.750
      ViewportDensityDpi: 560
  Device -1: Virtual
    Keyboard Input Mapper:
"""

    @Test
    fun `reads the XScale of the named device only`() {
        assertThat(CursorScaleReader.parse(dump, "Input Leaf Mouse HID")).isEqualTo(1.75)
        assertThat(CursorScaleReader.parse(dump, "Logitech Mouse")).isEqualTo(1.0)
    }

    @Test
    fun `an unlisted device or a section without XScale gives null`() {
        assertThat(CursorScaleReader.parse(dump, "Input Leaf Pen")).isNull()
        assertThat(CursorScaleReader.parse(dump, "Virtual")).isNull()
        assertThat(CursorScaleReader.parse("", "Input Leaf Mouse HID")).isNull()
    }

    @Test
    fun `read parses the command's output, and a command that can't run gives null`() {
        assertThat(CursorScaleReader.read("Input Leaf Mouse HID", listOf("echo", dump))).isEqualTo(CursorScale(1.75))
        assertThat(CursorScaleReader.read("Input Leaf Mouse HID", listOf("/nonexistent/dumpsys"))).isNull()
    }

    // From `dumpsys input` on an Android 14 emulator after `wm size 810x1800`.
    private fun viewport(displayId: Int, logical: String, physical: String) =
        "Viewport INTERNAL: displayId=$displayId, uniqueId=local:46, port=0, orientation=0, " +
            "logicalFrame=[$logical], physicalFrame=[$physical], deviceSize=[1080, 2400], isActive=[1]\n"

    @Test
    fun `a lowered resolution scales by app pixels per panel pixel, in any rotation`() {
        fun scale(dump: String) = CursorScaleReader.parseResolutionScale(dump)
        assertThat(scale(viewport(0, "0, 0, 810, 1800", "0, 0, 1080, 2400"))).isEqualTo(0.75)
        assertThat(scale(viewport(0, "0, 0, 1800, 810", "0, 0, 1080, 2400"))).isEqualTo(0.75)
        assertThat(scale(viewport(0, "0, 0, 1080, 2400", "0, 0, 1080, 2400"))).isEqualTo(1.0)
        assertThat(CursorScaleReader.read("Input Leaf Mouse HID", listOf("echo", viewport(0, "0, 0, 810, 1800", "0, 0, 1080, 2400") + dump)))
            .isEqualTo(CursorScale(1.75, 0.75, longSide = 1800))
    }

    @Test
    fun `the resolution counts as in use only once the pointer and the dispatcher have it too`() {
        fun longSide(copies: String) = CursorScaleReader.read(
            "Input Leaf Mouse HID",
            listOf("echo", viewport(0, "0, 0, 810, 1800", "0, 0, 1080, 2400") + dump + copies),
        )?.longSide
        assertThat(longSide("\n  Display: 0\n    logicalSize=1080x2400\n")).isEqualTo(-1)
        assertThat(longSide("\n  Display: 0\n    logicalSize=1800x810\n")).isEqualTo(1800)
        val pointer = "\n      DisplayViewport[id=0]\n        Width=%s\n"
        val current = "  Display: 0\n    logicalSize=810x1800\n"
        assertThat(longSide(pointer.format("1080, Height=2400") + current)).isEqualTo(-1)
        assertThat(longSide(pointer.format("810, Height=1800") + current)).isEqualTo(1800)
        // The state at the last ANR is printed again further down.
        assertThat(longSide("\n  Display: 0\n    logicalSize=810x1800\n  Display: 0\n    logicalSize=1080x2400\n")).isEqualTo(1800)
        assertThat(longSide("\n  Display: 2\n    logicalSize=1920x1080\n")).isEqualTo(1800)
    }

    @Test
    fun `the resolution is read for the pointer's display, and an unreadable one changes nothing`() {
        fun scale(dump: String) = CursorScaleReader.parseResolutionScale(dump)
        val phone = viewport(0, "0, 0, 810, 1800", "0, 0, 1080, 2400")
        val monitor = viewport(2, "0, 0, 1920, 1080", "0, 0, 1920, 1080")
        assertThat(scale("PrimaryDisplayId: 2\n$phone$monitor")).isEqualTo(1.0)
        assertThat(scale("PrimaryDisplayId: 0\n$monitor$phone")).isEqualTo(0.75)
        assertThat(scale("")).isEqualTo(1.0)
        assertThat(scale(viewport(0, "0, 0, 0, 0", "0, 0, 1080, 2400"))).isEqualTo(1.0)
        assertThat(scale(viewport(0, "0, 0, 810, 1800", "0, 0, 0, 0"))).isEqualTo(1.0)
        assertThat(scale(viewport(0, "0, 0, 810, 1800", "0, 0, ?, ?"))).isEqualTo(1.0)
    }

    @Test
    fun `the default command gives null for a device that isn't there`() {
        assertThat(CursorScaleReader.read("No such device")).isNull()
    }
}
