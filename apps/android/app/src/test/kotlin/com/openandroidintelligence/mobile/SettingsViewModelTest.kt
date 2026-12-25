package com.openandroidintelligence.mobile

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class SettingsViewModelTest {

    private lateinit var environment: PlatformSettingsEnvironment
    private lateinit var appearance: AppearancePreferences

    private val testScope = CoroutineScope(Dispatchers.Unconfined)

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Application>()
        environment = nativeTestSettings()
        appearance = environment.appearance
    }

    @Test
    fun initialUiStateReflectsEnvironment() = runBlocking {
        val viewModel = SettingsViewModel(
            environment = environment,
            externalScope = testScope,
        )
        val state = viewModel.uiState.value

        assertNotNull(state)
        assertEquals(ThemePreference.SYSTEM, state.appearance.theme)
        assertFalse(state.isEmergencyStopped)
        assertFalse(state.replyNotificationsWired)
    }

    @Test
    fun freshInstallUsesMonetAndRetainsExplicitOptOutAcrossRestarts() {
        assertTrue(AppearanceSettings().dynamicColor)
        assertTrue(appearance.settings.value.dynamicColor)
        appearance.setDynamicColor(false)
        val restored = AppearancePreferences(ApplicationProvider.getApplicationContext<Application>())
        assertFalse(restored.settings.value.dynamicColor)
        assertEquals("EMBER", restored.settings.value.palette.name)
        restored.setDynamicColor(true)
        assertTrue(AppearancePreferences(ApplicationProvider.getApplicationContext<Application>()).settings.value.dynamicColor)
    }

    @Test
    fun themePreferencesUpdateCleanly() = runBlocking {
        val viewModel = SettingsViewModel(
            environment = environment,
            externalScope = testScope,
        )

        viewModel.setTheme(ThemePreference.DARK)
        assertEquals(ThemePreference.DARK, viewModel.uiState.value.appearance.theme)

        viewModel.setTheme(ThemePreference.LIGHT)
        assertEquals(ThemePreference.LIGHT, viewModel.uiState.value.appearance.theme)

        viewModel.setDynamicColor(false)
        assertFalse(viewModel.uiState.value.appearance.dynamicColor)

        viewModel.setDynamicIconColor(false)
        assertFalse(viewModel.uiState.value.appearance.dynamicIconColor)

        viewModel.setDynamicIconColor(true)
        assertTrue(viewModel.uiState.value.appearance.dynamicIconColor)

        viewModel.setReduceMotion(true)
        assertTrue(viewModel.uiState.value.appearance.reduceMotion)

        viewModel.setStreamingHapticFeedback(true)
        assertTrue(viewModel.uiState.value.appearance.streamingHapticFeedback)
        viewModel.setStreamingHapticFeedback(false)
        assertFalse(viewModel.uiState.value.appearance.streamingHapticFeedback)
    }

    @Test
    fun streamingHapticFeedbackDefaultsOnWhenMissingAndKeepsExplicitOptOutAfterRecreation() {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val storage = context.getSharedPreferences("open_android_intelligence_appearance", 0)
        val key = "streaming_haptic_feedback"
        val hadPreviousValue = storage.contains(key)
        val previousValue = storage.getBoolean(key, false)
        assertTrue(storage.edit().remove(key).commit())

        try {
            val appearance = AppearancePreferences(context)
            assertTrue(appearance.settings.value.streamingHapticFeedback)

            appearance.setStreamingHapticFeedback(false)
            assertFalse(appearance.settings.value.streamingHapticFeedback)
            assertFalse(AppearancePreferences(context).settings.value.streamingHapticFeedback)

            appearance.setStreamingHapticFeedback(true)
            assertTrue(AppearancePreferences(context).settings.value.streamingHapticFeedback)
        } finally {
            val editor = storage.edit()
            if (hadPreviousValue) editor.putBoolean(key, previousValue) else editor.remove(key)
            assertTrue(editor.commit())
        }
    }

    @Test
    fun dynamicIconColorPreferencePersistsAcrossInstances() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val pm = context.packageManager
        val themedComponent = android.content.ComponentName(context, LauncherIconManager.ALIAS_THEMED)
        val classicComponent = android.content.ComponentName(context, LauncherIconManager.ALIAS_CLASSIC)

        val viewModel = SettingsViewModel(
            environment = environment,
            externalScope = testScope,
        )

        viewModel.setDynamicIconColor(false)
        assertFalse(viewModel.uiState.value.appearance.dynamicIconColor)
        assertEquals(android.content.pm.PackageManager.COMPONENT_ENABLED_STATE_DISABLED, pm.getComponentEnabledSetting(themedComponent))
        assertEquals(android.content.pm.PackageManager.COMPONENT_ENABLED_STATE_ENABLED, pm.getComponentEnabledSetting(classicComponent))

        val newAppearance = AppearancePreferences(context)
        assertFalse(newAppearance.settings.value.dynamicIconColor)

        viewModel.setDynamicIconColor(true)
        assertTrue(viewModel.uiState.value.appearance.dynamicIconColor)
        assertEquals(android.content.pm.PackageManager.COMPONENT_ENABLED_STATE_ENABLED, pm.getComponentEnabledSetting(themedComponent))
        assertEquals(android.content.pm.PackageManager.COMPONENT_ENABLED_STATE_DISABLED, pm.getComponentEnabledSetting(classicComponent))

        val updatedAppearance = AppearancePreferences(context)
        assertTrue(updatedAppearance.settings.value.dynamicIconColor)
    }

    @Test
    fun replyNotificationSwitchControlsAppPreferenceWithoutGrantingNotificationCollection() {
        val context = ApplicationProvider.getApplicationContext<Application>()
        org.robolectric.Shadows.shadowOf(context).grantPermissions(android.Manifest.permission.POST_NOTIFICATIONS)
        val notifications = ReplyNotificationSettings(context)
        val local = LocalSettingsRuntime(notifications, {}, {}, {})
        val viewModel = SettingsViewModel(environment, local, externalScope = testScope)
        val originalGrants = environment.phoneSettings.state.value
        viewModel.setNotificationsGrant(false)
        assertFalse(notifications.enabled.value)
        assertFalse(viewModel.uiState.value.isNotificationsGranted)
        viewModel.setNotificationsGrant(true)
        assertTrue(notifications.enabled.value)
        assertTrue(viewModel.uiState.value.isNotificationsGranted)
        assertEquals("任务通知不授予读取其他应用通知的能力", originalGrants, environment.phoneSettings.state.value)
        assertTrue(ReplyNotificationSettings(context).enabled.value)

        org.robolectric.Shadows.shadowOf(context).denyPermissions(android.Manifest.permission.POST_NOTIFICATIONS)
        viewModel.refreshReplyNotificationPermission()
        // refreshReplyNotificationPermission 已切到后台 IO 线程执行，这里在有界超时内等待异步状态落盘。
        val deadline = System.currentTimeMillis() + 3000L
        while (viewModel.uiState.value.isNotificationsGranted && System.currentTimeMillis() < deadline) {
            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
            Thread.sleep(10)
        }
        assertFalse(viewModel.uiState.value.isNotificationsGranted)
        assertTrue("系统拒绝权限不会丢失用户的开关偏好", notifications.enabled.value)
    }

    @Test
    fun localErrorFlowTracksAndClearsErrorsWithoutFullUiStateSubscription() = runBlocking {
        val viewModel = SettingsViewModel(
            environment = environment,
            localSettingsRuntime = null,
            externalScope = testScope,
        )
        assertNull(viewModel.localError.value)
        assertNull(viewModel.uiState.value.localError)

        assertFalse(viewModel.setNotificationsGrant(true))
        val emitted = viewModel.localError.value
        assertNotNull(emitted)
        assertEquals(emitted, viewModel.uiState.value.localError)

        viewModel.dismissLocalError()
        assertNull(viewModel.localError.value)
        assertNull(viewModel.uiState.value.localError)
    }

    @Test
    fun emergencyStopRemainsInEffectWhenSettingsAreReopened() {
        val first = SettingsViewModel(environment, externalScope = testScope)
        val second = SettingsViewModel(environment, externalScope = testScope)
        first.emergencyStop()
        assertTrue(first.uiState.value.isEmergencyStopped)
        assertTrue(second.uiState.value.isEmergencyStopped)
        assertTrue(SettingsViewModel(environment, externalScope = testScope).uiState.value.isEmergencyStopped)
    }

    @Test
    fun settingsRoutesAreDefinedAndDistinct() {
        val routes = listOf(
            SettingsRoutes.OVERVIEW,
            SettingsRoutes.APPEARANCE,
            SettingsRoutes.GATEWAY,
            SettingsRoutes.PAIRING,
            SettingsRoutes.SECURITY,
            SettingsRoutes.AUDIT_LOG,
            SettingsRoutes.APP_UPDATES,
        )
        assertEquals(routes.size, routes.distinct().size)
    }

}
