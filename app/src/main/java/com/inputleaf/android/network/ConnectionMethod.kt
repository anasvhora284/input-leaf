package com.inputleaf.android.network

import com.inputleaf.android.protocol.ProtocolConstants
import java.io.EOFException
import java.net.ConnectException
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.UnknownHostException

/** How the phone reaches the PC; picked in Add Server and shown on saved servers. */
enum class ConnectionMethod(val label: String, val title: String, val tagline: String) {
    WIFI("Wi-Fi", "Same Wi-Fi", "Phone and PC on the same Wi-Fi or hotspot"),
    TUNNEL("Tunnel", "Tailscale or VPN", "From anywhere, over Tailscale, ZeroTier or WireGuard"),
    USB("USB", "USB cable", "No network needed, through adb on the PC"),
    ;

    companion object {
        fun of(host: String): ConnectionMethod {
            val h = host.trim().lowercase()
            return when {
                h == "localhost" || h.startsWith("127.") -> USB
                ReconnectWait.isTunnelOrUsbHost(h) -> TUNNEL
                else -> WIFI
            }
        }
    }
}

enum class ProbeResult(val title: String) {
    OK("Server answered"),
    REFUSED("Connection refused"),
    TIMED_OUT("No answer"),
    UNRESOLVED("Name not found"),
    OTHER("Couldn't connect"),
}

/** One setup step; [command] is shown as copyable code. */
data class SetupStep(val text: String, val command: String? = null)

/** "Test connection" in Add Server: one TCP connect, explained in plain words. */
object ConnectionProbe {
    const val USB_COMMAND = "adb reverse tcp:24800 tcp:24800"

    /** An IPv4 address or a host name; IPv6 literals aren't supported. */
    fun isValidAddress(address: String): Boolean {
        val a = address.trim()
        if (a.isEmpty()) return false
        val parts = a.split(".")
        if (parts.size == 4 && parts.all { it.toIntOrNull() in 0..255 }) return true
        return a.matches(Regex("^[a-zA-Z0-9.-]+$")) && !a.all { it.isDigit() || it == '.' }
    }

    fun classify(error: Throwable?): ProbeResult = when {
        error == null -> ProbeResult.OK
        error is SocketTimeoutException -> ProbeResult.TIMED_OUT
        error is UnknownHostException -> ProbeResult.UNRESOLVED
        error is ConnectException && error.message?.contains("refused", ignoreCase = true) == true -> ProbeResult.REFUSED
        error is EOFException -> ProbeResult.REFUSED
        else -> ProbeResult.OTHER
    }

    fun probe(host: String, port: Int = ProtocolConstants.DEFAULT_PORT, timeoutMs: Int = 2500): ProbeResult =
        classify(check(host, port, timeoutMs))

    /**
     * Connects, then listens for [settleMs]: a server sends its hello (plain) or waits for
     * ours (TLS), but a relay with nothing behind it hangs up at once. `adb reverse` is such
     * a relay: the phone end accepts even while the PC server is down. Null when a server
     * answered, else the error.
     */
    fun check(host: String, port: Int, timeoutMs: Int, settleMs: Int = 400): Throwable? = runCatching {
        Socket().use { socket ->
            socket.connect(InetSocketAddress(host.trim(), port), timeoutMs)
            socket.soTimeout = settleMs
            val first = try {
                socket.getInputStream().read()
            } catch (_: SocketTimeoutException) {
                0 // Still open and quiet: a TLS server waiting for our hello.
            }
            if (first == -1) throw EOFException("Closed right after connecting")
        }
    }.exceptionOrNull()

    fun hint(method: ConnectionMethod, result: ProbeResult): String = when (result) {
        ProbeResult.OK -> "The server answered. Tap Save & connect."
        ProbeResult.UNRESOLVED -> "Can't find that name. Check the spelling, or use the IP address."
        ProbeResult.REFUSED -> when (method) {
            ConnectionMethod.USB -> "Nothing answered. Run  $USB_COMMAND  on the PC and make sure the server is running."
            else -> "The PC refused the connection. Is the server running and listening on port 24800?"
        }
        ProbeResult.TIMED_OUT -> when (method) {
            ConnectionMethod.TUNNEL ->
                "No answer. Is Tailscale or your VPN on? If it only covers selected apps, add Input Leaf to its list."
            ConnectionMethod.USB -> "No answer. Check the cable and USB debugging, then run  $USB_COMMAND  on the PC."
            ConnectionMethod.WIFI ->
                "No answer. Is the phone on the same network as the PC, and is a firewall blocking port 24800?"
        }
        ProbeResult.OTHER -> "Couldn't connect. Check the address and your network."
    }

    fun steps(method: ConnectionMethod): List<SetupStep> = when (method) {
        ConnectionMethod.WIFI -> listOf(
            SetupStep("Start the server on the PC: Deskflow, Input Leap, Barrier or Synergy."),
            SetupStep("Enter the PC's IP address or name, like 192.168.1.20."),
        )
        ConnectionMethod.TUNNEL -> listOf(
            SetupStep("Install Tailscale (or ZeroTier / WireGuard) on the phone and the PC, on the same network."),
            SetupStep("If Tailscale only covers selected apps, add Input Leaf to that list."),
            SetupStep("Enter the PC's tunnel address, like 100.x.y.z or pc.tailnet.ts.net."),
        )
        ConnectionMethod.USB -> listOf(
            SetupStep("Turn on USB debugging and plug the phone into the PC."),
            SetupStep("Run this on the PC. Run it again after replugging.", USB_COMMAND),
            SetupStep("Keep the address 127.0.0.1."),
        )
    }
}
