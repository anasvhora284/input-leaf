package com.inputleaf.android.service

import android.app.Application
import android.content.Intent
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import com.inputleaf.android.inject.InputInjector
import com.inputleaf.android.model.InputLeapEvent
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowDisplayManager
import java.time.Duration
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
class ConnectionServiceLifecycleTest {

    @Test
    fun `connect starts the service so closing the app does not take it down`() {
        val service = Robolectric.buildService(ConnectionService::class.java).create().get()

        service.connect("192.168.1.10", "phone")

        val started = shadowOf(ApplicationProvider.getApplicationContext<Application>()).nextStartedService
        assertThat(started.component?.className).isEqualTo(ConnectionService::class.java.name)
        service.disconnect()
    }

    @Test
    fun `a restart after the process was killed is not asked for`() {
        val service = Robolectric.buildService(ConnectionService::class.java).create().get()

        val result = service.onStartCommand(null, 0, 1)

        assertThat(result).isEqualTo(android.app.Service.START_NOT_STICKY)
    }

    @Test
    fun `the disconnect action still stops the service`() {
        val service = Robolectric.buildService(ConnectionService::class.java).create().get()

        service.onStartCommand(Intent(ACTION_DISCONNECT), 0, 1)

        assertThat(shadowOf(service).isStoppedBySelf).isTrue()
    }

    @Test
    fun `turning the phone while disconnected still resizes the pointer`() {
        RuntimeEnvironment.setQualifiers("w400dp-h800dp-port")
        val service = Robolectric.buildService(ConnectionService::class.java).create().get()
        var size = 0 to 0
        service.setInjector(object : InputInjector {
            override val name = "fake"
            override suspend fun connect() = true
            override fun send(event: InputLeapEvent) = Unit
            override fun disconnect() = Unit
            override fun isAvailable() = true
            override fun updateScreenSize(width: Int, height: Int) {
                size = width to height
            }
        })
        val portrait = size

        RuntimeEnvironment.setQualifiers("w800dp-h400dp-land")
        service.onConfigurationChanged(service.resources.configuration)

        assertThat(portrait.first).isLessThan(portrait.second)
        assertThat(size).isEqualTo(portrait.second to portrait.first)
    }

    /** Android 17 moves the pointer to a plugged-in monitor; Android 16 leaves it on the phone (#112). */
    private class MonitorInjector(private val followsMonitor: Boolean) : InputInjector {
        @Volatile var monitorId = 0
        @Volatile var size = 0 to 0
        val moves = AtomicInteger()
        override val name = "fake"
        override suspend fun connect() = true
        override fun send(event: InputLeapEvent) = Unit
        override fun disconnect() = Unit
        override fun isAvailable() = true
        override fun updateScreenSize(width: Int, height: Int) {
            size = width to height
        }
        override fun pointerDisplayId() = if (followsMonitor) monitorId else 0
        override fun onPointerDisplayChanged() {
            moves.incrementAndGet()
        }
    }

    private fun waitUntil(condition: () -> Boolean) {
        val deadline = System.nanoTime() + 5_000_000_000
        while (!condition() && System.nanoTime() < deadline) {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(100))
            Thread.sleep(10)
        }
        assertThat(condition()).isTrue()
    }

    @Test
    fun `plugging a monitor in and out moves the pointer's screen size there and back`() {
        val service = Robolectric.buildService(ConnectionService::class.java).create().get()
        val injector = MonitorInjector(followsMonitor = true)
        service.setInjector(injector)
        val phone = injector.size

        injector.monitorId = ShadowDisplayManager.addDisplay("w1920dp-h1080dp-land-mdpi")
        waitUntil { injector.moves.get() == 1 }
        assertThat(injector.size).isEqualTo(1920 to 1080)

        // The phone turning must not bring the phone's size back.
        service.onConfigurationChanged(service.resources.configuration)
        assertThat(injector.size).isEqualTo(1920 to 1080)

        ShadowDisplayManager.removeDisplay(injector.monitorId)
        waitUntil { injector.moves.get() == 2 }
        assertThat(injector.size).isEqualTo(phone)
    }

    @Test
    fun `a monitor the pointer doesn't move to changes nothing`() {
        val service = Robolectric.buildService(ConnectionService::class.java).create().get()
        val injector = MonitorInjector(followsMonitor = false)
        service.setInjector(injector)
        val phone = injector.size

        ShadowDisplayManager.addDisplay("w1920dp-h1080dp-land-mdpi")
        repeat(20) {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(100))
            Thread.sleep(10)
        }

        assertThat(injector.size).isEqualTo(phone)
        assertThat(injector.moves.get()).isEqualTo(0)
    }
}
