package com.openandroidintelligence.mobile

import android.app.Application
import android.net.ConnectivityManager
import android.net.LinkProperties
import com.openandroidintelligence.gateway.diagnostics.GatewayLog
import com.openandroidintelligence.mobile.RemoteRuntimeRedesignTestData.PRIMARY
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowNetwork

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class RemoteRuntimeConnectionTraceTest : RemoteRuntimeRedesignTestSupport() {
    @Test
    fun `Android 只记录影响工作台的网络回调并使用匿名序号`(): Unit = runBlocking {
        openPrimary()
        val records = CopyOnWriteArrayList<JSONObject>()
        val previousSink = GatewayLog.sink
        GatewayLog.sink = { tag, message ->
            if (tag == "OaiConnection") records += JSONObject(message)
        }
        try {
            val callback = registerNetworkCallback()
            val first = ShadowNetwork.newInstance(713)
            val next = ShadowNetwork.newInstance(914)
            callback.onAvailable(first)
            callback.onAvailable(first)
            callback.onAvailable(next)
            callback.onLost(first)
            callback.onLinkPropertiesChanged(next, LinkProperties().apply { interfaceName = "local-first" })
            callback.onLinkPropertiesChanged(next, LinkProperties().apply { interfaceName = "local-second" })
            callback.onLost(next)
            callback.onLost(next)

            awaitAgent { it.phase == AgentConnectionPhase.OFFLINE }
            val callbacks = records.filter { it.getString("type") == "ANDROID_NETWORK_CALLBACK" }
            assertEquals(listOf("AVAILABLE", "AVAILABLE", "LINK_PROPERTIES_CHANGED", "LOST"),
                callbacks.map { it.getString("reason") })
            assertEquals(listOf(1L, 2L, 2L, 2L), callbacks.map { it.getLong("networkSequence") })
            val allowed = setOf("type", "reason", "networkSequence", "generation", "attempt", "result",
                "at", "monotonicMs", "bootId", "sequence", "elapsedMs")
            assertEquals(List(4) { allowed }, callbacks.map { it.keys().asSequence().toSet() })
        } finally {
            GatewayLog.sink = previousSink
        }
    }

    @Test
    fun `Android 断网后恢复同一个工作台并记录主动关线和新路由`(): Unit = runBlocking {
        openPrimary()
        val workbench = requireNotNull(runtime.controller.value)
        val oldChannel = connection.channel(PRIMARY)
        val callback = registerNetworkCallback()
        val initial = ShadowNetwork.newInstance(715)
        val records = CopyOnWriteArrayList<JSONObject>()
        val restored = CompletableDeferred<Unit>()
        val previousSink = GatewayLog.sink
        GatewayLog.sink = { tag, message ->
            if (tag == "OaiConnection") JSONObject(message).also {
                records += it
                if (it.getString("type") == "WORKBENCH_RECONNECT_FINISHED") restored.complete(Unit)
            }
        }
        try {
            callback.onAvailable(initial)
            callback.onLost(initial)
            awaitAgent { it.phase == AgentConnectionPhase.OFFLINE }
            callback.onAvailable(ShadowNetwork.newInstance(916))
            awaitAgent { it.phase == AgentConnectionPhase.CONNECTED }
            assertSame(workbench, runtime.controller.value)
            assertTrue(workbench.state.value.isOnline)
            val close = records.single { it.getString("type") == "WORKBENCH_CLOSE_REQUESTED" }
            assertEquals("NETWORK_LOST", close.getString("reason"))
            assertEquals(oldChannel.scope.generation, close.getLong("generation"))
            withTimeout(RemoteRuntimeRedesignTestData.TEST_TIMEOUT) { restored.await() }
            val start = records.single { it.getString("type") == "WORKBENCH_RECONNECT_TRIGGERED" }
            val finish = records.single { it.getString("type") == "WORKBENCH_RECONNECT_FINISHED" }
            assertEquals("NETWORK_ROUTE_CHANGED", start.getString("reason"))
            assertEquals(start.getLong("attempt"), finish.getLong("attempt"))
            assertEquals("RESTORED", finish.getString("result"))
            val generation = connection.channel(PRIMARY).scope.generation
            assertEquals(generation, finish.getLong("generation"))
            val route = records.single { it.getString("type") == "WORKBENCH_ROUTE_CHANGED" }
            assertEquals("LAN", route.getString("route"))
            assertEquals(generation, route.getLong("generation"))
        } finally {
            GatewayLog.sink = previousSink
        }
    }

    private fun registerNetworkCallback(): ConnectivityManager.NetworkCallback {
        GatewayNetworkMonitor(
            context = context,
            onAvailable = { runtime.onNetworkAvailable() },
            onLost = { runtime.onNetworkLost() },
            onRouteChanged = { runtime.onNetworkAvailable(routeChanged = true) },
        ).start()
        return shadowOf(context.getSystemService(ConnectivityManager::class.java)).networkCallbacks.single()
    }
}
