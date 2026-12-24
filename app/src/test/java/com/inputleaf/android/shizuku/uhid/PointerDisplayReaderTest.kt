package com.inputleaf.android.shizuku.uhid

import com.google.common.truth.Truth.assertThat
import org.junit.Test

class PointerDisplayReaderTest {
    // Trimmed from `dumpsys input` on an Android 17 emulator with a 1920x1080 second display.
    private val dump = """
PointerChoreographer:
  DisplayTopologyGraph:
    PrimaryDisplayId: 2
    TopologyGraph:
      displayId(2):AdjacentDisplays: []
      Density: 160
      Bounds: FloatRect(0.000000, 0.000000, 1920.000000, 1080.000000)
"""

    @Test
    fun `reads the primary display`() {
        assertThat(PointerDisplayReader.parse(dump)).isEqualTo(2)
        assertThat(PointerDisplayReader.parse("PrimaryDisplayId: 0")).isEqualTo(0)
    }

    @Test
    fun `no topology gives null`() {
        assertThat(PointerDisplayReader.parse("PrimaryDisplayId: -1")).isNull()
        assertThat(PointerDisplayReader.parse("")).isNull()
    }

    @Test
    fun `read parses the command's output, and a command that can't run gives null`() {
        assertThat(PointerDisplayReader.read(listOf("echo", dump))).isEqualTo(2)
        assertThat(PointerDisplayReader.read(listOf("/nonexistent/dumpsys"))).isNull()
    }
}
