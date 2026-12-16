package com.inputleaf.android.privilege

import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.Build
import android.os.IBinder
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import com.inputleaf.android.inject.AccessibilityInputInjector
import com.inputleaf.android.inject.PointerDevice
import com.inputleaf.android.shizuku.InjectorHandoffProvider
import com.inputleaf.android.shizuku.StandaloneInjectorLauncher
import com.topjohnwu.superuser.Shell
import com.topjohnwu.superuser.ipc.RootService
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.ArgumentMatchers.any
import org.mockito.ArgumentMatchers.anyBoolean
import org.mockito.ArgumentMatchers.eq
import org.mockito.Mockito.mockStatic
import org.mockito.Mockito.never
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import rikka.shizuku.Shizuku

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [Build.VERSION_CODES.UPSIDE_DOWN_CAKE])
class PrivilegedUserServiceHostTest {

    @Test
    fun `root bind intent uses daemon mode so uid-0 injector stays warm`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val intent = RootInputInjectorService.bindIntent(context)
        assertThat(intent.hasCategory(RootService.CATEGORY_DAEMON_MODE)).isTrue()
        assertThat(intent.hasCategory(RootInputInjectorService.CATEGORY_VERSION)).isTrue()
        assertThat(intent.component?.className)
            .isEqualTo(RootInputInjectorService::class.java.name)
    }

    @Test
    fun `hostFor root does not require Shizuku`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val host = PrivilegedInjectorFactory.hostFor(context, PrivilegeKind.ROOT)
        assertThat(host.kind).isEqualTo(PrivilegeKind.ROOT)
        assertThat(host.displayName).contains("HID")
    }

    @Test
    fun `create with explicit root keeps privilege attach-only`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val snapshot = PrivilegeSnapshot(
            shizukuReady = true,
            root = RootAvailability.GRANTED,
        )
        val injector = PrivilegedInjectorFactory.create(
            context,
            screenWidth = 1080,
            screenHeight = 1920,
            snapshot = snapshot,
            method = "root",
        )
        assertThat(injector.privilegeKind()).isEqualTo(PrivilegeKind.ROOT)
        assertThat(injector.name).contains("HID")
    }

    @Test
    fun `root service bind unbind and destroy stay on the shared stub`() {
        val service = RootInputInjectorService()
        assertThat(service.onBind(Intent())).isNotNull()
        assertThat(service.onUnbind(Intent())).isTrue()
        service.onDestroy()
    }

    @Test
    fun `shizuku host reports availability and survives a failed bind`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        mockStatic(Shizuku::class.java).use { shizuku ->
            shizuku.`when`<Boolean> { Shizuku.pingBinder() }.thenReturn(true)
            shizuku.`when`<Int> { Shizuku.checkSelfPermission() }
                .thenReturn(PackageManager.PERMISSION_GRANTED)
            val host = PrivilegedInjectorFactory.hostFor(context, PrivilegeKind.SHIZUKU)
            assertThat(host.kind).isEqualTo(PrivilegeKind.SHIZUKU)
            assertThat(host.bindTimeoutMs).isEqualTo(10_000L)
            assertThat(host.bindAttempts).isEqualTo(3)
            assertThat(host.isAvailable()).isTrue()
            assertThat(host.bind(connection)).isTrue()
            host.unbind(connection, destroy = true)

            shizuku.`when`<Int> { Shizuku.checkSelfPermission() }
                .thenReturn(PackageManager.PERMISSION_DENIED)
            assertThat(host.isAvailable()).isFalse()

            shizuku.`when`<Boolean> { Shizuku.pingBinder() }
                .thenThrow(IllegalStateException("binder dead"))
            assertThat(host.isAvailable()).isFalse()

            shizuku.`when`<Boolean> { Shizuku.pingBinder() }.thenReturn(true)
            shizuku.`when`<Unit> {
                Shizuku.bindUserService(
                    any(Shizuku.UserServiceArgs::class.java),
                    any(ServiceConnection::class.java),
                )
            }.thenThrow(IllegalStateException("bind"))
            assertThat(host.bind(connection)).isFalse()
        }
    }

    @Test
    fun `shizuku host stops using the UserService after a bind timeout`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        // A fallback that launches: one that cannot start hands back to the UserService.
        Robolectric.setupContentProvider(InjectorHandoffProvider::class.java)
        StandaloneInjectorLauncher.launchProcess = { IdleProcess() }
        mockStatic(Shizuku::class.java).use { shizuku ->
            try {
                val host = PrivilegedInjectorFactory.hostFor(context, PrivilegeKind.SHIZUKU)
                assertThat(host.bind(connection)).isTrue()
                shizuku.verify {
                    Shizuku.bindUserService(
                        any(Shizuku.UserServiceArgs::class.java),
                        any(ServiceConnection::class.java),
                    )
                }

                host.onBindTimeout(connection)

                // The dead record is dropped so Shizuku stops waiting on it.
                shizuku.verify {
                    Shizuku.unbindUserService(
                        any(Shizuku.UserServiceArgs::class.java),
                        any(ServiceConnection::class.java),
                        eq(true),
                    )
                }
                shizuku.clearInvocations()

                // Later binds, from this host or a new one, go to the app_process injector.
                host.bind(connection)
                PrivilegedInjectorFactory.hostFor(context, PrivilegeKind.SHIZUKU).bind(connection)
                host.unbind(connection, destroy = true)
                shizuku.verify(
                    {
                        Shizuku.bindUserService(
                            any(Shizuku.UserServiceArgs::class.java),
                            any(ServiceConnection::class.java),
                        )
                    },
                    never(),
                )
                shizuku.verify(
                    {
                        Shizuku.unbindUserService(
                            any(Shizuku.UserServiceArgs::class.java),
                            any(ServiceConnection::class.java),
                            anyBoolean(),
                        )
                    },
                    never(),
                )
            } finally {
                ShizukuUserServiceHost.resetUserServiceFallbackForTest()
                StandaloneInjectorLauncher.resetForTest()
            }
        }
    }

    @Test
    fun `a fallback that cannot start hands the next bind back to the UserService`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        Robolectric.setupContentProvider(InjectorHandoffProvider::class.java)
        StandaloneInjectorLauncher.launchProcess = { throw IllegalStateException("no newProcess") }
        mockStatic(Shizuku::class.java).use { shizuku ->
            try {
                val host = PrivilegedInjectorFactory.hostFor(context, PrivilegeKind.SHIZUKU)
                host.onBindTimeout(connection)
                shizuku.clearInvocations()

                // The fallback fails to launch, so this bind must use the UserService again
                // instead of failing until the app restarts.
                assertThat(host.bind(connection)).isTrue()
                shizuku.verify {
                    Shizuku.bindUserService(
                        any(Shizuku.UserServiceArgs::class.java),
                        any(ServiceConnection::class.java),
                    )
                }
                host.unbind(connection, destroy = true)
                shizuku.verify {
                    Shizuku.unbindUserService(
                        any(Shizuku.UserServiceArgs::class.java),
                        any(ServiceConnection::class.java),
                        eq(true),
                    )
                }
            } finally {
                ShizukuUserServiceHost.resetUserServiceFallbackForTest()
                StandaloneInjectorLauncher.resetForTest()
            }
        }
    }

    @Test
    fun `root host ignores a bind timeout`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val granted = object : RootAccess {
            override fun availability() = RootAvailability.GRANTED
            override fun requestAccess() = true
        }
        val host = PrivilegedInjectorFactory.hostFor(context, PrivilegeKind.ROOT, granted)

        host.onBindTimeout(connection)

        assertThat(host.kind).isEqualTo(PrivilegeKind.ROOT)
    }

    @Test
    fun `root host binds on the main thread and posts when called off it`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val granted = object : RootAccess {
            override fun availability() = RootAvailability.GRANTED
            override fun requestAccess() = true
        }
        val denied = object : RootAccess {
            override fun availability() = RootAvailability.DENIED
            override fun requestAccess() = false
        }
        val host = PrivilegedInjectorFactory.hostFor(context, PrivilegeKind.ROOT, granted)
        assertThat(host.isAvailable()).isTrue()
        assertThat(host.bindTimeoutMs).isEqualTo(30_000L)
        assertThat(host.bindAttempts).isEqualTo(2)
        assertThat(host.bind(connection)).isTrue()
        mockStatic(RootService::class.java).use { root ->
            root.`when`<Unit> {
                RootService.bind(any(Intent::class.java), any(ServiceConnection::class.java))
            }.thenThrow(IllegalStateException("bind"))
            assertThat(host.bind(connection)).isTrue()
        }
        host.unbind(connection, destroy = false)
        host.unbind(connection, destroy = true)
        assertThat(
            PrivilegedInjectorFactory.hostFor(context, PrivilegeKind.ROOT, denied).isAvailable(),
        ).isFalse()
        val bare = object : ContextWrapper(context) {
            override fun getApplicationContext(): Context? = null
        }
        assertThat(PrivilegedInjectorFactory.hostFor(bare, PrivilegeKind.ROOT, granted).kind)
            .isEqualTo(PrivilegeKind.ROOT)

        val worker = Thread { host.bind(connection) }
        worker.start()
        worker.join()
        shadowOf(Looper.getMainLooper()).idle()
    }

    @Test
    fun `factory falls back to a Shizuku host when nothing is granted`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        assertThat(PrivilegedInjectorFactory.hostFor(context, PrivilegeKind.NONE).kind)
            .isEqualTo(PrivilegeKind.SHIZUKU)
        val created = PrivilegedInjectorFactory.create(context, 10, 20)
        assertThat(created.name).contains("Shizuku")
        // Stylus before Android 15 reads the display rotation; not attached, so nothing swaps.
        created.setPointerDevice(PointerDevice.STYLUS)
        val snapshot = PrivilegedInjectorFactory.currentSnapshot(object : RootAccess {
            override fun availability() = RootAvailability.GRANTED
            override fun requestAccess() = false
        })
        assertThat(snapshot.root).isEqualTo(RootAvailability.GRANTED)
        assertThat(snapshot.shizukuReady).isFalse()
    }

    @Test
    fun `accessibility never takes a privileged host, even with root granted`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val previous = LibSuRootAccess.pathExists
        try {
            LibSuRootAccess.pathExists = { it == "/proc/ksu" }
            mockStatic(Shell::class.java).use { shells ->
                shells.`when`<Boolean?> { Shell.isAppGrantedRoot() }.thenReturn(null)
                val neverAsked = AccessibilityInputInjector(context, 1080, 1920)
                assertThat(neverAsked.privilegeKind()).isNotEqualTo(PrivilegeKind.ROOT)

                shells.`when`<Boolean?> { Shell.isAppGrantedRoot() }.thenReturn(true)
                val granted = AccessibilityInputInjector(context, 1080, 1920)
                assertThat(granted.privilegeKind()).isEqualTo(PrivilegeKind.NONE)
            }
        } finally {
            LibSuRootAccess.pathExists = previous
        }
    }

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) = Unit
        override fun onServiceDisconnected(name: ComponentName?) = Unit
    }
}

/** A forked process that never exits on its own and prints nothing. */
private class IdleProcess : Process() {
    override fun getOutputStream(): java.io.OutputStream = java.io.ByteArrayOutputStream()
    override fun getInputStream(): java.io.InputStream = java.io.ByteArrayInputStream(ByteArray(0))
    override fun getErrorStream(): java.io.InputStream = java.io.ByteArrayInputStream(ByteArray(0))
    override fun waitFor(): Int = 0
    override fun exitValue(): Int = throw IllegalThreadStateException("still running")
    override fun destroy() = Unit
}
