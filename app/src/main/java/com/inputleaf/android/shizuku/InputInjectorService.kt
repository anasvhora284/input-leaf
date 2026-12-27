package com.inputleaf.android.shizuku

import android.os.SystemClock
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import com.inputleaf.android.shizuku.uhid.HidKeyboard
import com.inputleaf.android.shizuku.uhid.HidMouse
import com.inputleaf.android.shizuku.uhid.HidMouseEnterWarp
import com.inputleaf.android.shizuku.uhid.HidPen
import com.inputleaf.android.shizuku.uhid.CursorScale
import com.inputleaf.android.shizuku.uhid.CursorScaleReader
import com.inputleaf.android.shizuku.uhid.MousePointerCompensation
import com.inputleaf.android.shizuku.uhid.UhidChannel

/**
 * Privileged injector stub. Shizuku runs it as a UserService with shell privileges.
 * [com.inputleaf.android.privilege.RootInputInjectorService] hosts the same stub at uid 0;
 * root's only job is opening `/dev/uhid`, and enter/leave/HID reports stay these AIDL calls.
 *
 * This service can call InputManager.injectInputEvent() because the shell user
 * has the INJECT_EVENTS permission.
 */
class InputInjectorService : IInputInjector.Stub {

    /** Seam so the UHID lifecycle can be exercised without a real `/dev/uhid`. */
    private val openChannel: () -> UhidChannel?

    /**
     * True when this stub is the whole process (Shizuku UserService, app_process fallback):
     * it then exits once its client is gone. Root's libsu daemon stays warm on purpose.
     */
    private val ownsProcess: Boolean

    /**
     * Whether Android lists the named input device yet; null skips the wait (tests, or an
     * input manager that can't list devices).
     */
    private val androidHasDevice: (String) -> Boolean?

    /** Shizuku instantiates this by reflection; the process exists only for this stub. */
    constructor() : this(ownsProcess = true, openChannel = { UhidChannel.openHandle() }) {
        InjectorProcess.killOrphanedSiblings()
    }

    constructor(ownsProcess: Boolean) : this(ownsProcess, { UhidChannel.openHandle() })

    private constructor(ownsProcess: Boolean, openChannel: () -> UhidChannel?) :
        this(ownsProcess, androidHasDevice = null, readCursorScale = CursorScaleReader::read, openChannel = openChannel)

    /** [androidHasDevice] null asks this process's input manager; tests pass their own. */
    internal constructor(
        ownsProcess: Boolean = false,
        androidHasDevice: ((String) -> Boolean?)? = { null },
        readCursorScale: (String) -> CursorScale? = { null },
        openChannel: () -> UhidChannel?,
    ) {
        this.openChannel = openChannel
        this.readCursorScale = readCursorScale
        this.ownsProcess = ownsProcess
        this.androidHasDevice = androidHasDevice ?: { name -> HiddenInputManager.hasDevice(inputManager, name) }
    }

    /**
     * Shizuku's unbindUserService(remove = true) sends this transaction and expects the
     * process to exit. Without it Shizuku drops the record but the process lives on, and
     * the next bind starts another one: every session left a root process behind.
     */
    override fun onTransact(code: Int, data: android.os.Parcel, reply: android.os.Parcel?, flags: Int): Boolean {
        if (code == InjectorProcess.SHIZUKU_DESTROY_TRANSACTION) {
            destroy()
            return true
        }
        return super.onTransact(code, data, reply, flags)
    }

    private val inputManager: HiddenInputManager.Target? =
        try {
            HiddenInputManager.resolve()
        } catch (e: Throwable) {
            android.util.Log.e("InputInjectorService", "Failed to resolve InputManager", e)
            null
        }
    
