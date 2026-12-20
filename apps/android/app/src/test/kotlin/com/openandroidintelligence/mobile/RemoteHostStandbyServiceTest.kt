package com.openandroidintelligence.mobile

import android.app.Application
import android.app.Notification
import android.app.Service
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Looper
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [31, 35], application = RemoteHostStandbyServiceTest.Owner::class)
class RemoteHostStandbyServiceTest {
    class Owner : Application(), RemoteStandbyOwner {
        val standby = MutableStateFlow(true)
        @Volatile var restores = 0
        @Volatile var releases = 0
        @Volatile var active = false
        var blockRestore: CompletableDeferred<Unit>? = null
        val restored = CompletableDeferred<Unit>()
        override fun canRestoreHostStandby() = standby.value
        override suspend fun restoreHostStandby() = standby.also {
            restores++
            // 模拟已进入凭据事务、直到返回前都无法被外部取消的本地恢复。
            blockRestore?.let { gate -> withContext(NonCancellable) { gate.await() } }
            active = true
            restored.complete(Unit)
        }
        override fun stopHostStandby() {
            active = false
            releases++
        }
    }

    /** 直接重建服务也必须遵守分发限制，Play 既不能启动前台通知，也不能恢复待命。 */
    private fun RemoteHostStandbyService.startStandby(startId: Int): Boolean {
        val result = onStartCommand(null, 0, startId)
        if (BuildConfig.FLAVOR == "full") {
            assertEquals(Service.START_STICKY, result)
            return true
        }
        val shadow = shadowOf(this)
        assertEquals(Service.START_NOT_STICKY, result)
        assertTrue(shadow.isStoppedBySelf)
        assertEquals(startId, shadow.stopSelfResultId)
        assertNull(shadow.lastForegroundNotification)
        assertFalse((application as Owner).active)
        return false
    }

    @Test fun 服务销毁和凭据恢复重叠时迟到的恢复也须释放待命() = runBlocking {
        val app = RuntimeEnvironment.getApplication() as Owner
        val gate = CompletableDeferred<Unit>()
        app.blockRestore = gate
        val controller = Robolectric.buildService(RemoteHostStandbyService::class.java).create()
        try {
            if (!controller.get().startStandby(5)) return@runBlocking
            withTimeout(5_000) { while (app.restores == 0) { shadowOf(Looper.getMainLooper()).idle(); delay(10) } }
        } finally {
            controller.destroy()
            gate.complete(Unit)
        }
        withTimeout(5_000) {
            app.restored.await()
            while (app.releases == 0) { shadowOf(Looper.getMainLooper()).idle(); delay(10) }
        }
        assertFalse("服务已销毁，迟到的恢复不能继续持有手机控制", app.active)
        assertEquals(1, app.releases)
    }

    @Test fun 未授权的系统服务重建完成检查后即退出() = runBlocking {
        val app = RuntimeEnvironment.getApplication() as Owner
        app.standby.value = false
        val controller = Robolectric.buildService(RemoteHostStandbyService::class.java).create()
        try {
            val service = controller.get()
            if (!service.startStandby(8)) return@runBlocking
            val shadow = shadowOf(service)
            withTimeout(5_000) { while (!shadow.isStoppedBySelf) { shadowOf(Looper.getMainLooper()).idle(); delay(10) } }
            assertEquals(8, shadow.stopSelfResultId)
            assertEquals(1, app.restores)
        } finally { controller.destroy() }
        assertEquals(1, app.releases)
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test fun 退后台后才完成账号恢复时仅系统允许的应用启动且复用已经运行的服务() = runTest {
        val visible = MutableStateFlow(false)
        val enabled = MutableStateFlow(false)
        val running = MutableStateFlow(false)
        var exempt = false
        var attempts = 0
        backgroundScope.launch {
            maintainHostStandby(enabled, running, visible, { exempt }) {
                attempts++
                StandbyStart.REQUESTED
            }
        }
        runCurrent()
        enabled.value = true
        runCurrent()
        assertEquals(0, attempts)
        visible.value = true
        runCurrent()
        assertEquals(1, attempts)
        running.value = true
        runCurrent()
        visible.value = false
        runCurrent()
        visible.value = true
        runCurrent()
        assertEquals(1, attempts)
        exempt = true
        visible.value = false
        runCurrent()
        running.value = false
        runCurrent()
        assertEquals(2, attempts)
        enabled.value = false
        runCurrent()
        enabled.value = true
        runCurrent()
        assertEquals(3, attempts)
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test fun 系统多次临时拒绝时逐步延长重试且撤销授权可取消() = runTest {
        val allowed = MutableStateFlow(true)
        var attempts = 0
        backgroundScope.launch { allowed.startVisibleHostStandby { attempts++; StandbyStart.RESTRICTED } }
        runCurrent()
        advanceTimeBy(2_999)
        assertEquals(2, attempts)
        advanceTimeBy(1)
        runCurrent()
        assertEquals(3, attempts)
        allowed.value = false
        advanceTimeBy(60_000)
        assertEquals(3, attempts)
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test fun 系统短暂拒绝后可见状态重试而退到后台时立即取消() = runTest {
        val visible = MutableStateFlow(true)
        var attempts = 0
        var decision = StandbyStart.RESTRICTED
        backgroundScope.launch { visible.startVisibleHostStandby { attempts++; decision } }
        runCurrent()
        assertEquals(1, attempts)
        decision = StandbyStart.REQUESTED
        advanceTimeBy(1_000); runCurrent()
        assertEquals(2, attempts)
        visible.value = false; runCurrent()
        decision = StandbyStart.RESTRICTED
        visible.value = true; runCurrent()
        visible.value = false; runCurrent()
        advanceTimeBy(1_000); runCurrent()
        assertEquals(3, attempts)
        decision = StandbyStart.PERMISSION_DENIED
        visible.value = true; runCurrent()
        advanceTimeBy(1_000); runCurrent()
        assertEquals(4, attempts)
    }

    @Test fun 系统重建时优先展示受控通知且只在授权有效时维持服务() = runBlocking {
        val app = RuntimeEnvironment.getApplication() as Owner
        val controller = Robolectric.buildService(RemoteHostStandbyService::class.java).create()
        try {
            val service = controller.get()
            if (!service.startStandby(7)) return@runBlocking
            val shadow = shadowOf(service)
            val notification = requireNotNull(shadow.lastForegroundNotification)
            assertEquals(RemoteHostStandbyService.NOTIFICATION_ID, shadow.lastForegroundNotificationId)
            assertEquals(RemoteHostStandbyService.CHANNEL, notification.channelId)
            assertTrue(notification.flags and Notification.FLAG_ONGOING_EVENT != 0)
            if (Build.VERSION.SDK_INT >= 34) assertEquals(ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE, service.foregroundServiceType)
            withTimeout(5_000) { while (app.restores == 0) { shadowOf(Looper.getMainLooper()).idle(); delay(10) } }
            assertFalse(shadow.isStoppedBySelf)
            app.standby.value = false
            withTimeout(5_000) { while (!shadow.isStoppedBySelf) { shadowOf(Looper.getMainLooper()).idle(); delay(10) } }
            assertEquals(7, shadow.stopSelfResultId)
        } finally { controller.destroy() }
        assertEquals(1, app.releases)
    }
}
