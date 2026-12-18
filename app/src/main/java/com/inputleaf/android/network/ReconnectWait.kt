package com.inputleaf.android.network

import com.inputleaf.android.protocol.ProtocolConstants

/** The "Keep reconnecting" wait: what to show, and the cheap probe that says the PC is back. */
object ReconnectWait {
    const val PROBE_INTERVAL_MS = 5_000L

    /** Time for a just-started hotspot or Wi-Fi to get its address before it is re-checked. */
    const val SETTLE_MS = 1_000L

    fun text(serverLabel: String, networkUp: Boolean): String =
        if (networkUp) "Waiting for $serverLabel…" else "Paused: no Wi-Fi, hotspot or tunnel"

    /**
     * True for a server reached over USB (`adb reverse` gives 127.0.0.1) or a tunnel
     * (Tailscale 100.64.0.0/10 or a `.ts.net` name). Those need no Wi-Fi address, so
     * the wait must not report "paused" just because the phone has none.
     */
    /** Whether the wait can probe [host] now: tunnel and USB hosts don't need a local Wi-Fi address. */
    fun networkUp(host: String, hasLocalAddress: () -> Boolean): Boolean =
        isTunnelOrUsbHost(host) || hasLocalAddress()

    fun isTunnelOrUsbHost(host: String): Boolean {
        val h = host.trim().lowercase()
        if (h == "localhost" || h.endsWith(".ts.net")) return true
        val p = h.split('.').map { it.toIntOrNull() ?: return false }
        if (p.size != 4) return false
        return p[0] == 127 || (p[0] == 100 && p[1] in 64..127)
    }

    /** True when a server really answers on [host]:[port]; see [ConnectionProbe.check]. */
    fun isReachable(
        host: String,
        port: Int = ProtocolConstants.DEFAULT_PORT,
        timeoutMs: Int = 700,
    ): Boolean = ConnectionProbe.check(host, port, timeoutMs) == null
}