    companion object {
        private const val KEYBOARD_DEVICE_NAME = "Input Leaf Keyboard HID"
        private const val MOUSE_DEVICE_NAME = "Input Leaf Mouse HID"
        private const val ANDROID_DEVICE_TIMEOUT_MS = 1_000L
        private const val ANDROID_DEVICE_POLL_MS = 10L
        private const val RESOLUTION_TIMEOUT_MS = 2_000L
        private const val VENDOR_ID = 0x1209
        private const val PRODUCT_KEYBOARD = 0x0001
        private const val PRODUCT_MOUSE = 0x0002
        private const val UNIQ_KEYBOARD = "inputleaf-kbd"
        private const val UNIQ_MOUSE = "inputleaf-mouse"
        // Injection mode: async (don't wait for injection to complete)
        private const val INJECT_INPUT_EVENT_MODE_ASYNC = 0
        // Wait until the system reports whether text injection was accepted.
        private const val INJECT_INPUT_EVENT_MODE_WAIT_FOR_RESULT = 1
        
        // Mouse pointer properties
        private val POINTER_PROPERTIES = arrayOf(
            MotionEvent.PointerProperties().apply {
                id = 0
                toolType = MotionEvent.TOOL_TYPE_MOUSE
            }
        )

        private val PEN_PROPERTIES = arrayOf(
            MotionEvent.PointerProperties().apply {
                id = 0
                toolType = MotionEvent.TOOL_TYPE_STYLUS
            }
        )
    }
    
    private var lastDownTime: Long = 0
    
    override fun injectMotionEvent(action: Int, x: Float, y: Float, buttonState: Int): Boolean {
        return try {
            val now = SystemClock.uptimeMillis()
            
            // Track down time for proper event sequencing
            if (action == MotionEvent.ACTION_DOWN || 
                action == MotionEvent.ACTION_BUTTON_PRESS) {
                lastDownTime = now
            }
            
            val pointerCoords = arrayOf(
                MotionEvent.PointerCoords().apply {
                    this.x = x
                    this.y = y
                    pressure = 1.0f
                    size = 1.0f
                }
            )
            
            val event = MotionEvent.obtain(
                lastDownTime,      // downTime
                now,               // eventTime
                action,            // action
                1,                 // pointerCount
                POINTER_PROPERTIES,
                pointerCoords,
                0,                 // metaState
                buttonState,       // buttonState
                1.0f,              // xPrecision
                1.0f,              // yPrecision
                0,                 // deviceId (0 = virtual)
                0,                 // edgeFlags
                InputDevice.SOURCE_MOUSE,
                0                  // flags
            )
            
            val result = HiddenInputManager.inject(
                inputManager,
                event,
                INJECT_INPUT_EVENT_MODE_ASYNC
            )

            event.recycle()
            result
        } catch (e: Exception) {
            android.util.Log.e("InputInjectorService", "Failed to inject motion event", e)
            false
        }
    }
    
    override fun injectScrollEvent(x: Float, y: Float, hScroll: Float, vScroll: Float): Boolean {
        return try {
            val now = SystemClock.uptimeMillis()
            // Android 16 drops anything but pen events while the pen hovers (#89). STYLUS alone,
            // not with MOUSE: a mouse event is aimed at the cursor position, which we can't set.
            val asPen = synchronized(penLock) { pen != null }
            
            val pointerCoords = arrayOf(
                MotionEvent.PointerCoords().apply {
                    this.x = x
                    this.y = y
                    pressure = 0f
                    size = 0f
                    setAxisValue(MotionEvent.AXIS_HSCROLL, hScroll)
                    setAxisValue(MotionEvent.AXIS_VSCROLL, vScroll)
                }
            )
            
            val event = MotionEvent.obtain(
                now,               // downTime
                now,               // eventTime
                MotionEvent.ACTION_SCROLL,
                1,                 // pointerCount
                if (asPen) PEN_PROPERTIES else POINTER_PROPERTIES,
                pointerCoords,
                0,                 // metaState
                0,                 // buttonState
                1.0f,              // xPrecision
                1.0f,              // yPrecision
                0,                 // deviceId
                0,                 // edgeFlags
                if (asPen) InputDevice.SOURCE_STYLUS else InputDevice.SOURCE_MOUSE,
                0                  // flags
            )
            
            val result = HiddenInputManager.inject(
                inputManager,
                event,
                INJECT_INPUT_EVENT_MODE_ASYNC
            )

            event.recycle()
            result
        } catch (e: Exception) {
            android.util.Log.e("InputInjectorService", "Failed to inject scroll event", e)
            false
        }
    }
    
