package com.inputleaf.android.service

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.drawable.Drawable
import android.os.Handler
import android.os.Looper
import android.util.DisplayMetrics
import android.util.Log
import android.view.View
import android.view.WindowManager
import android.widget.ImageView
import androidx.compose.ui.graphics.asAndroidPath
import androidx.compose.ui.graphics.vector.PathParser
import kotlin.math.hypot

/**
 * Input Leaf's cursor window plus the ripple and trail of [PointerAids], for the two overlay hosts
 * (CursorOverlayService, AccessibilityInputService). Main thread only.
 *
 * When Android draws its own pointer, the arrow is left out and only the ripple and trail show.
 *
 * Android 12+ blocks a click that lands under two of an app's overlay windows, so the ripple is part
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
        if (aids.stopRipple) setRipple(true)
    }
    private val onRippleDone = Runnable { setRipple(false) }
    private var animator: ValueAnimator? = null
    private val outlines = mutableMapOf<CursorHotspot, Path>()

    private val density get() = context.resources.displayMetrics.density
    private val cursorSize get() = look.windowSizePx(density)
    /** Room for the ripple on every side of the arrow. */
    private val padding get() =
        if (aids.stopRipple) (cursorSize * RIPPLE_ROOM + RIPPLE_STROKE_DP * density).toInt() else 0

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
            if (view?.foreground != null) setRipple(false)
            if (aids.trail) leaveTrail()
            handler.postDelayed(onStopped, STOPPED_AFTER_MS)
        }
        // Without the arrow there is nothing in the window until the ripple shows.
        if (arrow) place()
    }

    private fun apply() {
        val v = view ?: return
        val ripple = v.foreground != null && visible
        if (!ripple) {
            animator?.cancel()
            v.foreground = null
        }
        v.imageAlpha = if (arrow) 255 else 0
        v.scaleX = if (arrow && look.hotspot.mirrored) -1f else 1f
        v.visibility = if (visible && (arrow || ripple)) View.VISIBLE else View.INVISIBLE
        place()
    }

    private fun setRipple(on: Boolean) {
        val v = view ?: return
        animator?.cancel()
        v.foreground = null
        if (on) {
            val shape = if (arrow) look.hotspot else CursorHotspot.DEFAULT
            // Android sizes its own arrow for the screen's built-in density, not the chosen display size.
            val size = if (arrow) cursorSize.toFloat() else
                ANDROID_POINTER_DP * DisplayMetrics.DENSITY_DEVICE_STABLE / DisplayMetrics.DENSITY_DEFAULT
            val (tipX, tipY) = look.hotspot.tipInWindow(cursorSize)
            // A mirrored cursor's view is flipped, and its foreground with it.
            val drawX = if (shape.mirrored) cursorSize - tipX else tipX
            val ripple = Ripple(outline(shape), size, padding + drawX, padding + tipY, RIPPLE_STROKE_DP * density)
            v.foreground = ripple
            // With animations off in Android this goes straight to the last frame, which stays up.
            animator = ValueAnimator.ofFloat(0f, 1f).apply {
                duration = RIPPLE_MS
                addUpdateListener { ripple.progress = it.animatedValue as Float }
                start()
            }
            handler.postDelayed(onRippleDone, RIPPLE_SHOWN_MS)
        }
        apply()
    }

    /** The cursor's outer edge, sized for a cursor one unit high with the tip at (0, 0). */
    private fun outline(shape: CursorHotspot): Path = outlines.getOrPut(shape) {
        PathParser().parsePathString(shape.edge).toPath().asAndroidPath().apply {
            transform(Matrix().apply {
                setScale(1 / shape.viewport, 1 / shape.viewport)
                postTranslate(-shape.tipX * shape.aspect, -shape.tipY)
            })
        }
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

    /**
     * Two outlines of the cursor that grow out of it and end as one, which then stays: a slow e-ink
     * screen can miss the movement but still shows the end. Black with a white edge, to show on any
     * background.
     */
    internal class Ripple(
        outline: Path, size: Float, private val tipX: Float, private val tipY: Float, private val stroke: Float,
    ) : Drawable() {
        var progress = 0f
            set(value) {
                field = value
                invalidateSelf()
            }
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeJoin = Paint.Join.ROUND
        }
        private val shape = Path().apply { outline.transform(Matrix().apply { setScale(size, size) }, this) }
        private val shapeBounds = RectF().also { shape.computeBounds(it, true) }
        private val wave = Path()
        private val matrix = Matrix()

        private fun wave(growth: Float): Path {
            val scale = 1 + (RIPPLE_SCALE - 1) * growth
            matrix.setScale(scale, scale, shapeBounds.centerX(), shapeBounds.centerY())
            matrix.postTranslate(tipX, tipY)
            shape.transform(matrix, wave)
            return wave
        }

        /** The last frame's edges, in window pixels. */
        fun reach() = RectF().also { wave(1f).computeBounds(it, true) }

        override fun draw(canvas: Canvas) {
            for (delay in listOf(RIPPLE_GAP, 0f)) {
                val growth = ((progress - delay) / (1 - RIPPLE_GAP)).coerceAtMost(1f)
                if (growth <= 0) continue
                val path = wave(growth)
                paint.color = android.graphics.Color.WHITE
                paint.strokeWidth = stroke * 2
                canvas.drawPath(path, paint)
                paint.color = android.graphics.Color.BLACK
                paint.strokeWidth = stroke
                canvas.drawPath(path, paint)
            }
        }

        override fun setAlpha(alpha: Int) = Unit
        override fun setColorFilter(colorFilter: ColorFilter?) = Unit
        @Deprecated("Deprecated in Java")
        override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
    }

    private companion object {
        const val TAG = "OverlayCursor"
        const val STOPPED_AFTER_MS = 150L
        const val RIPPLE_MS = 600L
        const val RIPPLE_SHOWN_MS = 1500L
        const val RIPPLE_SCALE = 2f
        /** How long the second outline waits, as a part of the animation. */
        const val RIPPLE_GAP = 0.4f
        const val RIPPLE_STROKE_DP = 2.5f
        /** Cursor sizes the last outline can stick out of the cursor's window. */
        const val RIPPLE_ROOM = 0.4f
        const val ANDROID_POINTER_DP = 24f
        const val TRAIL_COPIES = 4
        /** Cursor sizes between copies; far enough that a new copy never covers the pointer. */
        const val TRAIL_SPACING = 1.2f
    }
}
