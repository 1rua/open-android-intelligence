package com.openandroidintelligence.mobile

import android.app.Application
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.ContextWrapper
import android.content.pm.PackageManager
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asCoroutineDispatcher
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

    @Test
    @Config(sdk = [36], shadows = [LiveUpdateNotificationManagerShadow::class])
    fun cancelledOlderPermissionCheckCannotOverwriteNewerGrantedResultOrCancelLiveUpdates() {
        val base = ApplicationProvider.getApplicationContext<Application>()
        val manager = postActiveLiveUpdate(base, "agent-live-active")
        val gate = PermissionCheckGate(base)
        val notifications = ReplyNotificationSettings(gate.context)
        val refreshCount = AtomicInteger(0)
        val secondCompleted = CountDownLatch(1)
        val local = LocalSettingsRuntime(
            replyNotifications = notifications,
            refreshNotifications = {
                refreshCount.incrementAndGet()
                secondCompleted.countDown()
            },
            reloadMessageProcessing = {},
            refreshThreads = {},
        )
        val executor = Executors.newFixedThreadPool(2)
        try {
            val viewModel = SettingsViewModel(environment, local, testScope, executor.asCoroutineDispatcher())
            gate.enabled.set(true)
            viewModel.refreshReplyNotificationPermission()
            assertTrue("旧权限检查应先进入读取阶段", gate.staleEntered.await(3, TimeUnit.SECONDS))

            // 新权限检查返回已授权并先完成。
            viewModel.refreshReplyNotificationPermission()
            assertTrue("新权限检查应先完成刷新", secondCompleted.await(3, TimeUnit.SECONDS))
            assertTrue(notifications.allowed.value && notifications.liveUpdatesAllowed.value)

            // 放行已取消的旧检查并返回拒绝，不得覆盖新状态或误删活跃实时更新通知。
            gate.releaseStale.countDown()
            assertTrue("旧检查应完成返回", gate.staleReturned.await(3, TimeUnit.SECONDS))
            Thread.sleep(150)
            org.robolectric.Shadows.shadowOf(Looper.getMainLooper()).idle()

            assertTrue("旧检查返回拒绝不得覆盖已授权状态", notifications.allowed.value)
            assertTrue("旧检查返回拒绝不得覆盖实时更新授权状态", notifications.liveUpdatesAllowed.value)
            assertTrue("设置页状态应保持已授权", viewModel.uiState.value.isNotificationsGranted)
            assertEquals("已取消的旧检查不得再次触发通知刷新", 1, refreshCount.get())
            assertTrue("已取消的旧检查不得清理活跃的实时更新通知", manager.activeNotifications.any { it.tag == "agent-live-active" })
        } finally {
            gate.releaseStale.countDown()
            executor.shutdownNow()
        }
    }

    private fun postActiveLiveUpdate(base: Application, tag: String): NotificationManager {
        org.robolectric.Shadows.shadowOf(base).grantPermissions(android.Manifest.permission.POST_NOTIFICATIONS)
        val manager = base.getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel(LIVE_UPDATE_CHANNEL_ID, "Live", NotificationManager.IMPORTANCE_LOW),
        )
        manager.notify(
            tag,
            0,
            Notification.Builder(base, LIVE_UPDATE_CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_agent_reply)
                .setContentTitle("Running")
                .build(),
        )
        return manager
    }

    private class PermissionCheckGate(base: Application) {
        val enabled = AtomicBoolean(false)
        val staleEntered = CountDownLatch(1)
        val releaseStale = CountDownLatch(1)
        val staleReturned = CountDownLatch(1)
        private val calls = AtomicInteger(0)

        val context = object : ContextWrapper(base) {
            override fun checkPermission(permission: String, pid: Int, uid: Int): Int {
                if (enabled.get() && permission == android.Manifest.permission.POST_NOTIFICATIONS) {
                    if (calls.incrementAndGet() == 1) {
                        staleEntered.countDown()
                        releaseStale.await(3, TimeUnit.SECONDS)
                        staleReturned.countDown()
                        return PackageManager.PERMISSION_DENIED
                    }
                    return PackageManager.PERMISSION_GRANTED
                }
                return super.checkPermission(permission, pid, uid)
            }
        }
    }

}