    override fun injectKeyEvent(action: Int, keyCode: Int, scanCode: Int, metaState: Int): Boolean {
        return try {
            val now = SystemClock.uptimeMillis()
            
            val event = KeyEvent(
                now,        // downTime
                now,        // eventTime
                action,     // action (ACTION_DOWN or ACTION_UP)
                keyCode,    // keyCode
                0,          // repeat
                metaState,  // metaState (modifiers)
                -1,         // deviceId (-1 = virtual device)
                scanCode,   // scanCode (Linux input event code)
                KeyEvent.FLAG_FROM_SYSTEM,
                InputDevice.SOURCE_KEYBOARD
            )
            
            HiddenInputManager.inject(
                inputManager,
                event,
                INJECT_INPUT_EVENT_MODE_ASYNC
            )
        } catch (e: Exception) {
            android.util.Log.e("InputInjectorService", "Failed to inject key event", e)
            false
        }
    }

    override fun injectText(text: String): Boolean {
        if (text.isEmpty()) {
            return true
        }
        return try {
            // `adb shell input text` maps characters through KeyCharacterMap, which has
            // no Cyrillic/Gujarati keys on a typical device and exits non-zero. Inject a
            // KEYCODE_UNKNOWN ACTION_MULTIPLE event with the Unicode string instead.
            val now = SystemClock.uptimeMillis()
            val event = KeyEvent(now, text, -1, KeyEvent.FLAG_FROM_SYSTEM)
            event.source = InputDevice.SOURCE_KEYBOARD
            HiddenInputManager.inject(
                inputManager,
                event,
                INJECT_INPUT_EVENT_MODE_WAIT_FOR_RESULT
            )
        } catch (e: Exception) {
            android.util.Log.e("InputInjectorService", "Failed to inject text", e)
            false
        }
    }

    private val keyboardLock = Any()
    private val mouseLock = Any()
    private var uhidKeyboardChannel: UhidChannel? = null
    private var keyboard: HidKeyboard? = null
    private var uhidMouseChannel: UhidChannel? = null
    private var mouse: HidMouse? = null
    private val mouseEnterWarp = HidMouseEnterWarp()
    /** Guarded by [mouseLock]. True only while an [openVirtualMouse] that created the device warped. */
    private var lastOpenWarpApplied = false

    private val readCursorScale: (String) -> CursorScale?

    /** How Android scales our mouse (#88); null until known. */
    @Volatile private var cursorScale: CursorScale? = null

    override fun openVirtualKeyboard(): Boolean = synchronized(keyboardLock) {
        if (keyboard != null) return true
        val channel = openChannel() ?: return false
        return try {
            val startedAt = android.os.SystemClock.uptimeMillis()
            channel.createDevice(
                KEYBOARD_DEVICE_NAME,
                HidKeyboard.DESCRIPTOR,
                vendor = VENDOR_ID,
                product = PRODUCT_KEYBOARD,
                uniq = UNIQ_KEYBOARD,
            )
            uhidKeyboardChannel = channel
            keyboard = HidKeyboard(channel)
            android.util.Log.i(
                "InputInjectorService",
                "HID keyboard connected in ${android.os.SystemClock.uptimeMillis() - startedAt}ms pid=${android.os.Process.myPid()}",
            )
            true
        } catch (e: Exception) {
            android.util.Log.w("InputInjectorService", "HID keyboard create failed", e)
            runCatching { channel.close() }
            false
        }
    }

    override fun closeVirtualKeyboard() {
        synchronized(keyboardLock) {
            runCatching { keyboard?.releaseAll() }
            runCatching { uhidKeyboardChannel?.close() }
            uhidKeyboardChannel = null
            keyboard = null
        }
        android.util.Log.i("InputInjectorService", "HID keyboard disconnected")
    }

