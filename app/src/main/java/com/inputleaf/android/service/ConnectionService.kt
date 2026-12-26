package com.inputleaf.android.service

import android.app.Service
import android.content.ClipboardManager
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Point
import android.graphics.Rect
import android.content.pm.ServiceInfo
import android.content.BroadcastReceiver
import android.content.Context
import android.content.IntentFilter
import android.database.ContentObserver
import android.hardware.display.DisplayManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.Uri
import android.os.Binder
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.util.Log
import android.view.Display
import android.view.WindowManager
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.inputleaf.android.clipboard.ClipboardReceiver
import com.inputleaf.android.clipboard.ClipboardSync
import com.inputleaf.android.clipboard.DeviceClipboard
import com.inputleaf.android.inject.AccessibilityInputService
import com.inputleaf.android.inject.NativePointerState
import com.inputleaf.android.inject.PointerDevice
import com.inputleaf.android.inject.ScrollSpeed
import com.inputleaf.android.model.ConnectionState
import com.inputleaf.android.model.InputLeapEvent
import com.inputleaf.android.network.ConnectResult
import com.inputleaf.android.network.ConnectionTransportPolicy
import com.inputleaf.android.network.InputLeapConnection
import com.inputleaf.android.network.NetworkUtils
import com.inputleaf.android.network.ReconnectWait
import com.inputleaf.android.network.ServerTransport
import com.inputleaf.android.network.TlsFingerprintManager
import com.inputleaf.android.privilege.PrivilegeKind
import com.inputleaf.android.privilege.PrivilegedInjectorFactory
import com.inputleaf.android.shizuku.ShizukuInputInjector
import com.inputleaf.android.storage.AppPreferences
import com.inputleaf.android.storage.ClientCertificateStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import rikka.shizuku.Shizuku
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

private const val TAG = "ConnectionService"
private const val KEEPALIVE_POLL_MS = 5_000L
private const val LEAVE_DEBOUNCE_MS = 300L
// How long the cursor must stay away before the HID mouse is actually destroyed.
private const val HID_MOUSE_IDLE_DETACH_MS = 30_000L
// Android moves the pointer to a new monitor a moment after announcing the monitor.
private const val DISPLAY_SETTLE_MS = 500L

