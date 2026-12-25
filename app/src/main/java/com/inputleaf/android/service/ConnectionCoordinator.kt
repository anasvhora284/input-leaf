package com.inputleaf.android.service

import com.inputleaf.android.inject.MouseSpeed
import com.inputleaf.android.inject.PointerDevice
import com.inputleaf.android.inject.SlowMoves
import com.inputleaf.android.model.ConnectionState
import com.inputleaf.android.model.InputLeapEvent
import com.inputleaf.android.network.ConnectResult
import com.inputleaf.android.network.ConnectionTransportPolicy
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

sealed interface CoordinatorEventResult {
    data class Enter(val x: Int, val y: Int) : CoordinatorEventResult
    /** A clipboard grab or data chunk from the server, for the clipboard bridge. */
    data class Clipboard(val event: InputLeapEvent) : CoordinatorEventResult
    object Leave : CoordinatorEventResult
    object KeepAlive : CoordinatorEventResult
    object InfoAck : CoordinatorEventResult
    data class QueryInfo(val width: Int, val height: Int, val x: Int, val y: Int) : CoordinatorEventResult
    data class MouseMotion(val event: InputLeapEvent, val cursorX: Float, val cursorY: Float) : CoordinatorEventResult
    data class Input(val event: InputLeapEvent) : CoordinatorEventResult
    data class Disconnected(val retry: ConnectFailureAction.Retry?) : CoordinatorEventResult
    object Ignored : CoordinatorEventResult
}

data class ConnectAttemptPlan(
    val generation: Int,
    val initialDelayMs: Long,
)

sealed interface ConnectFailureAction {
    data class Retry(val delayMs: Long, val generation: Int) : ConnectFailureAction
    data class Terminal(val reason: ConnectResult.FailureReason, val detail: String?) : ConnectFailureAction
    object Ignore : ConnectFailureAction
}

sealed interface ScreenBoundsUpdatePlan {
    data class SendDinf(val width: Int, val height: Int, val x: Int, val y: Int) : ScreenBoundsUpdatePlan
    object None : ScreenBoundsUpdatePlan
}

/**
 * Pure domain coordinator for connection lifecycle, state transitions, retry backoff,
 * keepalive misses, coordinate clamping, and input event gating.
 *
 * Contains zero dependencies on Android framework classes (android.*) so all coordination
 * logic can be tested deterministically on the JVM.
 */
class ConnectionCoordinator(nowNs: () -> Long = System::nanoTime) {

    private val _state = MutableStateFlow<ConnectionState>(ConnectionState.Disconnected)
    val state: StateFlow<ConnectionState> = _state

    @Volatile private var connectGeneration: Int = 0
    val generation: Int get() = connectGeneration

    private var retryAttempt: Int = 0
    val currentRetryAttempt: Int get() = retryAttempt

    private var keepAliveMissed: Int = 0
    val currentKeepAliveMissed: Int get() = keepAliveMissed

    private var userInitiatedDisconnect: Boolean = false
    val isUserInitiatedDisconnect: Boolean get() = userInitiatedDisconnect

    private var infoAckPending: Boolean = false
    val isInfoAckPending: Boolean get() = infoAckPending

    private var pointerOnScreen: Boolean = false
    val isPointerOnScreen: Boolean get() = pointerOnScreen

    /** Sequence number of the most recent Enter; the client's clipboard replies use it. */
    var enterSeqNum: Int = 0
        private set
    var mouseEnabled: Boolean = true
    var keyboardEnabled: Boolean = true
    var pointerDevice: PointerDevice = PointerDevice.MOUSE
    /** The user's choice to keep the virtual keyboard and mouse for the whole session (#90). */
    var keepDevicesAttached: Boolean = false

    /**
     * Whether the virtual keyboard and mouse should exist now. Normally only while the
     * pointer is on this screen; with [keepDevicesAttached], for the whole session too, but
     * only for an injector that creates real devices ([createsDevices]): Accessibility mode
     * would otherwise keep its own keyboard switched in and hide the on-screen keyboard.
     */
    fun wantsInputDevices(createsDevices: Boolean): Boolean = when (state.value) {
        is ConnectionState.Active -> true
        is ConnectionState.Idle -> keepDevicesAttached && createsDevices
        else -> false
    }