    override fun injectHidKey(evdevCode: Int, isDown: Boolean): Boolean =
        synchronized(keyboardLock) { keyboard }?.key(evdevCode, isDown) ?: false

    override fun releaseHidKeys() {
        synchronized(keyboardLock) { keyboard }?.releaseAll()
    }

    override fun openVirtualMouse(): Boolean = synchronized(mouseLock) {
        if (mouse != null) {
            // No CREATE2, so no warp was emitted; the client must send its own snap.
            lastOpenWarpApplied = false
            android.util.Log.i("InputInjectorService", "HID mouse already open (idempotent)")
            return true
        }
        // Android lists a closed mouse a little longer, and the new one has the same name.
        awaitAndroidDevice(MOUSE_DEVICE_NAME, listed = false)
        val channel = openChannel() ?: return false
        return try {
            val startedAt = android.os.SystemClock.uptimeMillis()
            channel.createDevice(
                MOUSE_DEVICE_NAME,
                HidMouse.DESCRIPTOR,
                vendor = VENDOR_ID,
                product = PRODUCT_MOUSE,
                uniq = UNIQ_MOUSE,
            )
            uhidMouseChannel = channel
            val hidMouse = HidMouse(channel)
            mouse = hidMouse
            MousePointerCompensation.legacyAcceleration = MousePointerCompensation.usesLegacyAcceleration()
            val pending = mouseEnterWarp.pending
            awaitAndroidDevice(MOUSE_DEVICE_NAME)
            // Read for every new mouse: Android 16 scales by the pointer display's density, so a
            // monitor's differs from the phone's (#112). A failed read keeps the last one.
            readCursorScaleFor(pending)?.let {
                cursorScale = it
                MousePointerCompensation.cursorScale = it.counts
                MousePointerCompensation.resolutionScale = it.resolution
                android.util.Log.i("InputInjectorService", "HID mouse cursor scale ${it.counts}, resolution scale ${it.resolution}")
            }
            // Holds mouseLock through the warp's pause, so no other report lands mid-warp.
            val warp = mouseEnterWarp.applyIfPending(hidMouse)
            lastOpenWarpApplied = warp.complete
            android.util.Log.i(
                "InputInjectorService",
                "HID mouse connected in ${android.os.SystemClock.uptimeMillis() - startedAt}ms pid=${android.os.Process.myPid()}",
            )
            if (pending != null) {
                android.util.Log.i(
                    "InputInjectorService",
                    "HID mouse enter warp via corner to ${pending.x},${pending.y} speed=${pending.pointerSpeed} " +
                        "${if (lastOpenWarpApplied) "applied" else "incomplete"} hidReports=${warp.written}",
                )
            }
            true
        } catch (e: Exception) {
            android.util.Log.w("InputInjectorService", "HID mouse create failed", e)
            lastOpenWarpApplied = false
            uhidMouseChannel = null
            mouse = null
            runCatching { channel.close() }
            false
        }
    }