class ConnectionService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val coordinator = ConnectionCoordinator()
    private var connection: InputLeapConnection? = null
    private var injector: com.inputleaf.android.inject.InputInjector? = null
    private var keepAliveJob: Job? = null
    private var connectJob: Job? = null
    private var eventLoopJob: Job? = null
    private var retryJob: Job? = null

    /** The server "Keep reconnecting" is holding on to; null when the switch was off at connect time. */
    private class ReconnectSession(val ip: String, val label: String, val screenName: String)
    private var session: ReconnectSession? = null
    /** The server last connected to, so switching "Keep reconnecting" on mid-session takes effect at once. */
    private var lastConnected: ReconnectSession? = null
    private var waitJob: Job? = null
    private var waitText: String? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private var tetherReceiver: BroadcastReceiver? = null
    private var activePolicy = ConnectionTransportPolicy.AUTO
    private var cursorOverlayEnabled = false
    private val clipboardSync = ClipboardSync { Log.w(TAG, it) }
    private val deviceClipboard by lazy {
        DeviceClipboard(
            this, writeAsShell = { text, uri, mime -> injector?.writeClipboard(text, uri, mime) ?: false }, onRejected = { Log.w(TAG, it) },
        ) {
            lastAppClipTimestamp = getSystemService(ClipboardManager::class.java)
                ?.primaryClipDescription?.timestamp ?: lastAppClipTimestamp
            Log.i(TAG, "Server clipboard applied")
        }
    }
    private val clipboardReceiver by lazy {
        ClipboardReceiver(
            scope, clipboardSync, coordinator::isCurrentGeneration, deviceClipboard::apply,
            { Log.w(TAG, "Could not apply server clipboard", it) },
        )
    }
    @Volatile private var lastAppClipTimestamp = Long.MIN_VALUE
    @Volatile private var scrollSpeedPercent = ScrollSpeed.default
    @Volatile private var pointerAids = PointerAids()
    private var shizukuRecoveryJob: Job? = null
    @Volatile private var leaveDebounceJob: Job? = null
    @Volatile private var hidMouseIdleJob: Job? = null
    private val hidKeyboardGate = HidAttachmentController()
    private val hidMouseGate = HidAttachmentController()
    private lateinit var prefs: AppPreferences

    private val pointerSpeedObserver = object : ContentObserver(Handler(Looper.getMainLooper())) {
        override fun onChange(selfChange: Boolean) {
            applyPointerSpeedFromSettings()
        }

        override fun onChange(selfChange: Boolean, uri: Uri?) {
            applyPointerSpeedFromSettings()
        }
    }

    /** The display the mouse pointer is on: a plugged-in monitor, or the phone (#112). */
    @Volatile private var pointerDisplayId = Display.DEFAULT_DISPLAY
    private var pointerDisplayJob: Job? = null

    /** One at a time, so the server is left with the newest screen size. */
    private val boundsDispatcher = Dispatchers.IO.limitedParallelism(1)

    /** One at a time: an overtaken reattach would put the pointer back where it was. */
    private val reattachDispatcher = Dispatchers.IO.limitedParallelism(1)

    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) = onDisplayEvent(displayId)
        override fun onDisplayRemoved(displayId: Int) = onDisplayEvent(displayId)
        override fun onDisplayChanged(displayId: Int) = onDisplayEvent(displayId)

        // The phone's own changes (refresh rate, rotation) arrive often; onConfigurationChanged has those.
        private fun onDisplayEvent(displayId: Int) {
            if (displayId != Display.DEFAULT_DISPLAY) refreshPointerDisplay()
        }
    }

    private val shizukuBinderReceivedListener = Shizuku.OnBinderReceivedListener {
        Log.i(TAG, "Shizuku binder received in ConnectionService")
        handleShizukuRestarted()
    }

    private val shizukuBinderDeadListener = Shizuku.OnBinderDeadListener {
        Log.w(TAG, "Shizuku binder died in ConnectionService")
        handleShizukuDied()
    }

    val state: StateFlow<ConnectionState> get() = coordinator.state

    inner class LocalBinder : Binder() { fun getService() = this@ConnectionService }
    override fun onBind(intent: Intent): IBinder = LocalBinder()

    override fun onCreate() {
        super.onCreate()
        prefs = AppPreferences(this)
        scope.launch {
            prefs.keepReconnecting.collect { on ->
                if (on) {
                    if (session == null && connection != null) session = lastConnected
                } else if (session != null) {
                    // Switched off: a drop now just ends, and a wait already running stops.
                    session = null
                    if (waitJob != null) {
                        stopWaiting()
                        dismissNotification()
                    }
                }
            }
        }
        scope.launch(Dispatchers.IO) {
            try {
                deviceClipboard.clearUnusedImages()
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                Log.w(TAG, "Could not clean old clipboard images", error)
            }
        }
        NotificationHelper.createChannel(this)
        observeState()

        try {
            Shizuku.addBinderReceivedListener(shizukuBinderReceivedListener)
            Shizuku.addBinderDeadListener(shizukuBinderDeadListener)
        } catch (e: Throwable) {
            Log.w(TAG, "Failed to register Shizuku binder listeners", e)
        }

        val bounds = getScreenBounds()
        coordinator.updateScreenBounds(bounds.width(), bounds.height())

        scope.launch {
            cursorOverlayEnabled = prefs.showCursor.first()
            Log.d(TAG, "Cursor overlay initial value: $cursorOverlayEnabled")
            prefs.showCursor.collect { enabled ->
                cursorOverlayEnabled = enabled
                Log.d(TAG, "Cursor overlay enabled changed: $enabled")
                applyCursorOverlay()
            }
        }

        scope.launch {
            coordinator.mouseEnabled = prefs.mouseEnabled.first()
            prefs.mouseEnabled.collect { enabled ->
                coordinator.mouseEnabled = enabled
                applyCursorOverlay()
                setHidMouseAttached(enabled && wantsInputDevices())
            }
        }

        scope.launch {
            coordinator.keyboardEnabled = prefs.keyboardEnabled.first()
            prefs.keyboardEnabled.collect { enabled ->
                coordinator.keyboardEnabled = enabled
                setHidKeyboardAttached(enabled && wantsInputDevices())
            }
        }

        scope.launch {
            prefs.keepDevicesAttached.collect { keep ->
                coordinator.keepDevicesAttached = keep
                applyInputDevices()
            }
        }

        scope.launch {
            prefs.scrollSpeed.collect { percent ->
                scrollSpeedPercent = percent
                injector?.setScrollSpeed(percent)
            }
        }

        scope.launch {
            prefs.mouseSpeed.collect { sendBounds(coordinator.setMouseSpeed(it)) }
        }

        scope.launch {
            prefs.pointerAids.collect { aids ->
                coordinator.setSlowMoves(aids.slowMoves)
                pointerAids = aids
                applyCursorOverlay()
            }
        }

        scope.launch {
            prefs.pointerDevice.collect { device ->
                coordinator.pointerDevice = device
                injector?.setPointerDevice(device)
                refreshPointerDisplay()
            }
        }

        if (canShowCursor()) {
            startService(Intent(this, CursorOverlayService::class.java))
        }

        registerPointerSpeedObserver()
        getSystemService(DisplayManager::class.java)
            .registerDisplayListener(displayListener, Handler(Looper.getMainLooper()))
    }

    private fun registerPointerSpeedObserver() {
        contentResolver.registerContentObserver(
            Settings.System.getUriFor(SETTINGS_POINTER_SPEED_KEY),
            false,
            pointerSpeedObserver,
        )
        applyPointerSpeedFromSettings()
    }

    private fun unregisterPointerSpeedObserver() {
        contentResolver.unregisterContentObserver(pointerSpeedObserver)
    }

    private fun applyPointerSpeedFromSettings() {
        val speed = readPointerSpeed()
        injector?.updatePointerSpeed(speed)
        Log.d(TAG, "Pointer speed updated to $speed")
    }

    /**
     * Set once the user disconnects, until the next connect. The state watcher below runs
     * after [disconnect] has removed the notification and would post it again, leaving a
     * stale "Disconnect" notification with nothing connected.
     */
    @Volatile private var stopping = false

    private fun observeState() = scope.launch {
        coordinator.state.collect { state ->
            if (stopping) return@collect
            notifyState(state)
        }
    }

    private fun notifyState(state: ConnectionState = coordinator.state.value) {
        if (stopping) return
        getSystemService(android.app.NotificationManager::class.java)
            .notify(NOTIF_ID, NotificationHelper.build(this, state, waitText))
    }

    var onFingerprintConfirmationRequired: (suspend (ip: String, fp: String, oldFp: String?) -> Boolean)? = null
    var onConnectionRejected: (() -> Unit)? = null
    var onConnectionFailed: ((reason: ConnectResult.FailureReason, detail: String?) -> Unit)? = null

    fun connect(serverIp: String, screenName: String, force: Boolean = false) {
        val currentState = coordinator.state.value
        if (!force) {
            if (currentState is ConnectionState.Connecting && currentState.serverIp == serverIp) return
            if (currentState is ConnectionState.Handshaking && currentState.serverIp == serverIp) return
            if (currentState is ConnectionState.Idle && currentState.serverIp == serverIp) return
            if (currentState is ConnectionState.Active && currentState.serverIp == serverIp) return
        }

        if (session?.ip != serverIp) session = null
        stopWaiting()
        stopping = false
        // Only bound, the service would be destroyed with the app's UI (swiping it away
        // from Recents). Starting it keeps the connection alive until Disconnect.
        runCatching {
            ContextCompat.startForegroundService(this, Intent(this, ConnectionService::class.java))
        }.onFailure { error ->
            Log.w(TAG, "Failed to start the service: ${error.message}", error)
        }
        val plan = coordinator.startConnect(serverIp, screenName, forceReconnect = force)
        cancelPendingJobs(keepConnection = false)
        clipboardSync.beginSession(serverIp)
        connection?.close()
        connection = null

        connectJob = scope.launch {
            if (plan.initialDelayMs > 0) {
                delay(plan.initialDelayMs)
            }
            performConnect(serverIp, screenName, plan.generation)
        }
    }

    fun reconnect(serverIp: String, screenName: String) {
        connect(serverIp, screenName, force = true)
    }

    private suspend fun performConnect(serverIp: String, screenName: String, generation: Int) {
        if (!coordinator.isCurrentGeneration(generation)) return
        try {
            runCatching {
                ServiceCompat.startForeground(
                    this@ConnectionService,
                    NOTIF_ID,
                    NotificationHelper.build(this@ConnectionService, coordinator.state.value),
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
                    } else {
                        0
                    },
                )
            }.onFailure { error ->
                Log.w(TAG, "Failed to start foreground service: ${error.message}", error)
            }

            val storedFp = prefs.fingerprintFor(serverIp).first()
            activePolicy = prefs.connectionTransportPolicy.first()
            val clientCertificate =
                if (activePolicy == ConnectionTransportPolicy.PLAIN_ONLY) {
                    null
                } else {
                    runCatching {
                        val store = ClientCertificateStore(this@ConnectionService)
                        store.ensureGenerated()
                        store.load()
                    }.onFailure { error ->
                        Log.w(TAG, "Failed to load client certificate", error)
                    }.getOrNull()
                }
            val cachedTransport =
                if (activePolicy == ConnectionTransportPolicy.AUTO) {
                    prefs.transportFor(serverIp).first()?.let { mode ->
                        when (mode.lowercase()) {
                            "tls" -> ServerTransport.TLS
                            "plain" -> ServerTransport.PLAIN
                            else -> null
                        }
                    }
                } else {
                    null
                }

            val conn = InputLeapConnection(
                ip = serverIp,
                preferredTransport = cachedTransport,
                pinnedFingerprint = storedFp,
                transportPolicy = activePolicy,
                clientCertificate = clientCertificate,
            ) { cert ->
                val newFp = TlsFingerprintManager.fingerprintOf(cert)
                val trusted = when {
                    storedFp == null -> {
                        onFingerprintConfirmationRequired?.invoke(serverIp, newFp, null) ?: false
                    }
                    storedFp == newFp -> true
                    else -> {
                        onFingerprintConfirmationRequired?.invoke(serverIp, newFp, storedFp) ?: false
                    }
                }
                if (trusted) prefs.saveFingerprint(serverIp, newFp)
                trusted
            }

            val bounds = getScreenBounds()
            coordinator.updateScreenBounds(bounds.width(), bounds.height())
            injector?.updateScreenSize(bounds.width(), bounds.height())
            val sentWidth = coordinator.serverWidth
            val sentHeight = coordinator.serverHeight
            val result = try {
                conn.connect(
                    screenName = screenName,
                    screenWidth = sentWidth,
                    screenHeight = sentHeight,
                )
            } finally {
                clientCertificate?.clear()
            }
            if (!coordinator.isCurrentGeneration(generation)) {
                conn.close()
                return
            }

            when (result) {
                is ConnectResult.Ok -> {
                    connection = conn
                    injector?.onNewConnection()
                    if (result.banner.name.isNotBlank()) {
                        prefs.saveServerName(serverIp, result.banner.name)
                    }
                    prefs.saveTransport(serverIp, result.transport.name.lowercase())
                    coordinator.onConnectOk(serverIp, screenName, generation)
                    lastConnected = ReconnectSession(serverIp, result.banner.name.ifBlank { serverIp }, screenName)
                    session = if (prefs.keepReconnecting.first()) lastConnected else null
                    // With "keep attached", the devices exist before the first Enter.
                    applyInputDevices()
                    conn.clearHandshakeTimeout()
                    sendBounds(coordinator.boundsPlanAfterHandshake(sentWidth, sentHeight))
                    startEventLoop(conn, serverIp, screenName, generation)
                    startKeepAliveMonitor(conn, generation)
                }
                is ConnectResult.RejectedByUser -> {
                    conn.close()
                    coordinator.onConnectRejected(generation)
                    // Declined by the user: waiting would only ask again every few seconds.
                    session = null
                    dismissNotification()
                    onConnectionRejected?.invoke()
                }
                is ConnectResult.Failed -> {
                    conn.close()
                    val action = coordinator.onConnectFailed(result.reason, result.detail, activePolicy, generation)
                    when (action) {
                        is ConnectFailureAction.Retry -> {
                            prefs.clearTransport(serverIp)
                            scheduleRetry(serverIp, screenName, action.delayMs, action.generation)
                        }
                        is ConnectFailureAction.Terminal -> {
                            // Retrying can't fix a terminal failure, so stop instead of waiting.
                            session = null
                            dismissNotification()
                            onConnectionFailed?.invoke(action.reason, action.detail)
                        }
                        ConnectFailureAction.Ignore -> Unit
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (!coordinator.isCurrentGeneration(generation)) return
            Log.w(TAG, "Connection to $serverIp failed: ${e.javaClass.simpleName}: ${e.message}", e)
            val action = coordinator.onConnectFailed(ConnectResult.FailureReason.NETWORK, e.message, activePolicy, generation)
            when (action) {
                is ConnectFailureAction.Retry -> {
                    scheduleRetry(serverIp, screenName, action.delayMs, action.generation)
                }
                is ConnectFailureAction.Terminal -> {
                    session = null
                    dismissNotification()
                    onConnectionFailed?.invoke(action.reason, action.detail)
                }
                ConnectFailureAction.Ignore -> Unit
            }
        }
    }

    private fun startEventLoop(
        conn: InputLeapConnection,
        ip: String,
        screenName: String,
        generation: Int,
    ) {
        eventLoopJob?.cancel()
        eventLoopJob = scope.launch(Dispatchers.IO) {
            conn.events.collect { event ->
                if (!coordinator.isCurrentGeneration(generation)) return@collect
                when (val result = coordinator.processEvent(event, generation, activePolicy)) {
                    is CoordinatorEventResult.Enter -> {
                        cancelLeaveDebounce()
                        Log.i(TAG, "Enter ${result.x},${result.y}")
                        injector?.updatePointerSpeed(readPointerSpeed())
                        injector?.onHidMouseEnter(result.x, result.y)
                        setHidKeyboardAttached(coordinator.keyboardEnabled)
                        setHidMouseAttached(coordinator.mouseEnabled)
                        applyCursorOverlay()
                        // The pointer can change screens without a display event.
                        scope.launch { if (hasMonitor()) refreshPointerDisplay() }
                    }
                    is CoordinatorEventResult.Leave -> {
                        injector?.onHidMouseLeave()
                        scheduleLeave(generation)
                        sendClipboardOnLeave(conn)
                    }
                    is CoordinatorEventResult.Clipboard -> {
                        clipboardReceiver.accept(result.event, generation)
                    }
                    is CoordinatorEventResult.KeepAlive -> {
                        conn.sendKeepAlive()
                    }
                    is CoordinatorEventResult.InfoAck -> Unit
                    is CoordinatorEventResult.QueryInfo -> {
                        connection?.sendDataInfo(
                            result.width,
                            result.height,
                            result.x,
                            result.y,
                        )
                    }
                    is CoordinatorEventResult.MouseMotion -> {
                        updateCursorPosition(result.cursorX, result.cursorY)
                        dispatchInput(result.event)
                    }
                    is CoordinatorEventResult.Input -> {
                        dispatchInput(result.event)
                    }
                    is CoordinatorEventResult.Disconnected -> {
                        clipboardReceiver.reset()
                        cancelLeaveDebounce()
                        applyCursorOverlay()
                        setHidKeyboardAttached(false)
                        setHidMouseAttached(false)
                        if (result.retry != null) {
                            scheduleRetry(ip, screenName, result.retry.delayMs, result.retry.generation)
                        } else {
                            endOrWait()
                        }
                    }
                    CoordinatorEventResult.Ignored -> Unit
                }
            }
        }
    }

    fun setCursorOverlayEnabled(enabled: Boolean) {
        cursorOverlayEnabled = enabled
        applyCursorOverlay()
    }

    private fun applyCursorOverlay() {
        val inj = injector
        val show = CursorOverlayPolicy.shouldShowOverlay(
            cursorSettingEnabled = cursorOverlayEnabled,
            onScreen = coordinator.isPointerOnScreen,
            mouseEnabled = coordinator.mouseEnabled,
            native = inj?.nativePointerState() ?: NativePointerState.NONE,
            expectsNativePointer = inj?.expectsNativePointer() == true,
        )
        Log.i(
            TAG,
            "Cursor overlay show=$show native=${inj?.nativePointerState()} " +
                "expectsNative=${inj?.expectsNativePointer() == true} onScreen=${coordinator.isPointerOnScreen}",
        )
        val aidsOnly = !show && CursorOverlayPolicy.shouldShowAidsOnly(
            aids = pointerAids,
            onScreen = coordinator.isPointerOnScreen,
            mouseEnabled = coordinator.mouseEnabled,
            native = inj?.nativePointerState() ?: NativePointerState.NONE,
            onPhoneDisplay = pointerDisplayId == Display.DEFAULT_DISPLAY,
        )
        if (show || aidsOnly) {
            showCursorOverlay(arrow = show)
        } else {
            hideCursorOverlay()
        }
    }

    private fun showCursorOverlay(arrow: Boolean) {
        if (!canShowCursor()) {
            Log.w(TAG, "Cannot show cursor — no overlay permission and accessibility is off")
            return
        }
        // The permission may have been granted after this service started.
        if (!CursorOverlayService.isRunning()) startService(Intent(this, CursorOverlayService::class.java))
        CursorOverlayService.show(arrow)
    }

    private fun canShowCursor(): Boolean =
        Settings.canDrawOverlays(this) ||
            AccessibilityInputService.isServiceRunning() ||
            isAccessibilityEnabled()

    private fun isAccessibilityEnabled(): Boolean {
        val enabled = Settings.Secure.getString(
            contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
        ) ?: return false
        val component = android.content.ComponentName(this, AccessibilityInputService::class.java)
        return enabled.contains(component.flattenToShortString()) ||
            enabled.contains(component.flattenToString())
    }

    private fun hideCursorOverlay() {
        CursorOverlayService.hide()
    }

    private fun cancelLeaveDebounce() {
        leaveDebounceJob?.cancel()
        leaveDebounceJob = null
        hidMouseIdleJob?.cancel()
        hidMouseIdleJob = null
    }

    /** Sends the device clipboard to the server if it changed while the cursor was here (#56). */
    private fun sendClipboardOnLeave(conn: InputLeapConnection) {
        // A server clip still being written (the root helper takes a moment) would make this
        // read the old clip and send it back over what was just copied on the PC.
        if (deviceClipboard.applying) return
        val text = injector?.readClipboardTextIfChanged() ?: readAppClipboardIfChanged()
        val toSend = clipboardSync.onLeave(text) ?: return
        runCatching { conn.sendClipboard(coordinator.enterSeqNum, toSend) }
            .onSuccess { Log.i(TAG, "Sent clipboard to server (${toSend.length} chars)") }
            .onFailure { Log.w(TAG, "Clipboard send failed", it) }
    }

    /**
     * The app's own read. Android 10+ allows it only while Input Leaf's keyboard is the
     * default IME (Accessibility mode) or the app is in front, and returns nothing otherwise.
     * The timestamp check avoids re-reading, which Android 12+ announces with a notice.
     */
    private fun readAppClipboardIfChanged(): String? = runCatching {
        val manager = getSystemService(ClipboardManager::class.java) ?: return null
        val stamp = manager.primaryClipDescription?.timestamp ?: return null
        if (stamp == lastAppClipTimestamp) return null
        lastAppClipTimestamp = stamp
        manager.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.text?.toString()
    }.getOrNull()

    private fun scheduleLeave(generation: Int) {
        leaveDebounceJob?.cancel()
        leaveDebounceJob = scope.launch {
            delay(LEAVE_DEBOUNCE_MS)
            if (!coordinator.onLeaveDebounceExpired(generation)) return@launch
            Log.i(TAG, "Leave")
            applyCursorOverlay()
            if (wantsInputDevices()) {
                // "Keep attached" (#90): the devices stay, so let go of anything held.
                scope.launch(Dispatchers.IO) { injector?.releaseHeldInput() }
            } else {
                // The keyboard must go: while it is registered Android believes a physical
                // keyboard is attached and keeps the soft keyboard suppressed.
                setHidKeyboardAttached(false)
                scheduleHidMouseIdleDetach(generation)
            }
            leaveDebounceJob = null
        }
    }

    /**
     * Keep the HID mouse registered across a Leave.
     *
     * Destroying it means the next Enter creates a new device, and AOSP seeds a new
     * pointer at display centre. Warping away from that seed is a race against AOSP's
     * own asynchronous initialisation, and one that cannot be won reliably -- there is
     * no signal for "the seed has landed". Keeping the device sidesteps the race
     * entirely: the pointer does not move while the cursor is away, so the position
     * model stays true and Enter becomes an ordinary delta.
     *
     * The device is still dropped once the cursor has been away long enough that a
     * parked pointer is more annoying than paying for a re-create.
     */
    private fun scheduleHidMouseIdleDetach(generation: Int) {
        hidMouseIdleJob?.cancel()
        hidMouseIdleJob = scope.launch {
            delay(HID_MOUSE_IDLE_DETACH_MS)
            if (!coordinator.isCurrentGeneration(generation) || wantsInputDevices()) return@launch
            Log.i(TAG, "HID mouse idle ${HID_MOUSE_IDLE_DETACH_MS}ms; detaching")
            setHidMouseAttached(false)
            hidMouseIdleJob = null
        }
    }

    private fun wantsInputDevices(): Boolean =
        coordinator.wantsInputDevices(createsDevices = injector?.privilegeKind()?.let { it != PrivilegeKind.NONE } ?: false)

    /** Attach or detach both devices to match [wantsInputDevices], e.g. after the setting changes. */
    private fun applyInputDevices() {
        val wanted = wantsInputDevices()
        setHidKeyboardAttached(coordinator.keyboardEnabled && wanted)
        setHidMouseAttached(coordinator.mouseEnabled && wanted)
    }

    private fun setHidKeyboardAttached(attached: Boolean) {
        hidKeyboardGate.setWanted(attached)
        scope.launch(Dispatchers.IO) {
            hidKeyboardGate.applyLatest { wanted ->
                injector?.setHidKeyboardAttached(wanted)
            }
        }
    }

    private fun setHidMouseAttached(attached: Boolean) {
        hidMouseGate.setWanted(attached)
        scope.launch(Dispatchers.IO) {
            hidMouseGate.applyLatest { wanted ->
                injector?.setHidMouseAttached(wanted)
            }
        }
    }

    private fun updateCursorPosition(x: Float, y: Float) {
        if (!cursorOverlayEnabled && !pointerAids.drawn) return
        CursorOverlayService.updatePosition(x, y)
    }

    /** The privileged injector's recent logs, or null without Shizuku/root. */
    fun injectorLogs(): String? =
        (injector as? ShizukuInputInjector)?.readInjectorLogs(com.inputleaf.android.util.DebugLogs.MAX_LINES)

    fun setInjector(injector: com.inputleaf.android.inject.InputInjector) {
        val previous = this.injector
        if (previous != null && previous != injector) {
            previous.setOnNativePointerStateChanged(null)
            if (previous is ShizukuInputInjector) {
                previous.onServiceDisconnectedCallback = null
                previous.disconnect(stopService = !sharesPrivilegedService(previous, injector))
            } else {
                previous.disconnect()
            }
        }
        this.injector = injector
        hidKeyboardGate.noteInjectorChanged()
        hidMouseGate.noteInjectorChanged()
        // The service's bounds are authoritative (proven by DINF); application-context
        // WindowManager metrics can disagree on some OEMs (seen: portrait from app
        // context while landscape on ColorOS).
        injector.updateScreenSize(coordinator.screenWidth, coordinator.screenHeight)
        injector.updatePointerSpeed(readPointerSpeed())
        injector.setPointerDevice(coordinator.pointerDevice)
        injector.setScrollSpeed(scrollSpeedPercent)
        injector.setOnNativePointerStateChanged {
            scope.launch { applyCursorOverlay() }
        }
        if (injector is ShizukuInputInjector) {
            injector.onServiceDisconnectedCallback = {
                handlePrivilegedServiceDisconnected()
            }
        }
        if (wantsInputDevices()) {
            setHidKeyboardAttached(coordinator.keyboardEnabled)
            setHidMouseAttached(coordinator.mouseEnabled)
        }
        refreshPointerDisplay()
        Log.i(TAG, "Input injector set to: ${injector.name}")
    }

    private fun readPointerSpeed(): Int = readSystemPointerSpeed(contentResolver)

    private fun dispatchInput(event: InputLeapEvent) {
        injector?.send(event)
    }

    private fun startKeepAliveMonitor(conn: InputLeapConnection, generation: Int) {
        keepAliveJob?.cancel()
        keepAliveJob = scope.launch {
            while (coordinator.isCurrentGeneration(generation)) {
                delay(KEEPALIVE_POLL_MS)
                if (!coordinator.isCurrentGeneration(generation)) break
                if (coordinator.onKeepAliveMiss(generation)) {
                    Log.w(TAG, "Keep-alive timeout — disconnecting")
                    conn.close()
                    cancelLeaveDebounce()
                    applyCursorOverlay()
                    setHidKeyboardAttached(false)
                    setHidMouseAttached(false)
                    // Nothing retries after a keep-alive miss, so end the service too.
                    endOrWait()
                    break
                }
            }
        }
    }

    private fun scheduleRetry(ip: String, screenName: String, delayMs: Long, generation: Int) {
        if (coordinator.isUserInitiatedDisconnect || !coordinator.isCurrentGeneration(generation)) return
        if (session != null) return startWaiting()
        retryJob?.cancel()
        retryJob = scope.launch {
            delay(delayMs)
            if (coordinator.isUserInitiatedDisconnect || !coordinator.isCurrentGeneration(generation)) return@launch
            connect(ip, screenName)
        }
    }

    private fun cancelPendingJobs(keepConnection: Boolean) {
        clipboardReceiver.reset()
        retryJob?.cancel()
        retryJob = null
        cancelLeaveDebounce()
        eventLoopJob?.cancel()
        eventLoopJob = null
        connectJob?.cancel()
        connectJob = null
        keepAliveJob?.cancel()
        keepAliveJob = null
        if (!keepConnection) {
            connection?.close()
            connection = null
        }
    }

    /** Nothing connected: with "Keep reconnecting" the service waits for the server, otherwise it ends. */
    private fun endOrWait() {
        if (session != null) startWaiting() else dismissNotification()
    }

    /**
     * Stays in the foreground until the server answers again. Probes every
     * [ReconnectWait.PROBE_INTERVAL_MS] while a Wi-Fi or hotspot address exists; without one
     * it sleeps until the network callback or tether broadcast wakes it.
     * ponytail: follows the saved IP only, not a server that moved (that scan lives in the ViewModel).
     */
    private fun startWaiting() {
        val s = session ?: return
        if (stopping || coordinator.isUserInitiatedDisconnect) return
        stopWaiting()
        val wake = Channel<Unit>(Channel.CONFLATED)
        registerNetworkWatch { wake.trySend(Unit) }
        waitJob = scope.launch {
            var settle = false
            while (true) {
                if (settle) delay(ReconnectWait.SETTLE_MS)
                // Disconnect may land between the guard above and this loop starting.
                if (session !== s || stopping || coordinator.isUserInitiatedDisconnect) {
                    if (waitJob === coroutineContext[Job]) stopWaiting()
                    return@launch
                }
                val up = withContext(Dispatchers.IO) {
                    ReconnectWait.networkUp(s.ip) { NetworkUtils.getLocalIpAddresses(application).isNotEmpty() }
                }
                waitText = ReconnectWait.text(s.label, up)
                notifyState()
                if (up) {
                    if (withContext(Dispatchers.IO) { ReconnectWait.isReachable(s.ip) }) {
                        if (session !== s || stopping) return@launch
                        Log.i(TAG, "${s.ip} answers again, reconnecting")
                        connect(s.ip, s.screenName)
                        return@launch
                    }
                    withTimeoutOrNull(ReconnectWait.PROBE_INTERVAL_MS) { wake.receive() }
                } else {
                    wake.receive()
                }
                settle = true
            }
        }
    }

    private fun stopWaiting() {
        waitJob?.cancel()
        waitJob = null
        waitText = null
        networkCallback?.let { runCatching { getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(it) } }
        networkCallback = null
        tetherReceiver?.let { runCatching { unregisterReceiver(it) } }
        tetherReceiver = null
    }

    private fun registerNetworkWatch(onChange: () -> Unit) {
        runCatching {
            val callback = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) = onChange()
                override fun onLost(network: Network) = onChange()
            }
            getSystemService(ConnectivityManager::class.java).registerNetworkCallback(
                NetworkRequest.Builder()
                    .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                    // A VPN (Tailscale, WireGuard) coming back wakes the wait too.
                    .addTransportType(NetworkCapabilities.TRANSPORT_VPN)
                    .removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                    .build(),
                callback,
            )
            networkCallback = callback
        }.onFailure { Log.w(TAG, "Could not watch Wi-Fi: ${it.message}") }
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) = onChange()
        }
        ContextCompat.registerReceiver(
            this,
            receiver,
            IntentFilter().apply {
                addAction("android.net.wifi.WIFI_AP_STATE_CHANGED")
                addAction("android.net.conn.TETHER_STATE_CHANGED")
            },
            ContextCompat.RECEIVER_EXPORTED,
        )
        tetherReceiver = receiver
    }

    /** Nothing connected and nothing retrying: take the notification down and stop the service. */
    private fun dismissNotification() {
        stopping = true
        runCatching {
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        }.onFailure { error ->
            Log.w(TAG, "Failed to stop foreground service cleanly: ${error.message}", error)
        }
        stopSelf()
    }

    fun disconnect() {
        stopping = true
        session = null
        stopWaiting()
        coordinator.disconnect()
        shizukuRecoveryJob?.cancel()
        shizukuRecoveryJob = null
        cancelPendingJobs(keepConnection = false)
        setHidKeyboardAttached(false)
        setHidMouseAttached(false)
        injector?.setOnNativePointerStateChanged(null)
        injector?.disconnect()
        injector = null
        applyCursorOverlay()
        runCatching {
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        }.onFailure { error ->
            Log.w(TAG, "Failed to stop foreground service cleanly: ${error.message}", error)
        }
        stopSelf()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_DISCONNECT) disconnect()
        // A killed process loses the connection, so a restart would only leave an idle
        // service with no notification.
        return START_NOT_STICKY
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (applyScreenBounds()) reattachPointer()
    }

    /** Asks the injector which display the pointer is on and tells the server that display's size. */
    private fun refreshPointerDisplay() {
        pointerDisplayJob?.cancel()
        pointerDisplayJob = scope.launch {
            delay(DISPLAY_SETTLE_MS)
            val target = injector
            val displayId = withContext(Dispatchers.IO) {
                if (hasMonitor()) target?.pointerDisplayId() else null
            } ?: Display.DEFAULT_DISPLAY
            val moved = displayId != pointerDisplayId
            if (moved) Log.i(TAG, "Pointer display $pointerDisplayId -> $displayId")
            pointerDisplayId = displayId
            if (moved) applyCursorOverlay()
            val resized = applyScreenBounds()
            if (moved || resized) reattachPointer()
        }
    }

    // Its own job, so a second display event can't cancel it before it runs.
    private fun reattachPointer() {
        val target = injector
        scope.launch(reattachDispatcher) { target?.onPointerDisplayChanged() }
    }

    private fun hasMonitor(): Boolean = getSystemService(DisplayManager::class.java).displays.size > 1

    /** True when the resolution changed, not just the rotation: the mouse then moves by another scale. */
    private fun applyScreenBounds(): Boolean {
        val bounds = getScreenBounds()
        val w = bounds.width()
        val h = bounds.height()
        val resized = coordinator.screenWidth > 0 && setOf(w, h) != setOf(coordinator.screenWidth, coordinator.screenHeight)
        val plan = coordinator.updateScreenBounds(w, h)
        // Also while disconnected: an automatic reconnect keeps this injector.
        injector?.updateScreenSize(w, h)
        sendBounds(plan)
        return resized
    }

    private fun sendBounds(plan: ScreenBoundsUpdatePlan) {
        if (plan !is ScreenBoundsUpdatePlan.SendDinf) return
        Log.i(TAG, "Screen bounds changed -> ${plan.width}x${plan.height}")
        // onConfigurationChanged runs on the main thread, and a socket write there
        // throws NetworkOnMainThreadException (rotating while connected over TLS
        // crashed the app). ProtocolWriter locks each frame, so writing from IO is
        // safe alongside the event loop's own writes.
        val conn = connection ?: return
        scope.launch(boundsDispatcher) {
            runCatching { conn.sendDataInfo(plan.width, plan.height, plan.x, plan.y) }
                .onSuccess { Log.i(TAG, "Sent DINF update ${plan.width}x${plan.height}") }
                .onFailure { Log.w(TAG, "DINF update failed; the session will reconnect", it) }
        }
    }

    internal fun getScreenBounds(): Rect = ScreenBoundsResolver.resolveDisplay(this, pointerDisplayId)

    private fun handleShizukuDied() {
        val inj = injector
        if (inj is ShizukuInputInjector && inj.privilegeKind() == PrivilegeKind.SHIZUKU) {
            Log.w(TAG, "Shizuku binder died while using Shizuku injector; disconnecting injector")
            injector?.disconnect()
            handlePrivilegedServiceDisconnected()
        }
    }

    private fun handlePrivilegedServiceDisconnected() {
        Log.w(TAG, "Privileged UserService disconnected mid-session")
        triggerPrivilegedRecovery(delayMs = 300L)
    }

    private fun handleShizukuRestarted() {
        if (shouldIgnoreShizukuRestart(injector)) {
            Log.d(TAG, "Ignoring Shizuku restart because root HID injector is active")
            return
        }
        Log.i(TAG, "Shizuku service restarted")
        triggerPrivilegedRecovery(delayMs = 600L)
    }

    private fun triggerPrivilegedRecovery(delayMs: Long) {
        val ip = coordinator.serverIp ?: return
        val name = coordinator.screenName ?: return
        if (coordinator.isUserInitiatedDisconnect) return

        shizukuRecoveryJob?.cancel()
        shizukuRecoveryJob = scope.launch {
            val preferredMethod = prefs.inputMethod.first()
            if (preferredMethod == "accessibility") {
                Log.d(TAG, "Skipping privileged recovery because preferred method is Accessibility")
                return@launch
            }

            delay(delayMs)
            if (coordinator.isUserInitiatedDisconnect || coordinator.serverIp != ip) return@launch

            Log.i(TAG, "Attempting auto-recovery of privileged session to $ip")
            val bounds = getScreenBounds()
            val snapshot = PrivilegedInjectorFactory.currentSnapshot()
            val recoveryKind = privilegedRecoveryKind(preferredMethod, snapshot)
            if (recoveryKind == null) {
                Log.w(TAG, "Skipping privileged recovery; $preferredMethod cannot attach")
                return@launch
            }
            val newInjector = PrivilegedInjectorFactory.create(
                this@ConnectionService,
                bounds.width(),
                bounds.height(),
                snapshot,
                preferredMethod,
            )

            if (newInjector.isAvailable() && newInjector.connect()) {
                Log.i(TAG, "Privileged injector recovered (${newInjector.name}); reconnecting session to $ip")
                setInjector(newInjector)
                reconnect(ip, name)
            } else {
                Log.w(TAG, "Could not recover privileged injector (Shizuku/root not ready)")
                newInjector.disconnect()
            }
        }
    }

    override fun onDestroy() {
        unregisterPointerSpeedObserver()
        getSystemService(DisplayManager::class.java).unregisterDisplayListener(displayListener)
        try {
            Shizuku.removeBinderReceivedListener(shizukuBinderReceivedListener)
            Shizuku.removeBinderDeadListener(shizukuBinderDeadListener)
        } catch (e: Throwable) {
            // Ignore
        }
        shizukuRecoveryJob?.cancel()
        shizukuRecoveryJob = null
        coordinator.disconnect()
        stopWaiting()
        cancelPendingJobs(keepConnection = false)
        scope.cancel()
        injector?.setOnNativePointerStateChanged(null)
        injector?.disconnect()
        applyCursorOverlay()
        stopService(Intent(this, CursorOverlayService::class.java))
        super.onDestroy()
    }
}

