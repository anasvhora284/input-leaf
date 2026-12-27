package com.inputleaf.android.shizuku

import android.content.ComponentName
import android.content.ServiceConnection
import android.os.DeadObjectException
import android.os.IBinder
import android.os.RemoteException
import android.os.SystemClock
import android.util.Log
import android.view.Display
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.Surface
import com.inputleaf.android.inject.AltGrTracker
import com.inputleaf.android.inject.InputInjector
import com.inputleaf.android.inject.ScrollSpeed
import com.inputleaf.android.inject.NativePointerState
import com.inputleaf.android.inject.PointerDevice
import com.inputleaf.android.inject.InputLeafIME
import com.inputleaf.android.inject.KeyMapUtils
import com.inputleaf.android.inject.KeysymAction
import com.inputleaf.android.inject.KeysymInjection
import com.inputleaf.android.inject.KeysymResolver
import com.inputleaf.android.inject.KeysymUnicodeTable
import com.inputleaf.android.inject.ProtocolScanCodeDecoder
import com.inputleaf.android.model.InputLeapEvent
import com.inputleaf.android.privilege.PrivilegeKind
import com.inputleaf.android.privilege.PrivilegedUserServiceHost
import com.inputleaf.android.privilege.ShizukuUserServiceHost
import com.inputleaf.android.shizuku.uhid.HidMouse
import com.inputleaf.android.shizuku.uhid.HidMouseState
import com.inputleaf.android.shizuku.uhid.HidPen
import com.inputleaf.android.shizuku.uhid.MouseEdgeAnchor
import com.inputleaf.android.shizuku.uhid.MousePointerCompensation
import com.inputleaf.android.shizuku.uhid.WheelNotchAccumulator
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull

private const val TAG = "ShizukuInputInjector"
private const val NUM_LOCK_KEY_ID = 0xEF7F