    var screenWidth: Int = 0
        private set
    var screenHeight: Int = 0
        private set

    @Volatile private var mouseSpeed = MouseSpeed.default
    private val slowMoves = SlowMoves(nowNs)

    /** The screen size the server is told: the real one, resized by the mouse speed (#79). */
    val serverWidth: Int get() = MouseSpeed.serverSize(screenWidth, mouseSpeed)
    val serverHeight: Int get() = MouseSpeed.serverSize(screenHeight, mouseSpeed)
    private val serverMouseX get() = MouseSpeed.rescale(currentMouseX.toInt(), screenWidth, serverWidth)
    private val serverMouseY get() = MouseSpeed.rescale(currentMouseY.toInt(), screenHeight, serverHeight)

    var currentMouseX: Float = 0f
        private set
    var currentMouseY: Float = 0f
        private set

    private var activeServerIp: String? = null
    val serverIp: String? get() = activeServerIp

    private var activeScreenName: String? = null
    val screenName: String? get() = activeScreenName

    fun isCurrentGeneration(generation: Int): Boolean = generation == connectGeneration

    fun startConnect(
        serverIp: String,
        screenName: String,
        forceReconnect: Boolean = false,
    ): ConnectAttemptPlan {
        connectGeneration++
        userInitiatedDisconnect = false
        activeServerIp = serverIp
        activeScreenName = screenName
        _state.value = ConnectionState.Connecting(serverIp)
        val initialDelayMs = if (forceReconnect) 150L else 0L
        return ConnectAttemptPlan(
            generation = connectGeneration,
            initialDelayMs = initialDelayMs,
        )
    }

    fun onConnectOk(
        serverIp: String,
        screenName: String,
        generation: Int,
    ): Boolean {
        if (generation != connectGeneration) return false
        retryAttempt = 0
        keepAliveMissed = 0
        activeServerIp = serverIp
        activeScreenName = screenName
        _state.value = ConnectionState.Handshaking(serverIp)
        _state.value = ConnectionState.Idle(serverIp, screenName)
        return true
    }

    fun onConnectRejected(generation: Int): Boolean {
        if (generation != connectGeneration) return false
        _state.value = ConnectionState.Disconnected
        clearActiveSession()
        return true
    }

    fun onConnectFailed(
        reason: ConnectResult.FailureReason,
        detail: String?,
        policy: ConnectionTransportPolicy,
        generation: Int,
    ): ConnectFailureAction {
        if (generation != connectGeneration || userInitiatedDisconnect) {
            return ConnectFailureAction.Ignore
        }
        _state.value = ConnectionState.Disconnected
        return if (policy.shouldRetry(reason)) {
            val delayMs = RetryDelayCalculator.getDelay(retryAttempt)
            retryAttempt++
            ConnectFailureAction.Retry(delayMs, generation)
        } else {
            clearActiveSession()
            ConnectFailureAction.Terminal(reason, detail)
        }
    }

    private val acceptsMotion get() = mouseEnabled && !infoAckPending

    /**
     * Server positions to real pixels. Relative moves stay as sent: only games that capture the
     * mouse get them, and those have their own sensitivity.
     */
    private fun toScreen(event: InputLeapEvent): InputLeapEvent {
        fun x(v: Int) = MouseSpeed.rescale(v, serverWidth, screenWidth)
        fun y(v: Int) = MouseSpeed.rescale(v, serverHeight, screenHeight)
        return when (event) {
            is InputLeapEvent.Enter -> {
                slowMoves.reset(event.x, event.y)
                event.copy(x = x(event.x), y = y(event.y))
            }
            is InputLeapEvent.MouseMoveAbs ->
                // A move that handleEvent drops must not count: the pointer doesn't make it.
                if (slowMoves.enabled && acceptsMotion) {
                    val (sx, sy) = slowMoves.move(event.x, event.y, serverWidth, serverHeight, screenWidth, screenHeight)
                    InputLeapEvent.MouseMoveAbs(sx, sy)
                } else {
                    InputLeapEvent.MouseMoveAbs(x(event.x), y(event.y))
                }
            else -> event
        }
    }