internal enum class ConnectAttemptOutcome {
    Success,
    Retrying,
    Rejected,
    TerminalFailure,
}

/** True only for the root host itself. Accessibility reports that host's kind too. */
/** True when [next] talks to the same per-process injector service as [previous]. */
internal fun sharesPrivilegedService(
    previous: com.inputleaf.android.inject.InputInjector,
    next: com.inputleaf.android.inject.InputInjector,
): Boolean = previous is ShizukuInputInjector && next is ShizukuInputInjector &&
    previous.privilegeKind() == next.privilegeKind()

internal fun shouldIgnoreShizukuRestart(injector: com.inputleaf.android.inject.InputInjector?): Boolean {
    return injector is ShizukuInputInjector && injector.privilegeKind() == PrivilegeKind.ROOT
}

/**
 * Kind to reconnect, or null when the saved method cannot attach.
 * [PrivilegeKind.NONE] must not fall through to the other host.
 */
internal fun privilegedRecoveryKind(
    method: String,
    snapshot: com.inputleaf.android.privilege.PrivilegeSnapshot,
): PrivilegeKind? {
    val kind = PrivilegedInjectorFactory.kindFor(method, snapshot)
    return if (kind == PrivilegeKind.NONE) null else kind
}

internal fun shouldClearActiveSession(outcome: ConnectAttemptOutcome): Boolean =
    outcome == ConnectAttemptOutcome.Rejected ||
        outcome == ConnectAttemptOutcome.TerminalFailure

