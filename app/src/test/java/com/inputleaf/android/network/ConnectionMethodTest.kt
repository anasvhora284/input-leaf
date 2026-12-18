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
        assertThat(ConnectionProbe.hint(ConnectionMethod.USB, ProbeResult.REFUSED)).contains(ConnectionProbe.USB_COMMAND)
        assertThat(ConnectionProbe.steps(ConnectionMethod.USB).mapNotNull { it.command }).containsExactly(ConnectionProbe.USB_COMMAND)
        ProbeResult.values().forEach { assertThat(it.title).isNotEmpty() }
    }
}