    fun processEvent(
        event: InputLeapEvent,
        generation: Int,
        policy: ConnectionTransportPolicy = ConnectionTransportPolicy.AUTO,
    ): CoordinatorEventResult =
        if (generation != connectGeneration) CoordinatorEventResult.Ignored
        else handleEvent(toScreen(event), generation, policy)

    private fun handleEvent(
        event: InputLeapEvent,
        generation: Int,
        policy: ConnectionTransportPolicy,
    ): CoordinatorEventResult {
        return when (event) {
            is InputLeapEvent.Enter -> {
                pointerOnScreen = true
                keepAliveMissed = 0
                enterSeqNum = event.seqNum
                val current = _state.value
                if (current !is ConnectionState.Active) {
                    val ip = activeServerIp ?: (current as? ConnectionState.Idle)?.serverIp ?: ""
                    val name = activeScreenName ?: (current as? ConnectionState.Idle)?.serverName ?: ""
                    _state.value = ConnectionState.Active(ip, name)
                }
                CoordinatorEventResult.Enter(event.x, event.y)
            }
            is InputLeapEvent.Leave -> {
                CoordinatorEventResult.Leave
            }
            is InputLeapEvent.KeepAlive -> {
                keepAliveMissed = 0
                CoordinatorEventResult.KeepAlive
            }
            is InputLeapEvent.InfoAck -> {
                infoAckPending = false
                CoordinatorEventResult.InfoAck
            }
            is InputLeapEvent.QueryInfo -> {
                CoordinatorEventResult.QueryInfo(
                    width = serverWidth,
                    height = serverHeight,
                    x = serverMouseX,
                    y = serverMouseY,
                )
            }
            is InputLeapEvent.MouseMoveAbs -> {
                if (!acceptsMotion) return CoordinatorEventResult.Ignored
                keepAliveMissed = 0
                val clampedX = if (screenWidth > 0) event.x.toFloat().coerceIn(0f, screenWidth.toFloat()) else event.x.toFloat()
                val clampedY = if (screenHeight > 0) event.y.toFloat().coerceIn(0f, screenHeight.toFloat()) else event.y.toFloat()
                currentMouseX = clampedX
                currentMouseY = clampedY
                CoordinatorEventResult.MouseMotion(event, clampedX, clampedY)
            }
            is InputLeapEvent.MouseMoveRel -> {
                if (!acceptsMotion) return CoordinatorEventResult.Ignored
                keepAliveMissed = 0
                val newX = if (screenWidth > 0) (currentMouseX + event.dx).coerceIn(0f, screenWidth.toFloat()) else currentMouseX + event.dx
                val newY = if (screenHeight > 0) (currentMouseY + event.dy).coerceIn(0f, screenHeight.toFloat()) else currentMouseY + event.dy
                currentMouseX = newX
                currentMouseY = newY
                CoordinatorEventResult.MouseMotion(event, newX, newY)
            }
            is InputLeapEvent.MouseDown, is InputLeapEvent.MouseUp, is InputLeapEvent.MouseWheel -> {
                if (!mouseEnabled) return CoordinatorEventResult.Ignored
                keepAliveMissed = 0
                CoordinatorEventResult.Input(event)
            }
            is InputLeapEvent.KeyDown, is InputLeapEvent.KeyUp, is InputLeapEvent.KeyRepeat -> {
                if (!keyboardEnabled) return CoordinatorEventResult.Ignored
                keepAliveMissed = 0
                CoordinatorEventResult.Input(event)
            }
            is InputLeapEvent.ClipboardGrab, is InputLeapEvent.ClipboardData -> {
                keepAliveMissed = 0
                CoordinatorEventResult.Clipboard(event)
            }
            is InputLeapEvent.Unhandled -> {
                if (event.tag == "__DISCONNECTED__") {
                    if (userInitiatedDisconnect) return CoordinatorEventResult.Ignored
                    pointerOnScreen = false
                    _state.value = ConnectionState.Disconnected
                    val retry = if (policy.shouldRetry(ConnectResult.FailureReason.NETWORK)) {
                        val delayMs = RetryDelayCalculator.getDelay(retryAttempt)
                        retryAttempt++
                        ConnectFailureAction.Retry(delayMs, generation)
                    } else null
                    CoordinatorEventResult.Disconnected(retry)
                } else {
                    keepAliveMissed = 0
                    CoordinatorEventResult.Input(event)
                }
            }
            else -> {
                keepAliveMissed = 0
                CoordinatorEventResult.Input(event)
            }
        }
    }

