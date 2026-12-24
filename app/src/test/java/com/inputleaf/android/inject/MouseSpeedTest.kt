package com.inputleaf.android.inject

import com.google.common.truth.Truth.assertThat
import org.junit.Test

class MouseSpeedTest {
    @Test
    fun `a slower mouse reports a bigger screen and a faster one a smaller screen`() {
        assertThat(MouseSpeed.serverSize(1080, 100)).isEqualTo(1080)
        assertThat(MouseSpeed.serverSize(1080, 50)).isEqualTo(2160)
        assertThat(MouseSpeed.serverSize(1080, 200)).isEqualTo(540)
        // The protocol's sizes are 16-bit signed.
        assertThat(MouseSpeed.serverSize(20_000, 25)).isEqualTo(32_767)
    }

    @Test
    fun `every edge lands on the real edge at every speed`() {
        for (percent in MouseSpeed.options) {
            val server = MouseSpeed.serverSize(1080, percent)
            assertThat(MouseSpeed.rescale(0, server, 1080)).isEqualTo(0)
            assertThat(MouseSpeed.rescale(server - 1, server, 1080)).isEqualTo(1079)
        }
    }

    @Test
    fun `an unknown screen size changes nothing`() {
        assertThat(MouseSpeed.rescale(300, 0, 0)).isEqualTo(300)
        assertThat(MouseSpeed.rescale(300, 1, 5)).isEqualTo(300)
    }
}
