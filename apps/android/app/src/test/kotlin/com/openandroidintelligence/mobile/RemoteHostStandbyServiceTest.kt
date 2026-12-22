package com.openandroidintelligence.mobile

import android.app.Application
import android.app.Notification
import android.app.Service
import android.content.pm.ServiceInfo
import android.content.Intent
import android.os.Build
import android.os.Looper
import android.os.PowerManager
import java.io.IOException
import java.time.Duration
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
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
import org.robolectric.shadows.ShadowPowerManager

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [31, 35], application = RemoteHostStandbyServiceTest.Owner::class)
class RemoteHostStandbyServiceTest {
    class Owner : Application(), RemoteStandbyOwner {
        override val standbyVisible = MutableStateFlow(false)
        val standby = MutableStateFlow(true)
        @Volatile var restores = 0
        @Volatile var releases = 0
        @Volatile var active = false
        var blockRestore: CompletableDeferred<Unit>? = null
        var failFirstRestore = false
        var denyRestore = false
        val restored = CompletableDeferred<Unit>()
        override fun canRestoreHostStandby() = standby.value
        override suspend fun restoreHostStandby() = standby.also {
            restores++
            if (denyRestore) throw SecurityException("测试服务接管权限被拒")
            if (failFirstRestore && restores == 1) throw IOException("测试凭据暂时无法读取")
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

    @Test fun 系统豁免且待命已接管时保持后台调度并在撤权后释放() = runBlocking {
        val app = RuntimeEnvironment.getApplication() as Owner
        val power = shadowOf(app.getSystemService(PowerManager::class.java))
        power.setIgnoringBatteryOptimizations(app.packageName, true)
        ShadowPowerManager.clearWakeLocks()
        val controller = Robolectric.buildService(RemoteHostStandbyService::class.java).create()
        val main = shadowOf(Looper.getMainLooper())
        try {
            if (!controller.get().startStandby(7)) return@runBlocking
            withTimeout(5_000) { app.restored.await() }
            withTimeout(5_000) { while (app.standby.subscriptionCount.value == 0) { main.idle(); delay(10) } }
            main.idle()
            assertTrue("已授权待命需要保持后台调度", ShadowPowerManager.getLatestWakeLock()?.isHeld == true)
            main.idleFor(Duration.ofSeconds(65))
            assertTrue(ShadowPowerManager.getLatestWakeLock().isHeld)
            app.standbyVisible.value = true
            main.idle()
            assertFalse(ShadowPowerManager.getLatestWakeLock().isHeld)
            power.setIgnoringBatteryOptimizations(app.packageName, false)
            app.standbyVisible.value = false
            main.idle()
            assertFalse(ShadowPowerManager.getLatestWakeLock().isHeld)
            app.standbyVisible.value = true
            main.idle()
            power.setIgnoringBatteryOptimizations(app.packageName, true)
            app.standbyVisible.value = false
            main.idle()
            assertTrue(ShadowPowerManager.getLatestWakeLock().isHeld)
            app.standby.value = false
            main.idle()
            assertFalse(ShadowPowerManager.getLatestWakeLock().isHeld)
        } finally {
            controller.destroy()
            power.setIgnoringBatteryOptimizations(app.packageName, false)
        }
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

    @Test fun 系统重建的服务持有通知并在暂时读失败后恢复原授权() = runBlocking {
        val app = RuntimeEnvironment.getApplication() as Owner
        val verified = CompletableDeferred<Unit>()
        app.failFirstRestore = true
        app.blockRestore = verified
        val controller = Robolectric.buildService(RemoteHostStandbyService::class.java).create()
        try {
            val service = controller.get()
            if (!service.startStandby(9)) return@runBlocking
            val shadow = shadowOf(service)
            val main = shadowOf(Looper.getMainLooper())
            withTimeout(5_000) {
                while (app.restores < 2 && !shadow.isStoppedBySelf) {
                    main.idleFor(Duration.ofSeconds(1))
                    delay(10)
                }
            }
            assertFalse("暂时读失败后应留在已有通知的服务内重试", shadow.isStoppedBySelf)
            assertNotNull(shadow.lastForegroundNotification)
            assertFalse("新一轮读取完成前不得发布待命", app.active)

            verified.complete(Unit)
            withTimeout(5_000) { app.restored.await() }
            assertTrue(app.active)
            app.standby.value = false
            withTimeout(5_000) { while (!shadow.isStoppedBySelf) { main.idle(); delay(10) } }
            assertEquals(9, shadow.stopSelfResultId)
            assertEquals("明确撤权后不再进行凭据读取", 2, app.restores)
        } finally {
            verified.complete(Unit)
            controller.destroy()
        }
    }

    @Test fun 恢复凭据期间重复启动服务复用在途恢复且结束最新启动() = runBlocking {
        if (!BuildConfig.ALLOW_PHONE_CONTROL) return@runBlocking
        val app = RuntimeEnvironment.getApplication() as Owner
        val gate = CompletableDeferred<Unit>()
        app.blockRestore = gate
        val controller = Robolectric.buildService(RemoteHostStandbyService::class.java).create()
        try {
            val service = controller.get()
            assertTrue(service.startStandby(1))
            withTimeout(5_000) { while (app.restores == 0) { shadowOf(Looper.getMainLooper()).idle(); delay(10) } }
            assertTrue(service.startStandby(2))
            gate.complete(Unit)
            withTimeout(5_000) { app.restored.await() }
            app.standby.value = false
            val shadow = shadowOf(service)
            withTimeout(5_000) { while (!shadow.isStoppedBySelf) { shadowOf(Looper.getMainLooper()).idle(); delay(10) } }
            assertEquals("重复启动不能重新读取或取消在途凭据恢复", 1, app.restores)
            assertEquals("授权结束时按最新一次系统启动编号停止服务", 2, shadow.stopSelfResultId)
        } finally {
            gate.complete(Unit)
            controller.destroy()
        }
    }

    @Test fun 服务异步接管权限被拒后向本次请求反馈拒绝() = runBlocking {
        if (!BuildConfig.ALLOW_PHONE_CONTROL) return@runBlocking
        val app = RuntimeEnvironment.getApplication() as Owner
        app.denyRestore = true
        val pending = async(start = CoroutineStart.UNDISPATCHED) { RemoteHostStandbyService.requestStartAndAwaitFailure(app) }
        val intent: Intent = requireNotNull(shadowOf(app).nextStartedService)
        val controller = Robolectric.buildService(RemoteHostStandbyService::class.java).create()
        try {
            assertEquals(Service.START_STICKY, controller.get().onStartCommand(intent, 0, 2))
            withTimeout(5_000) { while (!pending.isCompleted) { shadowOf(Looper.getMainLooper()).idle(); delay(10) } }
            assertEquals(StandbyStart.PERMISSION_DENIED, pending.await())
            assertFalse(app.active)
            assertTrue(shadowOf(controller.get()).isStoppedBySelf)
        } finally {
            pending.cancel()
            controller.destroy()
        }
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
    @Test fun 后台启动请求未由服务接管时继续恢复待命() = runTest {
        val enabled = MutableStateFlow(true)
        val running = MutableStateFlow(false)
        val visible = MutableStateFlow(false)
        var requests = 0
        backgroundScope.launch {
            maintainHostStandby(enabled, running, visible, { true }) {
                requests++
                StandbyStart.REQUESTED
            }
        }
        runCurrent()
        assertEquals(1, requests)

        advanceTimeBy(60_000)
        runCurrent()
        assertTrue("系统已接收请求但服务未接管时仍需恢复待命", requests > 1)

        running.value = true
        runCurrent()
        val requestsAtTakeover = requests
        advanceTimeBy(60_000)
        assertEquals("服务接管后不再请求启动", requestsAtTakeover, requests)
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test fun 明确拒绝启动权限后切换前后台不重试直到重新授权() = runTest {
        val enabled = MutableStateFlow(true)
        val visible = MutableStateFlow(true)
        var requests = 0
        backgroundScope.launch {
            maintainHostStandby(enabled, MutableStateFlow(false), visible, { false }) {
                requests++
                StandbyStart.PERMISSION_DENIED
            }
        }
        runCurrent()
        assertEquals(1, requests)
        visible.value = false
        runCurrent()
        visible.value = true
        runCurrent()
        advanceTimeBy(60_000)
        assertEquals("已有授权下的权限拒绝不能被切回前台清除", 1, requests)

        enabled.value = false
        runCurrent()
        enabled.value = true
        runCurrent()
        assertEquals(2, requests)
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test fun 系统多次临时拒绝时逐步延长重试且撤销授权可取消() = runTest {
        val allowed = MutableStateFlow(true)
        var attempts = 0
        backgroundScope.launch {
            maintainHostStandby(allowed, MutableStateFlow(false), MutableStateFlow(true), { false }) {
                attempts++
                StandbyStart.RESTRICTED
            }
        }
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
        backgroundScope.launch {
            maintainHostStandby(MutableStateFlow(true), MutableStateFlow(false), visible, { false }) {
                attempts++
                decision
            }
        }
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
