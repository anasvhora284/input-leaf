// IInputInjector.aidl
package com.inputleaf.android.shizuku;

/**
 * AIDL interface for injecting input events via Shizuku.
 * This service runs with shell (ADB) privileges and can call InputManager.injectInputEvent().
 *
 * TRANSACTION CODE STABILITY:
 * All new methods MUST strictly be appended to the end of this interface.
 * AIDL generates integer transaction codes sequentially based on method declaration order.
 * Inserting methods in the middle breaks binary compatibility between a running injector
 * service and an updated client app (Issue #52).
 */
interface IInputInjector {
    /**
     * Inject a mouse/touch motion event.
     * @param action MotionEvent action (ACTION_DOWN, ACTION_MOVE, ACTION_UP, etc.)
     * @param x X coordinate
     * @param y Y coordinate  
     * @param buttonState Mouse button state (BUTTON_PRIMARY, BUTTON_SECONDARY, etc.)
     * @return true if injection succeeded
     */
    boolean injectMotionEvent(int action, float x, float y, int buttonState);
    
    /**
     * Inject a scroll event (mouse wheel).
     * @param x X coordinate
     * @param y Y coordinate
     * @param hScroll Horizontal scroll amount (-1 to 1)
     * @param vScroll Vertical scroll amount (-1 to 1)
     * @return true if injection succeeded
     */
    boolean injectScrollEvent(float x, float y, float hScroll, float vScroll);
    
    /**
     * Inject a key event (keyboard).
     * @param action KeyEvent action (ACTION_DOWN or ACTION_UP)
     * @param keyCode Android KeyEvent keycode
     * @param scanCode Hardware scan code (Linux input event code, e.g. 125 for KEY_LEFTMETA)
     * @param metaState Modifier state (CTRL, ALT, SHIFT, etc.)
     * @return true if injection succeeded
     */
    boolean injectKeyEvent(int action, int keyCode, int scanCode, int metaState);

    /**
     * Inject printable text (for non-Latin keyboard layouts).
     * @param text UTF-8 text to inject
     * @return true if injection succeeded
     */
    boolean injectText(String text);

    /**
     * Register a real HID keyboard on /dev/uhid so Android treats keys as hardware input.
     * Idempotent while already open.
     */
    boolean openVirtualKeyboard();

    /**
     * Destroy the HID keyboard. Android then sees the physical keyboard disconnect.
     */
    void closeVirtualKeyboard();

    /**
     * Send a key through the HID keyboard.
     * @return false when unmapped or the keyboard is not open, so the caller can fall back
     */
    boolean injectHidKey(int evdevCode, boolean isDown);

    /**
     * Release every held HID key so a leave/disconnect cannot stick a key down.
     */
    void releaseHidKeys();

    /**
     * Register a real HID mouse on /dev/uhid so Android treats motion as hardware input.
     * Idempotent while already open.
     */
    boolean openVirtualMouse();

    /**
     * Destroy the HID mouse. Android then sees the physical mouse disconnect.
     */
    void closeVirtualMouse();

    /**
     * Send a relative motion report through the HID mouse.
     * @return false when the mouse is not open, so the caller can fall back
     */
    boolean injectHidMouse(int dx, int dy, int buttons, int wheel);
    
    /**
     * Store the InputLeap Enter coords on the injector process so [openVirtualMouse] can
     * warp the pointer itself right after UHID OPEN. Must run in the process that owns
     * the /dev/uhid fd: warping from the client loses the race against AOSP seeding a
     * new pointer at display centre, which strands the cursor for the whole session.
     */
    void onHidMouseEnter(int x, int y, int maxX, int maxY, int pointerSpeed);

    /**
     * Drop a stored Enter so a later CREATE2 cannot replay stale coordinates.
     */
    void onHidMouseLeave();

    /**
     * True when the most recent [openVirtualMouse] actually created the device and
     * emitted the stored Enter warp itself. False when that call hit the idempotent
     * "already open" branch, so the caller must send its own snap. Clears on read.
     */
    boolean consumeEnterWarpApplied();

    /**
     * Hand the injector a binder owned by the client process so it can watch for that
     * process dying. Without it, an app that is force-stopped or crashes while HID
     * devices are attached leaves them registered on /dev/uhid: the teardown calls
     * never arrive, and Android keeps believing a physical keyboard is connected.
     */
    void attachClient(IBinder token);

    /**
     * Destroy the service and release resources.
     */
    void destroy();

    /** Register the absolute HID pen Android treats as a drawing tablet. */
    boolean openVirtualPen();

    /** Destroy the HID pen. */
    void closeVirtualPen();

    /** Send an absolute pen report in screen pixels. [right] is a right-click, not the pen's barrel button. */
    boolean injectHidPen(int x, int y, int maxX, int maxY, boolean inRange, boolean tip, boolean right);

    /**
     * Send a relative motion report with both wheels. Appended last so the transaction
     * codes of every earlier method stay stable.
     */
    boolean injectHidMouseScroll(int dx, int dy, int buttons, int wheel, int hWheel);

    /**
     * The device clipboard text if it changed since the last call, else null. Read here
     * because the shell/root injector may read the clipboard in the background and the
     * app may not.
     */
    String readClipboardTextIfChanged();

    /**
     * The XScale Android applies to the virtual mouse's counts (1.75 on OnePlus's Android 16),
     * read once the mouse is listed. 0 when unknown (#88).
     */
    double getCursorScale();

    /**
     * Send a relative motion report through the HID mouse. Returns System.nanoTime() just
     * before the write (Android timestamps the event within microseconds), or 0 when the
     * mouse is not open. The app's acceleration model needs that time (#88).
     */
    long moveHidMouse(int dx, int dy, int buttons);

    /**
     * This process's own recent log lines (shell or root may read logs; the app may only read
     * its own), for the in-app "Share debug logs".
     */
    String readLogs(int maxLines);

    /**
     * Put plain text on the device clipboard as com.android.shell with SystemUI's overlay
     * suppressed, so a server clipboard change does not pop up "Copied" every time (#99).
     * @return false when it could not (the hidden IClipboard call or root's shell helper failed), so the
     *         caller falls back to writing the clip from the app
     */
    boolean writeClipboardText(String text);

    /**
     * Like [writeClipboardText] but also carries an image: [uri] is a content:// URI of [mimeType]
     * the app has already granted to com.android.shell. [text] and [uri] may each be null, not both.
     */
    boolean writeClipboard(String text, String uri, String mimeType);

    /** The display Android puts the mouse pointer on: a plugged-in monitor's id, else 0 (#112). */
    int getPointerDisplayId();

    /** Pixels the app sees per panel pixel: under 1 when the screen resolution is lowered. 0 when unknown. */
    double getResolutionScale();
}
