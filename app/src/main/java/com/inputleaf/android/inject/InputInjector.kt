package com.inputleaf.android.inject

import android.view.Display
import com.inputleaf.android.model.InputLeapEvent
import com.inputleaf.android.privilege.PrivilegeKind

interface InputInjector {
    suspend fun connect(): Boolean
    fun send(event: InputLeapEvent)
    fun disconnect()

    /** Called after each new server handshake, before input events from that connection. */
    fun onNewConnection() {}
    fun isAvailable(): Boolean
    val name: String
    fun privilegeKind(): PrivilegeKind = PrivilegeKind.NONE
    fun setHidKeyboardAttached(attached: Boolean) {}
    fun setHidMouseAttached(attached: Boolean) {}

    /** Release held keys and buttons when the pointer leaves but the devices stay attached. */
    fun releaseHeldInput() {}
    fun usesNativePointer(): Boolean = false
    fun nativePointerState(): NativePointerState = NativePointerState.NONE
    fun expectsNativePointer(): Boolean = false
    fun setOnNativePointerStateChanged(listener: ((NativePointerState) -> Unit)?) {}
    fun updateScreenSize(width: Int, height: Int) {}

    /**
     * The display the pointer moves on: a plugged-in monitor when Android put this injector's
     * mouse there, else the phone (#112). Blocking; call off the main thread.
     */
    fun pointerDisplayId(): Int = Display.DEFAULT_DISPLAY

    /** Android moved the pointer to another display, or its resolution changed. Call after [updateScreenSize]; blocking. */
    fun onPointerDisplayChanged() {}
    fun updatePointerSpeed(speed: Int) {}

    /** Wheel distance as a percentage of what the server sends; see [ScrollSpeed]. */
    fun setScrollSpeed(percent: Int) {}

    /** Device clipboard text if it changed and this injector may read it; null otherwise. */
    fun readClipboardTextIfChanged(): String? = null

    /**
     * Writes [text] and/or the image at [uri] ([mimeType]; shell must already be granted read
     * access) as shell without the "Copied" overlay (#99); false means the caller should write it.
     */
    fun writeClipboard(text: String?, uri: String?, mimeType: String?): Boolean = false

    /**
     * Privileged HID only. Picks the relative mouse, the absolute pen, or no pointer device
     * ([PointerDevice.SIMPLE]). A live session closes the current device and switches.
     */
    fun setPointerDevice(device: PointerDevice) {}

    /** Cursor entered at (x, y) in screen coords — snap the native pointer there. */
    fun onHidMouseEnter(x: Int, y: Int) {}

    /** Cursor left this screen. Marks the current HID target stale for a later detach. */
    fun onHidMouseLeave() {}
}
