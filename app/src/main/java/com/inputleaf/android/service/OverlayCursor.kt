package com.inputleaf.android.service

import android.content.Context
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.drawable.Drawable
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.View
import android.view.WindowManager
import android.widget.ImageView
import kotlin.math.hypot

/**
 * Input Leaf's cursor window plus the ring and trail of [PointerAids], for the two overlay hosts
 * (CursorOverlayService, AccessibilityInputService). Main thread only.
 *
 * When Android draws its own pointer, the arrow is left out and only the ring and trail show.
 *
 * Android 12+ blocks a click that lands under two of an app's overlay windows, so the ring is part
 * of the cursor's window and a trail copy is hidden as soon as the pointer is over it. The copies
 * stay where they are put instead of gliding along, which also suits a slow e-ink screen.
 */
class OverlayCursor(
    private val context: Context,
    private val windowManager: WindowManager,
    private val windowType: Int,
) {
    private var look = CursorLook()
    private var aids = PointerAids()
    private var view: ImageView? = null
    private val trail = mutableListOf<ImageView>()
    private var nextTrail = 0
    private var dropX = Float.NaN
    private var dropY = Float.NaN
    private var x = 0f
    private var y = 0f
    private var visible = false
    private var arrow = true

    private val handler = Handler(Looper.getMainLooper())
    private val onStopped = Runnable {
        clearTrail()
        if (aids.stopRing) setRing(true)
    }
    private val onRingDone = Runnable { setRing(false) }

    private val density get() = context.resources.displayMetrics.density
    private val cursorSize get() = look.windowSizePx(density)
    private val ringRadius get() = RING_RADIUS_DP * density
    /** Room for the ring on every side of the arrow. */
    private val padding get() = if (aids.stopRing) (ringRadius + RING_STROKE_DP * density).toInt() else 0

    fun setLook(value: CursorLook) {
        look = value
        rebuild()
    }

    fun setAids(value: PointerAids) {
        if (value == aids) return
        aids = value
        rebuild()
    }

    /** Creates the windows ahead of the first show, or again after they were removed. */
    fun prepare() {
        if (view != null) return
        // Windows of one type stack in the order they were added: the trail goes below the arrow.
        if (aids.trail) repeat(TRAIL_COPIES) { add(CursorOverlayView.create(context, look), 0)?.let(trail::add) }
        view = add(CursorOverlayView.create(context, look), padding)?.apply {
            setPadding(padding, padding, padding, padding)
        }
        if (view == null) removeWindows() else apply()
    }

    /** Fresh windows, which also puts them above any window of the same type. */
    fun rebuild() {
        if (view == null) return
        remove()
        prepare()
    }

    fun remove() {
        handler.removeCallbacksAndMessages(null)
        removeWindows()
    }

    private fun removeWindows() {
        (trail + listOfNotNull(view)).forEach { v -> runCatching { windowManager.removeViewImmediate(v) } }
        trail.clear()
        view = null
        dropX = Float.NaN
    }

    fun show(arrow: Boolean) {
        visible = true
        this.arrow = arrow
        prepare()
        apply()
    }

    fun hide() {
        visible = false
        handler.removeCallbacksAndMessages(null)
        clearTrail()
        apply()
    }

    fun move(x: Float, y: Float) {
        if (x == this.x && y == this.y) return
        this.x = x
        this.y = y
        if (visible && aids.drawn) {
            handler.removeCallbacksAndMessages(null)
            if (view?.foreground != null) setRing(false)
            if (aids.trail) leaveTrail()
            handler.postDelayed(onStopped, STOPPED_AFTER_MS)
        }
        // Without the arrow there is nothing in the window until the ring shows.
        if (arrow) place()
    }

    private fun apply() {
        val v = view ?: return
        val ring = v.foreground != null && visible
        if (!ring) v.foreground = null
        v.imageAlpha = if (arrow) 255 else 0
        v.visibility = if (visible && (arrow || ring)) View.VISIBLE else View.INVISIBLE
        place()
    }

    private fun setRing(on: Boolean) {
        val v = view ?: return
        val (tipX, tipY) = look.hotspot.tipInWindow(cursorSize)
        // The view is flipped for a mirrored cursor, and its foreground with it.
        val drawX = if (look.hotspot.mirrored) cursorSize - tipX else tipX
        v.foreground = if (on) Ring(padding + drawX, padding + tipY, ringRadius, RING_STROKE_DP * density) else null
        apply()
        if (on) handler.postDelayed(onRingDone, RING_SHOWN_MS)
    }

    private fun leaveTrail() {
        if (dropX.isNaN()) {
            dropX = x
            dropY = y
            return
        }
        if (hypot(x - dropX, y - dropY) >= cursorSize * TRAIL_SPACING && trail.isNotEmpty()) {
            val copy = trail[nextTrail]
            nextTrail = (nextTrail + 1) % trail.size
            place(copy, dropX, dropY, 0)
            copy.visibility = View.VISIBLE
            dropX = x
            dropY = y
        }
        trail.forEach { copy ->
            val at = copy.layoutParams as WindowManager.LayoutParams
            val over = x >= at.x && x <= at.x + at.width && y >= at.y && y <= at.y + at.height
            if (over) copy.visibility = View.INVISIBLE
        }
    }

    private fun clearTrail() {
        trail.forEach { it.visibility = View.INVISIBLE }
        dropX = Float.NaN
    }

    private fun place() = view?.let { place(it, x, y, padding) }

    private fun place(v: View, x: Float, y: Float, padding: Int) {
        val params = v.layoutParams as? WindowManager.LayoutParams ?: return
        CursorOverlayView.place(params, look, x, y, padding)
        runCatching { windowManager.updateViewLayout(v, params) }
            .onFailure { Log.w(TAG, "Failed to move the cursor: ${it.message}") }
    }

    private fun add(v: ImageView, padding: Int): ImageView? = runCatching {
        windowManager.addView(v, CursorOverlayView.layoutParams(context, windowType, look, x, y, padding))
        v
    }.onFailure { Log.e(TAG, "Failed to add cursor overlay", it) }.getOrNull()

    /** Black between two white lines, so it shows on any background and on a grey e-ink screen. */
    private class Ring(val cx: Float, val cy: Float, val radius: Float, val stroke: Float) : Drawable() {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }

        override fun draw(canvas: Canvas) {
            paint.color = android.graphics.Color.WHITE
            paint.strokeWidth = stroke * 2
            canvas.drawCircle(cx, cy, radius, paint)
            paint.color = android.graphics.Color.BLACK
            paint.strokeWidth = stroke
            canvas.drawCircle(cx, cy, radius, paint)
        }

        override fun setAlpha(alpha: Int) = Unit
        override fun setColorFilter(colorFilter: ColorFilter?) = Unit
        @Deprecated("Deprecated in Java")
        override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
    }

    private companion object {
        const val TAG = "OverlayCursor"
        const val STOPPED_AFTER_MS = 150L
        const val RING_SHOWN_MS = 1500L
        const val RING_RADIUS_DP = 26f
        const val RING_STROKE_DP = 4f
        const val TRAIL_COPIES = 4
        /** Cursor sizes between copies; far enough that a new copy never covers the pointer. */
        const val TRAIL_SPACING = 1.2f
    }
}