class ConnectionStateMachine {
    private val _state = MutableStateFlow<ConnectionState>(ConnectionState.Disconnected)
    val state: StateFlow<ConnectionState> = _state

    @Volatile private var keepAliveMissed = 0

    fun onConnecting(ip: String) { _state.value = ConnectionState.Connecting(ip) }

    fun onHandshaking(ip: String) { _state.value = ConnectionState.Handshaking(ip) }

    fun onIdle(ip: String, serverName: String) {
        keepAliveMissed = 0
        _state.value = ConnectionState.Idle(ip, serverName)
    }

    fun onActive() {
        val current = _state.value
        if (current is ConnectionState.Active) {
            println("StateMachine: Duplicate kMsgCEnter received — ignoring")
            return
        }
        val (ip, name) = when (current) {
            is ConnectionState.Idle -> current.serverIp to current.serverName
            else -> {
                println("StateMachine: kMsgCEnter received in unexpected state: $current — ignoring")
                return
            }
        }
        _state.value = ConnectionState.Active(ip, name)
    }

    fun onLeave() {
        val current = _state.value as? ConnectionState.Active ?: return
        _state.value = ConnectionState.Idle(current.serverIp, current.serverName)
    }

    fun onKeepAlive() { keepAliveMissed = 0 }

    fun onKeepAliveMiss(): Boolean {
        keepAliveMissed++
        return keepAliveMissed >= 4
    }

    fun onDisconnected() {
        keepAliveMissed = 0
        _state.value = ConnectionState.Disconnected
    }
}


