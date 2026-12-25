package com.inputleaf.android.service

import android.app.Application
import android.os.Looper
import android.view.View
import android.view.WindowManager
import android.widget.ImageView
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import java.lang.reflect.Proxy
import java.time.Duration
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class OverlayCursorTest {
    private val windows = mutableListOf<ImageView>()
    /** Copies of what the window manager was told; the cursor changes the view's own params in place. */
    private val placed = mutableMapOf<View, WindowManager.LayoutParams>()
    private fun record(args: Array<Any?>) {
        placed[args[0] as View] = WindowManager.LayoutParams().apply { copyFrom(args[1] as WindowManager.LayoutParams) }
    }
    private val windowManager = Proxy.newProxyInstance(
        javaClass.classLoader, arrayOf(WindowManager::class.java),
    ) { _, method, args ->
        when (method.name) {
            "addView" -> {
                (args[0] as View).layoutParams = args[1] as WindowManager.LayoutParams
                record(args)
                windows += args[0] as ImageView
            }
            "updateViewLayout" -> record(args)
            "removeViewImmediate" -> windows -= args[0] as ImageView
        }
        null
    } as WindowManager
    private val cursor = OverlayCursor(
        ApplicationProvider.getApplicationContext(), windowManager,
        WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
    )

    private fun shown() = windows.filter { it.visibility == View.VISIBLE }
    private fun idle(ms: Long) = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms))
    private fun View.covers(x: Float, y: Float): Boolean {
        val at = placed.getValue(this)
        return x >= at.x && x <= at.x + at.width && y >= at.y && y <= at.y + at.height
    }

    @Test
    fun `without the aids there is one window and no ripple`() {
        cursor.show(arrow = true)
        cursor.move(100f, 100f)
        idle(200)
        assertThat(shown()).hasSize(1)
        assertThat(windows.single().foreground).isNull()
    }

    @Test
    fun `the arrow tip stays on the point with and without the ripple's padding`() {
        for (style in listOf("default", "leaf")) for (ripple in listOf(false, true)) {
            cursor.setLook(CursorLook(style = style))
            cursor.setAids(PointerAids(stopRipple = ripple))
            cursor.show(arrow = true)
            cursor.move(200f, 300f)
            val view = windows.single()
            val at = placed.getValue(view)
            val (tipX, tipY) = CursorHotspot.forStyle(style).tipInWindow(at.width - 2 * view.paddingLeft)
            assertThat(at.x + view.paddingLeft + tipX).isWithin(1f).of(200f)
            assertThat(at.y + view.paddingTop + tipY).isWithin(1f).of(300f)
            cursor.move(0f, 0f)
        }
    }

    @Test
    fun `around Android's pointer the ripple shows after a stop, then goes away`() {
        cursor.setAids(PointerAids(stopRipple = true))
        cursor.show(arrow = false)
        cursor.move(200f, 200f)
        assertThat(shown()).isEmpty()
        idle(200)
        assertThat(shown().single().foreground).isNotNull()
        assertThat(shown().single().imageAlpha).isEqualTo(0)
        assertThat(shown().single().covers(200f, 200f)).isTrue()
        idle(1500)
        assertThat(shown()).isEmpty()

        cursor.move(210f, 200f)
        idle(200)
        cursor.move(220f, 200f)
        assertThat(shown()).isEmpty()
        cursor.hide()
        idle(5000)
        assertThat(shown()).isEmpty()
    }

    @Test
    fun `a trail never lies under the pointer, so no click lands on two windows`() {
        cursor.setAids(PointerAids(trail = true, stopRipple = true))
        cursor.show(arrow = true)
        var most = 0
        val path = (0..60).map { it * 15f } + (60 downTo 0).map { it * 15f }
        for (x in path) {
            cursor.move(x, 100f)
            most = maxOf(most, shown().size)
            assertThat(shown().count { it.covers(x, 100f) }).isEqualTo(1)
        }
        assertThat(most).isEqualTo(5)
        idle(200)
        assertThat(shown()).hasSize(1)
        cursor.remove()
        assertThat(windows).isEmpty()
    }

    @Test
    fun `the ripple surrounds the cursor evenly and fits its window`() {
        cursor.setAids(PointerAids(stopRipple = true))
        for (arrow in listOf(true, false)) for (style in listOf("default", "leaf")) for (size in CursorSize.entries) {
            cursor.setLook(CursorLook(style = style, size = size))
            cursor.show(arrow)
            cursor.move(200f, 300f)
            idle(1000)
            val view = windows.single()
            val at = placed.getValue(view)
            val ripple = view.foreground as OverlayCursor.Ripple
            assertThat(ripple.progress).isEqualTo(1f)
            assertThat(view.scaleX).isEqualTo(if (arrow && style == "leaf") -1f else 1f)
            val reach = ripple.reach()
            assertThat(reach.left).isAtLeast(0f)
            assertThat(reach.top).isAtLeast(0f)
            assertThat(reach.right).isAtMost(at.width.toFloat())
            assertThat(reach.bottom).isAtMost(at.height.toFloat())
            // The last outline is twice the cursor, so the cursor's tip is a quarter in from its corner.
            val tipX = 200f - at.x
            val left = if (view.scaleX < 0) at.width - reach.right else reach.left
            assertThat((tipX - left) / reach.width()).isWithin(0.08f).of(0.25f)
            assertThat((300f - at.y - reach.top) / reach.height()).isWithin(0.08f).of(0.25f)
            cursor.move(0f, 0f)
            cursor.show(arrow = true)
            assertThat(view.scaleX).isEqualTo(if (style == "leaf") -1f else 1f)
        }
    }
}
