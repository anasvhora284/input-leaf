package com.inputleaf.android.network

import com.inputleaf.android.protocol.ProtocolConstants
import java.net.InetSocketAddress
import java.net.Socket

/** The "Keep reconnecting" wait: what to show, and the cheap probe that says the PC is back. */
object ReconnectWait {
    const val PROBE_INTERVAL_MS = 5_000L

    /** Time for a just-started hotspot or Wi-Fi to get its address before it is re-checked. */
    const val SETTLE_MS = 1_000L

    fun text(serverLabel: String, networkUp: Boolean): String =
        if (networkUp) "Waiting for $serverLabel…" else "Paused: no Wi-Fi or hotspot"

    /** One TCP connect: true when something accepts on [host]:[port] within [timeoutMs]. */
    fun isReachable(
        host: String,
        port: Int = ProtocolConstants.DEFAULT_PORT,
        timeoutMs: Int = 700,
    ): Boolean = try {
        Socket().use { it.connect(InetSocketAddress(host, port), timeoutMs) }
        true
    } catch (_: Exception) {
        false
    }
}
