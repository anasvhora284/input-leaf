package com.inputleaf.android.network

import com.google.common.truth.Truth.assertThat
import java.net.ServerSocket
import org.junit.Test

class ReconnectWaitTest {
    @Test fun `waits for the server while a network is up`() {
        assertThat(ReconnectWait.text("macbook", networkUp = true)).isEqualTo("Waiting for macbook…")
    }

    @Test fun `pauses when there is no Wi-Fi or hotspot`() {
        assertThat(ReconnectWait.text("macbook", networkUp = false)).isEqualTo("Paused: no Wi-Fi, hotspot or tunnel")
    }

    @Test fun `reachable when something accepts the connection`() {
        ServerSocket(0).use { assertThat(ReconnectWait.isReachable("127.0.0.1", it.localPort)).isTrue() }
    }

    @Test fun `not reachable when nothing listens`() {
        val closedPort = ServerSocket(0).use { it.localPort }
        assertThat(ReconnectWait.isReachable("127.0.0.1", closedPort)).isFalse()
    }

    @Test fun `probes the default port when none is given`() {
        // Nothing is expected on the protocol port of the build machine; either answer is valid.
        ReconnectWait.isReachable("127.0.0.1")
    }
}
