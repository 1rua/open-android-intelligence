package com.openandroidintelligence.mobile

import android.app.Application
import android.app.job.JobInfo
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.BatteryManager
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import com.openandroidintelligence.conversation.remote.BackendId
import com.openandroidintelligence.conversation.remote.RemoteServiceOrigin
import com.openandroidintelligence.gateway.remote.authproduction.RemoteActiveAccount
import com.openandroidintelligence.gateway.remote.network.RemoteHostDevice
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowNetwork
import org.robolectric.shadows.ShadowNetworkCapabilities

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class RemoteHistoryPrefetchJobTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val account = RemoteActiveAccount("https://remote.example", "owner", 1)
    private val agent = AgentKey(RemoteServiceOrigin.fromCanonicalOrigin(account.origin), account.accountId, "primary", BackendId("codex"))

    @Test fun 周期任务要求充电和非计量WiFi且只携带选择版本() {
        val job = RemoteHistoryPrefetchSelection.jobInfo(context, "v1")
        val request = requireNotNull(job.requiredNetwork)

        assertTrue(job.isPeriodic)
        assertTrue(job.isPersisted)
        assertTrue(job.isRequireCharging)
        assertEquals(JobInfo.PRIORITY_LOW, job.priority)
        assertEquals(30 * 60_000L, job.intervalMillis)
        assertTrue(request.hasTransport(NetworkCapabilities.TRANSPORT_WIFI))
        assertFalse(request.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR))
        assertTrue(request.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED))
        assertEquals(setOf(RemoteHistoryPrefetchSelection.VERSION), job.extras.keySet())
    }

    @Test fun 冷进程恢复已确认选择且同账号换代与切换Host使旧位置失效() {
        val selection = RemoteHistoryPrefetchSelection(context)
        selection.confirm(account, agent)
        val old = requireNotNull(selection.target(account))
        val position = RemotePrefetchPosition("workspace", "cursor")
        selection.savePosition(old, position)
        val restored = RemoteHistoryPrefetchSelection(context)
        assertEquals(old, restored.target(account))
        assertEquals(position, restored.position(old))
        assertNull(restored.target(account.copy(epoch = 2)))

        val switched = agent.copy(hostId = "secondary")
        restored.confirm(account, switched)
        val current = requireNotNull(restored.target(account))
        assertNotEquals(old.version, current.version)
        assertEquals(switched, current.agent)
        restored.savePosition(old, position)
        assertNull(restored.position(current))
        restored.clear()
        assertNull(restored.target(account))
    }

    @Test fun 切换当前后端和Host离线均失去后台资格() {
        val target = RemotePrefetchTarget("v1", agent, account.epoch)
        val online = AgentConnectionState(account = account, activeAgent = agent)

        assertTrue(permitsHistoryPrefetchTarget(online, target))
        assertFalse(permitsHistoryPrefetchTarget(online.copy(activeAgent = agent.copy(backendId = BackendId("harness"))), target))
        assertFalse(permitsHistoryPrefetchTarget(online.copy(hosts = listOf(RemoteHostDevice(agent.hostId, "Host", "linux", "member", false))), target))
        assertFalse(permitsHistoryPrefetchTarget(online.copy(account = account.copy(epoch = 2)), target))
    }

    @Test fun 在途任务仅响应所属WiFi丢失并清理回调() = runBlocking {
        val connectivity = shadowOf(context.getSystemService(ConnectivityManager::class.java))
        val battery = shadowOf(context.getSystemService(BatteryManager::class.java))
        val network = ShadowNetwork.newInstance(42)
        val wifi = wifiCapabilities()
        connectivity.setNetworkCapabilities(network, wifi)
        battery.setIsCharging(true)
        val conditions = PrefetchJobConditions(context, network)
        val entered = CompletableDeferred<Unit>()
        val task = launch { conditions.watch(onLost = { coroutineContext[kotlinx.coroutines.Job]?.cancel() }) {
            entered.complete(Unit)
            awaitCancellation()
        } }
        entered.await()
        val callback = connectivity.networkCallbacks.single()
        callback.onLost(ShadowNetwork.newInstance(43))
        assertTrue(task.isActive)
        callback.onLost(network)
        task.join()
        assertTrue(task.isCancelled)
        assertTrue(connectivity.networkCallbacks.isEmpty())
    }

    @Test fun 拔电后在途任务立即取消且计量WiFi不满足启动条件() = runBlocking {
        val connectivity = shadowOf(context.getSystemService(ConnectivityManager::class.java))
        val battery = shadowOf(context.getSystemService(BatteryManager::class.java))
        val network = ShadowNetwork.newInstance(44)
        val wifi = wifiCapabilities()
        connectivity.setNetworkCapabilities(network, wifi)
        battery.setIsCharging(true)
        val conditions = PrefetchJobConditions(context, network)
        val lost = CompletableDeferred<Unit>()
        val entered = CompletableDeferred<Unit>()
        val task = launch { conditions.watch(onLost = { lost.complete(Unit) }) {
            entered.complete(Unit)
            awaitCancellation()
        } }
        entered.await()
        try {
            battery.setIsCharging(false)
            context.sendBroadcast(Intent(Intent.ACTION_POWER_DISCONNECTED))
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(lost.isCompleted)
            assertFalse(conditions.isAvailable())
            battery.setIsCharging(true)
            shadowOf(wifi).removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
            assertFalse(conditions.isAvailable())
        } finally {
            task.cancelAndJoin()
        }
    }

    private fun wifiCapabilities(): NetworkCapabilities = ShadowNetworkCapabilities.newInstance().also {
        shadowOf(it).addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
        shadowOf(it).addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
    }
}
