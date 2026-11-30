package com.inputleaf.android.ui

import android.app.Application
import android.os.Build
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import com.inputleaf.android.storage.AppPreferences
import com.topjohnwu.superuser.Shell
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.mockito.Mockito.mockStatic
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * Uses its own preference file and a mocked libsu. The shared `Context.dataStore` and the
 * real `Shell` are process-wide, so another test class running first could leave this one
 * waiting for a minute (it did on CI); now nothing it waits on is shared.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [Build.VERSION_CODES.UPSIDE_DOWN_CAKE])
class RootGrantRememberedTest {
    @get:Rule val folder = TemporaryFolder()

    @Test
    fun `connect time grant is remembered and a denial is forgotten`() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val storeScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val store = PreferenceDataStoreFactory.create(scope = storeScope) { File(folder.root, "prefs.preferences_pb") }
        val prefs = AppPreferences(store)
        val provider = PermissionStatusProvider(app, prefs)
        try {
            mockStatic(Shell::class.java).use { shells ->
                // A denial is only believed when libsu says the shell is not root.
                shells.`when`<Boolean?> { Shell.isAppGrantedRoot() }.thenReturn(false)
                withTimeout(10_000) {
                    provider.rememberRootGrant(true)
                    assertThat(prefs.rootGrantRemembered.first()).isTrue()

                    provider.rememberRootGrant(false)
                    assertThat(prefs.rootGrantRemembered.first()).isFalse()
                }
            }
        } finally {
            provider.cleanup()
            storeScope.cancel()
        }
    }
}
