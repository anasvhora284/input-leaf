package com.inputleaf.android.service

import android.content.Context
import android.graphics.drawable.Drawable
import android.graphics.drawable.LayerDrawable
import android.view.Gravity
import android.view.WindowManager
import android.widget.ImageView
import com.inputleaf.android.R

/** View and window set-up for [OverlayCursor]. */
object CursorOverlayView {
    fun create(context: Context, look: CursorLook): ImageView =
        ImageView(context).apply {
            visibility = android.view.View.INVISIBLE
            applyLook(this, look)
        }

    fun applyLook(view: ImageView, look: CursorLook) {
        view.setImageDrawable(drawable(view.context, look))
        view.scaleX = if (look.hotspot.mirrored) -1f else 1f
    }

    private fun drawable(context: Context, look: CursorLook): Drawable {
        if (look.hotspot == CursorHotspot.LEAF) return checkNotNull(context.getDrawable(R.drawable.cursor))
        fun layer(res: Int, argb: Int) =
            checkNotNull(context.getDrawable(res)).mutate().apply { setTint(argb) }
        return LayerDrawable(
            arrayOf(
                layer(R.drawable.ic_cursor_aosp_fill, look.fillArgb),
                layer(R.drawable.ic_cursor_aosp_outline, look.outline.argb),
            ),
        )
    }

    fun layoutParams(context: Context, type: Int, look: CursorLook, x: Float, y: Float, padding: Int): WindowManager.LayoutParams {
        val size = look.windowSizePx(context.resources.displayMetrics.density) + 2 * padding
        return WindowManager.LayoutParams(
            size,
            size,
            type,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            android.graphics.PixelFormat.TRANSLUCENT,
        ).apply {
            // LEFT, not START: START mirrors to the right edge on RTL locales and shifts every position.
            gravity = Gravity.TOP or Gravity.LEFT
            if (android.os.Build.VERSION.SDK_INT >= 28) {
                // Otherwise a display cutout can move the window origin away from the screen's (0, 0).
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
            place(this, look, x, y, padding)
        }
    }

    /** Position [params] so the arrow tip is at ([x], [y]), with [padding] pixels around the arrow. */
    fun place(params: WindowManager.LayoutParams, look: CursorLook, x: Float, y: Float, padding: Int) {
        val (wx, wy) = look.hotspot.windowOrigin(x, y, params.width - 2 * padding)
        params.x = wx - padding
        params.y = wy - padding
    }
}
