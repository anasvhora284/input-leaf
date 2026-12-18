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
    fun waitProbesTunnelAndUsbWithoutWifi() {
        var asked = false
        assertThat(ReconnectWait.networkUp("127.0.0.1") { asked = true; false }).isTrue()
        assertThat(ReconnectWait.networkUp("100.104.6.109") { false }).isTrue()
        assertThat(asked).isFalse()
        assertThat(ReconnectWait.networkUp("192.168.1.20") { false }).isFalse()
        assertThat(ReconnectWait.networkUp("192.168.1.20") { true }).isTrue()
    }

    @Test
    fun pausedTextMentionsTunnel() {
        assertThat(ReconnectWait.text("PC", false)).contains("tunnel")
    }
}