    /**
     * The kernel reports the new device ready before InputReader has opened it, and a warp
     * sent in that gap is dropped: the pointer then appears at the screen centre (#88).
     * Wait, bounded, until Android lists the device, or no longer does.
     */
    private fun awaitAndroidDevice(name: String, listed: Boolean = true) {
        val startedAt = System.nanoTime()
        fun elapsedMs() = java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt)
        while (androidHasDevice(name) == !listed && elapsedMs() < ANDROID_DEVICE_TIMEOUT_MS) {
            Thread.sleep(ANDROID_DEVICE_POLL_MS)
        }
        android.util.Log.i(
            "InputInjectorService",
            "$name ${if (listed) "listed" else "gone"} after ${elapsedMs()}ms " +
                "(registered=${androidHasDevice(name)})",
        )
    }

    /** Longest side of the screen the last mouse was opened for. */
    private var lastLongSide = 0

    /**
     * After a resolution change apps hear the new size before Android's input side uses it, and
     * a scale read in between is the old one. Wait, bounded, until both agree. Only when the
     * size is new, so a display where they never agree doesn't slow down every Enter.
     */
    private fun readCursorScaleFor(enter: HidMouseEnterWarp.Pending?): CursorScale? {
        val longSide = enter?.let { maxOf(it.maxX, it.maxY) + 1 } ?: return readCursorScale(MOUSE_DEVICE_NAME)
        val deadline = System.nanoTime() + java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(RESOLUTION_TIMEOUT_MS)
        var scale = readCursorScale(MOUSE_DEVICE_NAME)
        while (longSide != lastLongSide && scale != null && scale.longSide != 0 && scale.longSide != longSide &&
            System.nanoTime() < deadline
        ) {
            Thread.sleep(ANDROID_DEVICE_POLL_MS)
            scale = readCursorScale(MOUSE_DEVICE_NAME)
        }
        lastLongSide = longSide
        return scale
    }

    override fun closeVirtualMouse() {
        synchronized(mouseLock) {
            runCatching { mouse?.releaseAll() }
            runCatching { uhidMouseChannel?.close() }
            uhidMouseChannel = null
            mouse = null
        }
        android.util.Log.i("InputInjectorService", "HID mouse disconnected")
    }

    override fun injectHidMouse(dx: Int, dy: Int, buttons: Int, wheel: Int): Boolean =
        synchronized(mouseLock) { mouse }?.move(dx, dy, buttons, wheel) ?: false

    override fun readLogs(maxLines: Int): String =
        com.inputleaf.android.util.DebugLogs.readLogcat(maxLines, android.os.Process.myPid())

    override fun moveHidMouse(dx: Int, dy: Int, buttons: Int): Long {
        val mouse = synchronized(mouseLock) { mouse } ?: return 0L
        val writtenAt = System.nanoTime()
        return if (mouse.move(dx, dy, buttons, 0)) writtenAt else 0L
    }

    override fun injectHidMouseScroll(dx: Int, dy: Int, buttons: Int, wheel: Int, hWheel: Int): Boolean =
        synchronized(mouseLock) { mouse }?.move(dx, dy, buttons, wheel, hWheel) ?: false

    override fun readClipboardTextIfChanged(): String? = ClipboardAccess.readTextIfChanged()

    override fun writeClipboardText(text: String): Boolean = ClipboardAccess.writeText(text, null, null)

    override fun writeClipboard(text: String?, uri: String?, mimeType: String?): Boolean =
        ClipboardAccess.writeText(text, uri, mimeType)
    
    override fun onHidMouseEnter(x: Int, y: Int, maxX: Int, maxY: Int, pointerSpeed: Int) {
        synchronized(mouseLock) {
            mouseEnterWarp.onEnter(x, y, maxX, maxY, pointerSpeed)
            android.util.Log.i(
                "InputInjectorService",
                "HID mouse enter stored $x,$y max=$maxX,$maxY speed=$pointerSpeed mouseOpen=${mouse != null}",
            )
        }
    }

    override fun onHidMouseLeave() {
        synchronized(mouseLock) { mouseEnterWarp.onLeave() }
    }

    override fun getCursorScale(): Double = cursorScale?.counts ?: 0.0

    override fun getResolutionScale(): Double = cursorScale?.resolution ?: 0.0

    override fun getPointerDisplayId(): Int =
        com.inputleaf.android.shizuku.uhid.PointerDisplayReader.read() ?: android.view.Display.DEFAULT_DISPLAY

    override fun consumeEnterWarpApplied(): Boolean = synchronized(mouseLock) {
        val applied = lastOpenWarpApplied
        lastOpenWarpApplied = false
        applied
    }

    private val clientLock = Any()
    private var clientToken: android.os.IBinder? = null
    private var clientGeneration = 0L
    private var activeDeathRecipient: android.os.IBinder.DeathRecipient? = null

    /**
     * Destroy the UHID devices from inside the process that owns the `/dev/uhid` fds
     * when the client goes away, instead of relying on this process being reaped.
     *
     * The explicit teardown in the client's disconnect() cannot help here: once the
     * client is gone those binder calls throw DeadObjectException and are swallowed, so
     * no UHID_DESTROY is ever written and the devices stay attached for as long as this
     * process lingers -- which on some OEM Shizuku builds is a long time.
     */
    override fun attachClient(token: android.os.IBinder?) {
        if (token == null) return
        synchronized(clientLock) {
            val oldToken = clientToken
            val oldRecipient = activeDeathRecipient
            if (oldToken != null && oldRecipient != null) {
                runCatching { oldToken.unlinkToDeath(oldRecipient, 0) }
            }
            clientGeneration++
            val currentGen = clientGeneration
            clientToken = token

            val recipient = android.os.IBinder.DeathRecipient {
                val shouldDestroy = synchronized(clientLock) {
                    if (clientGeneration != currentGen || clientToken !== token) {
                        android.util.Log.i(
                            "InputInjectorService",
                            "Ignoring stale client death notification (gen $currentGen vs $clientGeneration)",
                        )
                        false
                    } else {
                        clientGeneration++
                        clientToken = null
                        activeDeathRecipient = null
                        true
                    }
                }
                if (shouldDestroy) {
                    android.util.Log.w("InputInjectorService", "Client died; destroying UHID devices")
                    closeVirtualKeyboard()
                    closeVirtualMouse()
                    closeVirtualPen()
                    if (ownsProcess) InjectorProcess.exitSoon()
                }
            }
            activeDeathRecipient = recipient

            // A token that is already dead throws here rather than calling back, so the
            // devices have to be torn down inline.
            val linked = runCatching { token.linkToDeath(recipient, 0) }.isSuccess
            if (!linked) {
                clientToken = null
                activeDeathRecipient = null
                android.util.Log.w("InputInjectorService", "Client token already dead at attach")
                closeVirtualKeyboard()
                closeVirtualMouse()
                closeVirtualPen()
            }
        }
    }

    override fun destroy() {
        synchronized(clientLock) {
            clientGeneration++
            val oldToken = clientToken
            val oldRecipient = activeDeathRecipient
            if (oldToken != null && oldRecipient != null) {
                runCatching { oldToken.unlinkToDeath(oldRecipient, 0) }
            }
            clientToken = null
            activeDeathRecipient = null
        }
        closeVirtualKeyboard()
        closeVirtualMouse()
        closeVirtualPen()
        if (ownsProcess) InjectorProcess.exitSoon()
    }

    private val penLock = Any()
    private var uhidPenChannel: UhidChannel? = null
    private var pen: HidPen? = null

    override fun openVirtualPen(): Boolean = synchronized(penLock) {
        if (pen != null) return true
        val channel = openChannel() ?: return false
        return try {
            channel.createDevice(
                "Input Leaf Pen HID",
                HidPen.descriptor(),
                vendor = VENDOR_ID,
                product = 0x0003,
                uniq = "inputleaf-pen",
            )
            uhidPenChannel = channel
            pen = HidPen(channel)
            android.util.Log.i("InputInjectorService", "HID pen connected")
            true
        } catch (e: Exception) {
            android.util.Log.w("InputInjectorService", "HID pen create failed", e)
            runCatching { channel.close() }
            false
        }
    }

    override fun closeVirtualPen() {
        synchronized(penLock) {
            runCatching { uhidPenChannel?.close() }
            uhidPenChannel = null
            pen = null
        }
    }

    override fun injectHidPen(
        x: Int, y: Int, maxX: Int, maxY: Int, inRange: Boolean, tip: Boolean, right: Boolean,
    ): Boolean = synchronized(penLock) { pen }?.report(x, y, maxX, maxY, inRange, tip, right) ?: false

    internal fun deathRecipientForTest(): android.os.IBinder.DeathRecipient =
        synchronized(clientLock) { activeDeathRecipient ?: android.os.IBinder.DeathRecipient {} }
}
