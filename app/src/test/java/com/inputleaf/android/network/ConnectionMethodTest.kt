package com.inputleaf.android.network

import com.google.common.truth.Truth.assertThat
import java.io.EOFException
import java.net.ConnectException
import java.net.ServerSocket
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import org.junit.Test

class ConnectionMethodTest {
    @Test
    fun methodFromHost() {
        assertThat(ConnectionMethod.of("127.0.0.1")).isEqualTo(ConnectionMethod.USB)
        assertThat(ConnectionMethod.of("localhost")).isEqualTo(ConnectionMethod.USB)
        assertThat(ConnectionMethod.of("100.104.6.109")).isEqualTo(ConnectionMethod.TUNNEL)
        assertThat(ConnectionMethod.of("pc.tail1.ts.net")).isEqualTo(ConnectionMethod.TUNNEL)
        assertThat(ConnectionMethod.of("192.168.1.5")).isEqualTo(ConnectionMethod.WIFI)
        assertThat(ConnectionMethod.of("mypc.local")).isEqualTo(ConnectionMethod.WIFI)
    }

    @Test
    fun classifiesFailures() {
        assertThat(ConnectionProbe.classify(null)).isEqualTo(ProbeResult.OK)
        assertThat(ConnectionProbe.classify(SocketTimeoutException())).isEqualTo(ProbeResult.TIMED_OUT)
        assertThat(ConnectionProbe.classify(UnknownHostException("x"))).isEqualTo(ProbeResult.UNRESOLVED)
        assertThat(ConnectionProbe.classify(ConnectException("Connection refused"))).isEqualTo(ProbeResult.REFUSED)
        assertThat(ConnectionProbe.classify(ConnectException("Network is unreachable"))).isEqualTo(ProbeResult.OTHER)
        assertThat(ConnectionProbe.classify(ConnectException())).isEqualTo(ProbeResult.OTHER)
        assertThat(ConnectionProbe.classify(EOFException())).isEqualTo(ProbeResult.REFUSED)
    }

    @Test
    fun relayThatHangsUpIsNotAServer() {
        // What adb reverse does while the PC server is down: accept, then close at once.
        ServerSocket(0).use { server ->
            val t = Thread { server.accept().close() }.apply { start() }
            assertThat(ConnectionProbe.probe("127.0.0.1", server.localPort)).isEqualTo(ProbeResult.REFUSED)
            t.join()
        }
        // The reconnect wait must not treat it as a live server either.
        ServerSocket(0).use { server ->
            val t = Thread { server.accept().close() }.apply { start() }
            assertThat(ReconnectWait.isReachable("127.0.0.1", server.localPort)).isFalse()
            t.join()
        }
    }

    @Test
    fun validatesAddresses() {
        listOf("192.168.1.20", " 100.104.6.109 ", "127.0.0.1", "studio-pc", "pc.tailnet.ts.net")
            .forEach { assertThat(ConnectionProbe.isValidAddress(it)).isTrue() }
        listOf("", "  ", "300.1.1.1", "1.2.3", "fd7a::1", "pc name", "pc_1")
            .forEach { assertThat(ConnectionProbe.isValidAddress(it)).isFalse() }
    }

    @Test
    fun quietOrTalkingServerAnswers() {
        ServerSocket(0).use { server ->
            // Accepted but silent: a TLS server waiting for the client hello.
            assertThat(ConnectionProbe.probe("127.0.0.1", server.localPort)).isEqualTo(ProbeResult.OK)
        }
        ServerSocket(0).use { server ->
            val t = Thread { server.accept().use { it.getOutputStream().write(1); Thread.sleep(500) } }.apply { start() }
            assertThat(ConnectionProbe.probe("127.0.0.1", server.localPort)).isEqualTo(ProbeResult.OK)
            t.join()
        }
    }

    @Test
    fun everyMethodAndResultHasAHint() {
        for (m in ConnectionMethod.values()) {
            assertThat(ConnectionProbe.steps(m)).isNotEmpty()
            assertThat(m.title).isNotEmpty()
            for (r in ProbeResult.values()) assertThat(ConnectionProbe.hint(m, r)).isNotEmpty()
        }
        assertThat(ConnectionProbe.hint(ConnectionMethod.TUNNEL, ProbeResult.TIMED_OUT)).contains("add Input Leaf")
        assertThat(ConnectionProbe.USB_COMMAND).isEqualTo("adb reverse tcp:24800 tcp:24800")
        assertThat(ConnectionProbe.hint(ConnectionMethod.USB, ProbeResult.REFUSED)).contains("adb reverse tcp:24800 tcp:24800")
        assertThat(ConnectionProbe.steps(ConnectionMethod.USB).mapNotNull { it.command }).containsExactly(ConnectionProbe.USB_COMMAND)
        ProbeResult.values().forEach { assertThat(it.title).isNotEmpty() }
    }
}