    fun onLeaveDebounceExpired(generation: Int): Boolean {
        if (generation != connectGeneration) return false
        pointerOnScreen = false
        val current = _state.value
        if (current is ConnectionState.Active) {
            _state.value = ConnectionState.Idle(current.serverIp, current.serverName)
        }
        return true
    }

    fun onKeepAliveMiss(generation: Int): Boolean {
        if (generation != connectGeneration) return false
        keepAliveMissed++
        if (keepAliveMissed >= 4) {
            _state.value = ConnectionState.Disconnected
            pointerOnScreen = false
            return true
        }
        return false
    }

    fun updateScreenBounds(width: Int, height: Int): ScreenBoundsUpdatePlan {
        if (screenWidth == width && screenHeight == height) return ScreenBoundsUpdatePlan.None
        screenWidth = width
        screenHeight = height
        if (width > 0) currentMouseX = currentMouseX.coerceIn(0f, width.toFloat())
        if (height > 0) currentMouseY = currentMouseY.coerceIn(0f, height.toFloat())
        return sendDinfIfConnected()
    }

    fun setMouseSpeed(percent: Int): ScreenBoundsUpdatePlan {
        if (percent == mouseSpeed) return ScreenBoundsUpdatePlan.None
        mouseSpeed = percent
        return sendDinfIfConnected()
    }

    fun setSlowMoves(enabled: Boolean) {
        if (enabled) slowMoves.reset(serverMouseX, serverMouseY)
        slowMoves.enabled = enabled
    }

    private fun sendDinfIfConnected(): ScreenBoundsUpdatePlan {
        val connected = _state.value is ConnectionState.Idle || _state.value is ConnectionState.Active
        return if (connected) sendDinf() else ScreenBoundsUpdatePlan.None
    }

    /** The screen may have turned during the handshake, after the server was told [sentWidth] x [sentHeight]. */
    fun boundsPlanAfterHandshake(sentWidth: Int, sentHeight: Int): ScreenBoundsUpdatePlan =
        if (serverWidth == sentWidth && serverHeight == sentHeight) ScreenBoundsUpdatePlan.None else sendDinf()

    private fun sendDinf(): ScreenBoundsUpdatePlan {
        infoAckPending = true
        // The server continues from the position sent here.
        slowMoves.reset(serverMouseX, serverMouseY)
        return ScreenBoundsUpdatePlan.SendDinf(serverWidth, serverHeight, serverMouseX, serverMouseY)
    }

    fun clearActiveSession() {
        activeServerIp = null
        activeScreenName = null
    }

    fun setInitialCoordinates(x: Float, y: Float) {
        currentMouseX = if (screenWidth > 0) x.coerceIn(0f, screenWidth.toFloat()) else x
        currentMouseY = if (screenHeight > 0) y.coerceIn(0f, screenHeight.toFloat()) else y
    }

    fun disconnect(): Int {
        userInitiatedDisconnect = true
        infoAckPending = false
        pointerOnScreen = false
        clearActiveSession()
        connectGeneration++
        keepAliveMissed = 0
        _state.value = ConnectionState.Disconnected
        return connectGeneration
    }
}