class ShizukuInputInjector internal constructor(
    screenWidth: Int,
    screenHeight: Int,
    private val host: PrivilegedUserServiceHost,
    /** Surface.ROTATION_* of the default display, read live. */
    private val displayRotation: () -> Int = { Surface.ROTATION_0 },
) : InputInjector {
    constructor(screenWidth: Int, screenHeight: Int) : this(
        screenWidth,
        screenHeight,
        ShizukuUserServiceHost(),
    )

    override val name: String get() = host.displayName

    override fun privilegeKind(): PrivilegeKind = host.kind

    /** Tells injector instances apart in logs; several may share one privileged process. */
    private val id = Integer.toHexString(System.identityHashCode(this))

    private var screenWidth = screenWidth
    private var screenHeight = screenHeight
    private val hidMouse = HidMouseState(pointerMaxX(), pointerMaxY())

    var onServiceDisconnectedCallback: (() -> Unit)? = null

    /** Owned by this process, so the injector's death watch fires exactly when we die. */
    private val clientToken = android.os.Binder()

    private var service: IInputInjector? = null
    private var isBound = false
    private var connectDeferred: CompletableDeferred<Boolean>? = null

    private var mouseX = 0f
    private var mouseY = 0f
    private var buttonState = 0

    private val wheelNotches = WheelNotchAccumulator()
    private val hWheelNotches = WheelNotchAccumulator()
    @Volatile private var scrollSpeed = 1.0
    @Volatile private var pointerSpeed = 0
    /** True until the first successful attach after [setHidMouseAttached(false)] or disconnect. */
    private var clientClosedMouse = true
    @Volatile private var currentNativePointerState: NativePointerState = NativePointerState.NONE
    @Volatile private var nativePointerListener: ((NativePointerState) -> Unit)? = null

    private var metaState = 0
    private val scanCodeDecoder = ProtocolScanCodeDecoder()
    private val altGr = AltGrTracker()

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            Log.d(TAG, "${host.kind} service connected injector=$id")
            val injector = IInputInjector.Stub.asInterface(binder)
            // Best-effort: an injector that cannot watch us still works, it just falls
            // back to process reaping for UHID cleanup.
            runCatching { injector.attachClient(clientToken) }
                .onFailure { Log.w(TAG, "Could not register client death watch", it) }
            service = injector
            isBound = true
            connectDeferred?.complete(true)
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            Log.d(TAG, "${host.kind} service disconnected")
            notifyDisconnected()
            connectDeferred?.complete(false)
        }
    }

    private fun pointerMaxX(): Int = (screenWidth - 1).coerceAtLeast(0)
    private fun pointerMaxY(): Int = (screenHeight - 1).coerceAtLeast(0)

    override fun updateScreenSize(width: Int, height: Int) {
        if (width == screenWidth && height == screenHeight) return
        Log.i(TAG, "Screen size updated ${screenWidth}x$screenHeight -> ${width}x$height")
        screenWidth = width
        screenHeight = height
        hidMouse.resizeDisplay(pointerMaxX(), pointerMaxY())
        reattachIfPointerChanged()
    }

    override fun setScrollSpeed(percent: Int) {
        scrollSpeed = ScrollSpeed.multiplier(percent)
        wheelNotches.speed = scrollSpeed
        hWheelNotches.speed = scrollSpeed
    }

    override fun readClipboardTextIfChanged(): String? =
        runCatching { service?.readClipboardTextIfChanged() }.getOrNull()

    override fun writeClipboard(text: String?, uri: String?, mimeType: String?): Boolean =
        runCatching { service?.writeClipboard(text, uri, mimeType) }.getOrNull()
            // A service started before this method existed throws; text can still use the old one.
            ?: (uri == null && text != null && runCatching { service?.writeClipboardText(text) }.getOrNull() == true)

    private fun resetWheels() {
        wheelNotches.reset()
        hWheelNotches.reset()
    }

    override fun updatePointerSpeed(speed: Int) {
        val clamped = speed.coerceIn(-7, 7)
        if (clamped == pointerSpeed) return
        pointerSpeed = clamped
    }

    private fun notifyDisconnected() {
        val wasActive = isBound || service != null
        service = null
        isBound = false
        hidMouse.resetOnDisconnect()
        resetWheels()
        clientClosedMouse = true
        publishNativePointerState(NativePointerState.NONE)
        if (wasActive) {
            onServiceDisconnectedCallback?.invoke()
        }
    }

    private fun publishNativePointerState(state: NativePointerState) {
        currentNativePointerState = state
        nativePointerListener?.invoke(state)
    }

    override fun isAvailable(): Boolean = host.isAvailable()

    override fun onNewConnection() {
        clearPressedKeys()
        scanCodeDecoder.resetForConnection()
        metaState = 0
    }

    override suspend fun connect(): Boolean {
        if (!isAvailable()) {
            Log.e(TAG, "${host.kind} not available or permission not granted")
            return false
        }
        if (isBound && service != null) {
            return true
        }

        val attempts = host.bindAttempts.coerceAtLeast(1)
        repeat(attempts) { attempt ->
            if (bindOnce()) return true
            Log.w(TAG, "${host.kind} bind attempt ${attempt + 1}/$attempts failed")
            runCatching { host.unbind(serviceConnection, destroy = false) }
            isBound = false
            service = null
            delay(400)
            if (!isAvailable()) {
                runCatching { host.unbind(serviceConnection, destroy = true) }
                return false
            }
        }
        runCatching { host.unbind(serviceConnection, destroy = true) }
        return false
    }

    private suspend fun bindOnce(): Boolean {
        val deferred = CompletableDeferred<Boolean>()
        connectDeferred = deferred
        return try {
            if (!host.bind(serviceConnection)) {
                Log.e(TAG, "${host.kind} bind could not be started")
                return false
            }
            // OrNull so only this bind's own timeout counts as one; a caller's
            // cancellation or enclosing timeout must not flip the host's fallback.
            // Await off the main thread: Shizuku completes the bind from inside its loop
            // over the service's connections, and a Main.immediate caller resumed inline
            // there unbound the previous injector mid-loop (ConcurrentModificationException).
            val connected = withContext(Dispatchers.Default) {
                withTimeoutOrNull(host.bindTimeoutMs) { deferred.await() }
            }
            if (connected == null) {
                Log.e(TAG, "${host.kind} service bind timeout")
                runCatching { host.onBindTimeout(serviceConnection) }
            }
            connected ?: false
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "Failed to bind ${host.kind} service", e)
            false
        } finally {
            connectDeferred = null
        }
    }

    override fun disconnect() = disconnect(stopService = true)

    /**
     * [stopService] is false when another injector for the same host is taking over.
     * The injector service is one per process and the successor binds before this one
     * is released, so destroying it here also killed the successor's connection and
     * cleared its client token: the first connect after any reconnect came up with no
     * mouse or keyboard until the app restarted.
     */
    fun disconnect(stopService: Boolean) {
        Log.i(TAG, "Disconnect injector=$id stopService=$stopService bound=$isBound")
        clearPressedKeys()
        scanCodeDecoder.resetForConnection()
        metaState = 0
        if (isBound || service != null) {
            try {
                runCatching { service?.releaseHidKeys() }
                if (stopService) {
                    runCatching { service?.closeVirtualKeyboard() }
                    runCatching { service?.closeVirtualMouse() }
                    runCatching { service?.closeVirtualPen() }
                }
                hidMouse.detach()
                if (stopService) service?.destroy()
                host.unbind(serviceConnection, destroy = stopService)
            } catch (e: Exception) {
                Log.w(TAG, "Error unbinding ${host.kind} service", e)
            }
            service = null
            isBound = false
            hidMouse.resetOnDisconnect()
            resetWheels()
            clientClosedMouse = true
            publishNativePointerState(NativePointerState.NONE)
        }
    }

    override fun releaseHeldInput() {
        clearPressedKeys()
        metaState = 0
        remote("Failed to release held input", Unit) { s ->
            s.releaseHidKeys()
            if (hidMouse.attached && hidMouse.buttons() != 0) {
                hidMouse.setButtons(0)
                s.injectHidMouse(0, 0, 0, 0)
            }
        }
    }

    override fun setHidKeyboardAttached(attached: Boolean) {
        if (!attached) clearPressedKeys()
        if (service == null) {
            Log.w(TAG, "HID keyboard attach=$attached skipped; ${host.kind} service not bound")
            return
        }
        remote("Failed to update HID keyboard attachment", Unit) { svc ->
            if (attached) {
                if (svc.openVirtualKeyboard()) {
                    Log.i(TAG, "HID keyboard attached injector=$id")
                } else {
                    Log.w(TAG, "HID keyboard unavailable injector=$id; keys use injectKeyEvent")
                }
            } else {
                svc.releaseHidKeys()
                svc.closeVirtualKeyboard()
            }
        }
    }

    override fun setHidMouseAttached(attached: Boolean) {
        val svc = service
        if (svc == null) {
            if (attached) {
                publishNativePointerState(NativePointerState.FALLBACK)
            }
            Log.w(TAG, "HID mouse attach=$attached skipped; ${host.kind} service not bound")
            return
        }
        if (!attached) {
            remote("Failed to detach HID mouse", Unit) { s ->
                runCatching { s.onHidMouseLeave() }
                s.closeVirtualMouse()
                runCatching { s.closeVirtualPen() }
                penActive = false
                hidMouse.detach()
                resetWheels()
                clientClosedMouse = true
                publishNativePointerState(NativePointerState.NONE)
                Log.i(TAG, "HID mouse detached")
            }
            return
        }

        attachedDevice = activeDevice()
        if (attachedDevice == PointerDevice.SIMPLE) {
            // No HID pointer: tryHidMouse sees !hidMouse.attached and send() uses injectMotionEvent.
            if (hidMouse.attached) setHidMouseAttached(false)
            publishNativePointerState(NativePointerState.FALLBACK)
            Log.i(TAG, "Simple pointer: no HID mouse, injectMotionEvent plus overlay cursor")
            return
        }

        if (hidMouse.attached) {
            publishNativePointerState(NativePointerState.ACTIVE)
            remote("Failed to snap HID mouse", Unit) { s ->
                val target = hidMouse.peekPendingSnap()
                if (penActive && target != null) {
                    hidMouse.updatePointerTarget(target.first, target.second)
                    sendPen(s, target.first, target.second, inRange = true)
                } else {
                    finishPendingSnap(s)
                }
            }
            return
        }
        if (hidMouse.phase == HidMouseState.AttachPhase.ATTACHING) {
            return
        }

        val newDevice = clientClosedMouse
        hidMouse.beginAttach()
        publishNativePointerState(NativePointerState.PENDING)
        try {
            if (attachedDevice == PointerDevice.STYLUS && svc.openVirtualPen()) {
                runCatching { svc.closeVirtualMouse() }
                penActive = true
                hidMouse.completeAttach(newDevice = newDevice)
                clientClosedMouse = false
                publishNativePointerState(NativePointerState.ACTIVE)
                Log.i(TAG, "Absolute pen attached; relative mouse closed")
                sendPen(svc, hidMouse.protocolX, hidMouse.protocolY, inRange = true)
                return
            }
            if (svc.openVirtualMouse()) {
                // Only the privileged process knows whether this call created the device
                // and emitted the Enter warp. A warm root daemon returns through the
                // idempotent branch without warping, and guessing from app state strands
                // the cursor. Ask before publishing ATTACHED: a move handled in between
                // planned from centre and sent the warp a second time (#88).
                val daemonWarped = runCatching { svc.consumeEnterWarpApplied() }.getOrDefault(false)
                MousePointerCompensation.legacyAcceleration = MousePointerCompensation.usesLegacyAcceleration()
                runCatching { svc.cursorScale }.getOrNull()?.takeIf { it > 0.0 }
                    ?.let { MousePointerCompensation.cursorScale = it }
                runCatching { svc.resolutionScale }.getOrNull()?.takeIf { it > 0.0 }
                    ?.let { MousePointerCompensation.resolutionScale = it }
                hidMouse.completeAttach(
                    newDevice = newDevice,
                    warpedToEnter = daemonWarped,
                )
                clientClosedMouse = false
                publishNativePointerState(NativePointerState.ACTIVE)
                Log.i(TAG, "HID mouse attached (newDevice=$newDevice daemonWarped=$daemonWarped)")
                // From the Enter (warped) or centre (not): send what's left to the latest target.
                finishPendingSnap(svc)
            } else {
                hidMouse.markUnusable()
                hidMouse.detach()
                publishNativePointerState(NativePointerState.FALLBACK)
                Log.w(TAG, "HID mouse unavailable; pointer uses injectMotionEvent")
            }
        } catch (e: Exception) {
            hidMouse.detach()
            if (service != null) publishNativePointerState(NativePointerState.FALLBACK)
            handleRemoteException(e, "Failed to attach HID mouse")
        }
    }

    override fun usesNativePointer(): Boolean =
        isBound && hidMouse.attached && hidMouse.usable

    override fun nativePointerState(): NativePointerState = currentNativePointerState

    override fun expectsNativePointer(): Boolean = isBound

    override fun setOnNativePointerStateChanged(listener: ((NativePointerState) -> Unit)?) {
        nativePointerListener = listener
        listener?.invoke(currentNativePointerState)
    }

    override fun onHidMouseEnter(x: Int, y: Int) {
        hidMouse.onEnter(x, y)
        Log.i(
            TAG,
            "HID mouse enter $x,$y phase=${hidMouse.phase} cooked=${"%.1f,%.1f".format(hidMouse.cookedX, hidMouse.cookedY)}",
        )
        // Hand the coords to the injector so a CREATE2 can warp there itself. Warping
        // from here loses the race against AOSP seeding the new pointer at centre.
        remote("Failed to store HID mouse enter on injector", Unit) {
            it.onHidMouseEnter(x, y, pointerMaxX(), pointerMaxY(), pointerSpeed)
        }
        if (hidMouse.attached) {
            remote("Failed to snap HID mouse", Unit) { s ->
                if (penActive) {
                    hidMouse.updatePointerTarget(x, y)
                    sendPen(s, x, y, inRange = true)
                } else {
                    finishPendingSnap(s)
                }
            }
        }
    }

    override fun onHidMouseLeave() {
        if (penActive) {
            penTip = false
            penRight = false
            remote("SPIKE pen leave", Unit) { sendPen(it, hidMouse.protocolX, hidMouse.protocolY, inRange = false) }
        }
        hidMouse.markLeave()
        resetWheels()
        remote("Failed to clear HID mouse enter on injector", Unit) { it.onHidMouseLeave() }
    }

    private fun finishPendingSnap(svc: IInputInjector) {
        val target = hidMouse.peekPendingSnap() ?: return
        hidMouse.updatePointerTarget(target.first, target.second)
        Log.i(
            TAG,
            "HID mouse snap to ${target.first},${target.second} from ${"%.1f,%.1f".format(hidMouse.cookedX, hidMouse.cookedY)} " +
                "centerSeed=${hidMouse.needsCenterSeed()}",
        )
        val plans = MouseEdgeAnchor.planSnap(hidMouse.plannerInput(expectedWriteAt()), pointerSpeed)
        for (plan in plans) {
            if (plan.isNoOp) continue
            if (!sendPlan(svc, plan)) return
        }
        // Done once what's left is under a report's smallest step (one count can be ~3 px).
        val (errX, errY) = hidMouse.errorToTarget(target.first, target.second)
        val stillEdge = MouseEdgeAnchor.needsEdgePulse(
            hidMouse.edgeFlags,
            target.first,
            target.second,
            hidMouse.maxXExclusive(),
            hidMouse.maxYExclusive(),
        )
        val halfCount = MousePointerCompensation.firstSegmentGain(pointerSpeed) / 2
        val settled = kotlin.math.abs(errX) < halfCount && kotlin.math.abs(errY) < halfCount
        if (settled && !stillEdge) {
            hidMouse.consumePendingSnap()
        }
    }

    fun tryHidKey(evdevCode: Int, isDown: Boolean): Boolean {
        if (evdevCode == 0) return false
        return remote(null, false) { it.injectHidKey(evdevCode, isDown) }
    }

    fun tryHidMouse(event: InputLeapEvent): Boolean {
        if (hidMouse.phase == HidMouseState.AttachPhase.ATTACHING) {
            return when (event) {
                is InputLeapEvent.MouseMoveAbs ->
                    hidMouse.queueTargetWhileAttaching(event.x, event.y)
                is InputLeapEvent.MouseMoveRel -> {
                    val tx = hidMouse.clampX(hidMouse.protocolX + event.dx)
                    val ty = hidMouse.clampY(hidMouse.protocolY + event.dy)
                    hidMouse.queueTargetWhileAttaching(tx, ty)
                }
                else -> true
            }
        }
        if (!hidMouse.attached) return false
        val svc = service ?: return false
        if (penActive) {
            val handled = runCatching { tryPen(event, svc) }.getOrNull()
            if (handled != null) return handled
        }
        return try {
            when (event) {
                is InputLeapEvent.MouseMoveAbs ->
                    moveHidToProtocolTarget(
                        hidMouse.clampX(event.x),
                        hidMouse.clampY(event.y),
                        svc,
                    )
                // Raw counts, so a captured pointer (a game's camera) isn't clipped at the edge.
                // ponytail: an uncaptured pointer does move, and the next DMMV is open-loop from
                // the old cooked estimate; add a re-sync if that shows up in practice.
                is InputLeapEvent.MouseMoveRel -> {
                    val plan = hidMouse.planRelative(event.dx, event.dy, MousePointerCompensation.cursorScale)
                    plan == null || sendPlan(svc, plan)
                }
                is InputLeapEvent.MouseDown -> {
                    val buttons = hidMouse.buttons() or inputLeapButtonToHid(event.buttonId)
                    hidMouse.setButtons(buttons)
                    svc.injectHidMouse(0, 0, buttons, 0)
                }
                is InputLeapEvent.MouseUp -> {
                    val buttons = hidMouse.buttons() and inputLeapButtonToHid(event.buttonId).inv()
                    hidMouse.setButtons(buttons)
                    svc.injectHidMouse(0, 0, buttons, 0)
                }
                is InputLeapEvent.MouseWheel -> {
                    val notches = wheelNotches.accept(event.yDelta)
                    // Positive x scrolls right, as on Deskflow's Windows client; so does AC Pan.
                    val hNotches = hWheelNotches.accept(event.xDelta)
                    // Handled either way: a partial notch is banked, not passed to the
                    // fallback path, which would scroll it a second time.
                    if (notches == 0 && hNotches == 0) {
                        true
                    } else {
                        svc.injectHidMouseScroll(0, 0, hidMouse.buttons(), notches, hNotches)
                    }
                }
                else -> false
            }
        } catch (e: Exception) {
            handleRemoteException(e, null)
            false
        }
    }

    /** User choice. The open device follows this the next time the pointer attaches. */
    private var pointerDevice = PointerDevice.MOUSE

    /** What the current attach opened; [activeDevice] at that time. */
    private var attachedDevice = PointerDevice.MOUSE

    /** Before Android 16 the pen can't reach the whole turned screen, so Stylus acts as Simple. */
    private fun activeDevice(): PointerDevice =
        if (pointerDevice == PointerDevice.STYLUS && !HidPen.followsRotation() &&
            displayRotation() != Surface.ROTATION_0
        ) {
            PointerDevice.SIMPLE
        } else {
            pointerDevice
        }

    private var penActive = false
    private var penTip = false
    private var penRight = false

    override fun setPointerDevice(device: PointerDevice) {
        pointerDevice = device
        reattachIfPointerChanged()
    }

    private fun reattachIfPointerChanged() {
        if (activeDevice() != attachedDevice) reattachPointer()
    }

    /** The pen, Simple mode and a phone without /dev/uhid all stay on the phone's own screen. */
    override fun pointerDisplayId(): Int =
        if (pointerDevice != PointerDevice.MOUSE || !hidMouse.usable) Display.DEFAULT_DISPLAY
        else runCatching { service?.pointerDisplayId }.getOrNull() ?: Display.DEFAULT_DISPLAY

    // A new mouse starts at the new display's centre and reads its scale, so the model is right again.
    override fun onPointerDisplayChanged() = reattachPointer()

    private fun reattachPointer() {
        // SIMPLE has no device but still publishes FALLBACK while a session is attached.
        val live = hidMouse.attached || hidMouse.phase == HidMouseState.AttachPhase.ATTACHING ||
            currentNativePointerState == NativePointerState.FALLBACK
        if (!live) return
        Log.i(TAG, "Reattaching pointer: $attachedDevice -> ${activeDevice()}")
        val x = hidMouse.protocolX
        val y = hidMouse.protocolY
        // The new mouse is put here, not at the last real Enter: our model must start here too.
        hidMouse.onEnter(x, y)
        remote("Failed to swap pointer device", Unit) { svc ->
            svc.onHidMouseEnter(x, y, pointerMaxX(), pointerMaxY(), pointerSpeed)
            runCatching { svc.closeVirtualMouse() }
            runCatching { svc.closeVirtualPen() }
        }
        penActive = false
        penTip = false
        penRight = false
        hidMouse.detach()
        clientClosedMouse = true
        resetWheels()
        publishNativePointerState(NativePointerState.NONE)
        setHidMouseAttached(true)
    }

    private fun sendPen(svc: IInputInjector, x: Int, y: Int, inRange: Boolean): Boolean =
        svc.injectHidPen(x, y, pointerMaxX(), pointerMaxY(), inRange, penTip, penRight)

    private fun tryPen(event: InputLeapEvent, svc: IInputInjector): Boolean? {
        val (tx, ty) = when (event) {
            is InputLeapEvent.MouseMoveAbs -> hidMouse.clampX(event.x) to hidMouse.clampY(event.y)
            is InputLeapEvent.MouseMoveRel ->
                hidMouse.clampX(hidMouse.protocolX + event.dx) to hidMouse.clampY(hidMouse.protocolY + event.dy)
            is InputLeapEvent.MouseDown -> return penButton(event.buttonId, down = true, svc)
            is InputLeapEvent.MouseUp -> return penButton(event.buttonId, down = false, svc)
            is InputLeapEvent.MouseWheel -> {
                val notches = wheelNotches.accept(event.yDelta)
                val hNotches = hWheelNotches.accept(event.xDelta)
                if (notches != 0 || hNotches != 0) {
                    svc.injectScrollEvent(
                        hidMouse.protocolX.toFloat(),
                        hidMouse.protocolY.toFloat(),
                        hNotches.toFloat(),
                        notches.toFloat(),
                    )
                }
                return true
            }
            else -> return null
        }
        hidMouse.updatePointerTarget(tx, ty)
        return sendPen(svc, tx, ty, inRange = true)
    }

    private fun penButton(buttonId: Int, down: Boolean, svc: IInputInjector): Boolean? {
        when (inputLeapButtonToHid(buttonId)) {
            HidMouse.BUTTON_LEFT -> penTip = down
            HidMouse.BUTTON_RIGHT -> penRight = down
            // A button we don't map (X11 sends 6 and 7 with a tilt wheel) must not become a press.
            0 -> return true
            else -> return null
        }
        return sendPen(svc, hidMouse.protocolX, hidMouse.protocolY, inRange = true)
    }

    private fun moveHidToProtocolTarget(targetX: Int, targetY: Int, svc: IInputInjector): Boolean {
        hidMouse.updatePointerTarget(targetX, targetY)
        val plan = MouseEdgeAnchor.plan(hidMouse.plannerInput(expectedWriteAt()), pointerSpeed)
        return plan.isNoOp || sendPlan(svc, plan)
    }

    /**
     * How long a report takes from here to the injector's write, averaged. Android's speed
     * fit is sensitive to a millisecond, so the model is fed the write times (#88).
     */
    private var writeLatencyNs = 1_500_000L

    private fun expectedWriteAt(): Long = System.nanoTime() + writeLatencyNs

    /** The injector process's recent log lines, or null when it isn't connected. */
    fun readInjectorLogs(maxLines: Int): String? = runCatching { service?.readLogs(maxLines) }.getOrNull()

    private fun sendPlan(svc: IInputInjector, plan: MouseEdgeAnchor.Plan): Boolean {
        val calledAt = System.nanoTime()
        val writtenAt = svc.moveHidMouse(plan.hidX, plan.hidY, hidMouse.buttons())
        if (writtenAt == 0L) return false
        writeLatencyNs += (writtenAt - calledAt - writeLatencyNs) / 5
        hidMouse.applySuccessfulPlan(plan, writtenAt, pointerSpeed)
        return true
    }

    override fun send(event: InputLeapEvent) {
        val svc = service ?: return

        try {
            when (event) {
                is InputLeapEvent.MouseMoveAbs -> {
                    mouseX = event.x.toFloat().coerceIn(0f, screenWidth.toFloat())
                    mouseY = event.y.toFloat().coerceIn(0f, screenHeight.toFloat())
                    if (!tryHidMouse(event)) {
                        val action = if (buttonState != 0) {
                            MotionEvent.ACTION_MOVE
                        } else {
                            MotionEvent.ACTION_HOVER_MOVE
                        }
                        svc.injectMotionEvent(action, mouseX, mouseY, buttonState)
                    }
                }

                is InputLeapEvent.MouseMoveRel -> {
                    mouseX = (mouseX + event.dx).coerceIn(0f, screenWidth.toFloat())
                    mouseY = (mouseY + event.dy).coerceIn(0f, screenHeight.toFloat())
                    if (!tryHidMouse(event)) {
                        val action = if (buttonState != 0) {
                            MotionEvent.ACTION_MOVE
                        } else {
                            MotionEvent.ACTION_HOVER_MOVE
                        }
                        svc.injectMotionEvent(action, mouseX, mouseY, buttonState)
                    }
                }

                is InputLeapEvent.MouseDown -> {
                    if (!tryHidMouse(event)) {
                        val button = inputLeapButtonToAndroid(event.buttonId)
                        buttonState = buttonState or button
                        svc.injectMotionEvent(MotionEvent.ACTION_DOWN, mouseX, mouseY, buttonState)
                    }
                }

                is InputLeapEvent.MouseUp -> {
                    if (!tryHidMouse(event)) {
                        val button = inputLeapButtonToAndroid(event.buttonId)
                        buttonState = buttonState and button.inv()
                        svc.injectMotionEvent(MotionEvent.ACTION_UP, mouseX, mouseY, buttonState)
                    }
                }

                is InputLeapEvent.MouseWheel -> {
                    if (!tryHidMouse(event)) {
                        val vScroll = (event.yDelta * scrollSpeed / 120.0).toFloat()
                        val hScroll = (event.xDelta * scrollSpeed / 120.0).toFloat()
                        svc.injectScrollEvent(mouseX, mouseY, hScroll, vScroll)
                    }
                }

                is InputLeapEvent.KeyDown -> {
                    handleKeyEvent(svc, event.keyId, event.mask, event.scancode, isDown = true)
                }

                is InputLeapEvent.KeyUp -> {
                    handleKeyEvent(svc, event.keyId, event.mask, event.scancode, isDown = false)
                }

                is InputLeapEvent.KeyRepeat -> {
                    handleKeyRepeat(svc, event.keyId, event.mask, event.scancode, event.count)
                }

                else -> Unit
            }
        } catch (e: Exception) {
            handleRemoteException(e, "Failed to inject event")
        }
    }

    /**
     * Runs one AIDL call against the bound privileged service.
     *
     * A dead binder means the privileged process is gone, so it must drop the session
     * rather than be logged and ignored; anything else is a per-call failure. Every
     * remote call routes through here so the two are never confused, and so the log
     * names the actual host instead of always saying Shizuku.
     */
    private inline fun <T> remote(what: String?, fallback: T, call: (IInputInjector) -> T): T {
        val svc = service ?: return fallback
        return try {
            call(svc)
        } catch (e: Exception) {
            handleRemoteException(e, what)
            fallback
        }
    }

    private fun handleRemoteException(e: Exception, message: String?) {
        if (e is DeadObjectException || e is RemoteException ||
            e.cause is DeadObjectException || e.cause is RemoteException
        ) {
            Log.w(TAG, "${host.kind} service binder is dead (${message ?: "remote call"})", e)
            notifyDisconnected()
        } else if (message != null) {
            Log.w(TAG, message, e)
        }
    }

    private fun handleKeyEvent(
        svc: IInputInjector,
        keysym: Int,
        mask: Int,
        button: Int,
        isDown: Boolean,
    ) {
        // The server's Num Lock already picks digits or navigation for each keypad key.
        // Pressing it on the HID keyboard toggles Android's own Num Lock, which starts
        // off while the PC's is on, so the two stay opposite and the key seems dead (#82).
        if (keysym == NUM_LOCK_KEY_ID) return
        val altGrChar = altGr.typesChar(keysym, mask, button, isDown)
        val scancode = scanCodeDecoder.decodeKeyEvent(button, keysym, isDown)
        if (!altGrChar && !typesKeypadText(keysym, mask) && scancode != 0 && svc.injectHidKey(scancode, isDown)) {
            return
        }
        val shortcutModifiers = KeyMapUtils.hasShortcutModifiers(metaState) ||
            KeyMapUtils.protocolMaskHasShortcuts(mask)
        val injectionMeta = metaState or KeyMapUtils.androidMetaFromProtocolMask(mask)
        when (val resolved = KeysymResolver.resolve(
            keysym,
            scancode,
            isDown,
            shortcutModifiers = shortcutModifiers,
        )) {
            is KeysymAction.KeyEventAction -> {
                KeysymInjection.applyKeyEventAction(
                    action = resolved,
                    isDown = isDown,
                    metaState = metaState,
                    onMetaStateChanged = { metaState = it },
                ) { keyEventAction, keyCode, updatedMetaState ->
                    svc.injectKeyEvent(
                        keyEventAction,
                        keyCode,
                        resolved.scanCode,
                        updatedMetaState or KeyMapUtils.androidMetaFromProtocolMask(mask),
                    )
                }
            }
            is KeysymAction.Text -> {
                if (!injectTextOrLog(svc, resolved.char, keysym)) {
                    injectPhysicalFallback(svc, scancode, isDown, injectionMeta)
                }
            }
            is KeysymAction.Ignore -> Unit
        }
    }

    private fun handleKeyRepeat(
        svc: IInputInjector,
        keysym: Int,
        mask: Int,
        button: Int,
        count: Int,
    ) {
        if (keysym == NUM_LOCK_KEY_ID) return
        val scancode = scanCodeDecoder.decodeKeyEvent(button, keysym, isDown = true)
        if (!altGr.isTyping(button) && !typesKeypadText(keysym, mask) && scancode != 0 &&
            svc.injectHidKey(scancode, true)
        ) {
            return
        }
        val shortcutModifiers = KeyMapUtils.hasShortcutModifiers(metaState) ||
            KeyMapUtils.protocolMaskHasShortcuts(mask)
        val injectionMeta = metaState or KeyMapUtils.androidMetaFromProtocolMask(mask)
        when (val resolved = KeysymResolver.resolve(
            keysym,
            scancode,
            isDown = true,
            shortcutModifiers = shortcutModifiers,
        )) {
            is KeysymAction.KeyEventAction -> {
                repeat(count) {
                    svc.injectKeyEvent(
                        KeyEvent.ACTION_DOWN,
                        resolved.keyCode,
                        resolved.scanCode,
                        injectionMeta,
                    )
                }
            }
            is KeysymAction.Text -> {
                var injected = true
                repeat(count) {
                    if (!injectTextOrLog(svc, resolved.char, keysym)) injected = false
                }
                if (!injected) {
                    injectPhysicalFallback(svc, scancode, isDown = true, injectionMeta)
                }
            }
            is KeysymAction.Ignore -> Unit
        }
    }

    /** Keypad digits are typed as text, not sent as a keypad key Android reads with Num Lock off (#82). */
    private fun typesKeypadText(keysym: Int, mask: Int): Boolean =
        KeysymResolver.keypadText(keysym) != null &&
            !KeyMapUtils.hasShortcutModifiers(metaState) && !KeyMapUtils.protocolMaskHasShortcuts(mask)

    private fun clearPressedKeys() {
        scanCodeDecoder.clearPressedKeys()
        altGr.clear()
    }

    private fun injectTextOrLog(svc: IInputInjector, char: String, keysym: Int): Boolean {
        if (svc.injectText(char)) return true
        val ime = InputLeafIME.getInstance()
        if (ime != null) {
            ime.commitText(char)
            return true
        }
        // Never log the character: shared debug logs must not contain what was typed.
        Log.e(TAG, "injectText failed for a character")
        return false
    }

    private fun injectPhysicalFallback(
        svc: IInputInjector,
        scancode: Int,
        isDown: Boolean,
        metaState: Int,
    ) {
        val keyCode = KeyMapUtils.scancodeToAndroidKeyCode(scancode)
        if (keyCode == KeyEvent.KEYCODE_UNKNOWN) return
        val action = if (isDown) KeyEvent.ACTION_DOWN else KeyEvent.ACTION_UP
        svc.injectKeyEvent(action, keyCode, scancode, metaState)
    }

    private fun inputLeapButtonToAndroid(buttonId: Int): Int {
        return when (buttonId) {
            1 -> MotionEvent.BUTTON_PRIMARY
            2 -> MotionEvent.BUTTON_TERTIARY
            3 -> MotionEvent.BUTTON_SECONDARY
            4 -> MotionEvent.BUTTON_BACK
            5 -> MotionEvent.BUTTON_FORWARD
            else -> 0
        }
    }

    private fun inputLeapButtonToHid(buttonId: Int): Int {
        return when (buttonId) {
            1 -> HidMouse.BUTTON_LEFT
            3 -> HidMouse.BUTTON_RIGHT
            2 -> HidMouse.BUTTON_MIDDLE
            // Deskflow/Input Leap kButtonExtra0 and kButtonExtra1: the side buttons.
            4 -> HidMouse.BUTTON_BACK
            5 -> HidMouse.BUTTON_FORWARD
            else -> 0
        }
    }
}
