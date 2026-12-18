package com.inputleaf.android.network

import com.google.common.truth.Truth.assertThat
import org.junit.Test

class ReconnectWaitTunnelTest {
    @Test
    fun usbAndTunnelHostsNeedNoWifi() {
        listOf("127.0.0.1", "localhost", "100.64.0.1", "100.101.5.9", "100.127.255.254", "pc.tail1234.ts.net")
            .forEach { assertThat(ReconnectWait.isTunnelOrUsbHost(it)).isTrue() }
    }

    @Test
    fun lanAndOtherHostsDo() {
        listOf("192.168.1.5", "10.0.0.2", "100.63.0.1", "100.128.0.1", "mypc.local", "1.2.3", "a.b.c.d")
            .forEach { assertThat(ReconnectWait.isTunnelOrUsbHost(it)).isFalse() }
    }

    @Test
    fun pausedTextMentionsTunnel() {
        assertThat(ReconnectWait.text("PC", false)).contains("tunnel")
    }
}
