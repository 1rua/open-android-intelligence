package com.openandroidintelligence.mobile

import android.app.Application
import android.net.ConnectivityManager
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import com.openandroidintelligence.gateway.remote.authproduction.RemoteActiveAccount
import com.openandroidintelligence.gateway.remote.identity.RemoteRole
import com.openandroidintelligence.gateway.remote.network.AuthenticatedRemotePeer
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcChannel
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcConnectionScope
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcEvent
import com.openandroidintelligence.gateway.remote.runtime.RemotePushPeerChannel
import com.openandroidintelligence.gateway.schema.Json
import com.openandroidintelligence.gateway.schema.JsonValue
import com.openandroidintelligence.mobile.RemoteRuntimeRedesignTestData.CODEX
import com.openandroidintelligence.mobile.RemoteRuntimeRedesignTestData.PRIMARY
import com.openandroidintelligence.mobile.RemoteRuntimeRedesignTestData.TARGET
import com.openandroidintelligence.mobile.RemoteRuntimeRedesignTestData.obj
import com.openandroidintelligence.mobile.RemoteRuntimeRedesignTestData.text
import com.openandroidintelligence.mobile.push.PushDirectoryUnavailable
import com.openandroidintelligence.mobile.push.PushEndpoint
import com.openandroidintelligence.mobile.push.PushTargetTree
import com.openandroidintelligence.mobile.push.RemotePushTarget
import com.openandroidintelligence.mobile.push.RemotePushTargetNames
import com.openandroidintelligence.ui.resources.R as UiR
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowNetwork

/** Compose 连接真实目录和工作台，只替换系统网络事件来源及远端认证连接。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class RemotePushTargetDirectoryTest : RemoteRuntimeRedesignTestSupport() {
    @get:Rule val compose = createComposeRule()
    private val selected = mutableStateOf(emptySet<PushEndpoint>())
    private val leasedHosts = CopyOnWriteArrayList<String>()
    private val rpcReads = CopyOnWriteArrayList<String>()
    @Volatile private var projectRead: suspend () -> String = { "当前工作区" }

    @Test fun 多Host与Agent逐层查询且工作台保留四层选择() {
        runBlocking { openPrimary() }
        val active = requireNotNull(runtime.controller.value)
        val before = workbenchSelection()
        showTree()

        assertTrue(leasedHosts.isEmpty())
        compose.onNodeWithText("Codex").assertDoesNotExist()
        click("目标主机")
        awaitText("Pi")
        assertEquals(listOf(TARGET), leasedHosts)
        assertTrue(rpcReads.isEmpty())
        click("Codex")
        click("当前工作区")
        awaitReads(2)
        click("Pi")
        click("Pi 工作区")
        awaitReads(4)
        click("目标主机")
        click("工作台主机")
        click("Codex")
        click("当前工作区")
        awaitReads(6)

        assertEquals(listOf(TARGET, TARGET, TARGET, TARGET, TARGET, PRIMARY, PRIMARY, PRIMARY), leasedHosts)
        assertEquals(listOf("$TARGET/project/list", "$TARGET/thread/list", "$TARGET/dsh/workspaceList",
            "$TARGET/dsh/sessionList", "$PRIMARY/project/list", "$PRIMARY/thread/list"), rpcReads)
        assertSame(active, runtime.controller.value)
        assertEquals(before, workbenchSelection())
        assertFalse(connection.channel(PRIMARY).closed)
    }

    @Test fun 网络回调使已知Host离线且恢复时不采用迟到的工作区() {
        runBlocking { openPrimary() }
        val network = ShadowNetwork.newInstance(1)
        val callback = networkCallback()
        callback.onAvailable(network)
        val entered = AtomicBoolean(false)
        val release = CompletableDeferred<Unit>()
        val returned = AtomicBoolean(false)
        projectRead = {
            if (entered.compareAndSet(false, true)) {
                withContext(NonCancellable) { release.await() }
                returned.set(true)
                "迟到工作区"
            } else "当前工作区"
        }
        val saved = savedCodex().endpoint()
        selected.value = setOf(saved)
        showTree()

        try {
            click("目标主机")
            click("Codex")
            compose.waitUntil(5_000) { entered.get() }
            compose.runOnIdle { callback.onLost(network) }
            assertOffline("目标主机")
            click("已保存工作区")
            compose.onNodeWithText("已保存会话").assertIsSelected()
            assertOffline("已保存会话")
            assertEquals(listOf(TARGET, TARGET), leasedHosts)
        } finally {
            release.complete(Unit)
        }

        compose.waitUntil(5_000) { returned.get() }
        compose.runOnIdle { callback.onAvailable(network) }
        awaitText("当前工作区")
        awaitReads(3)
        compose.onNodeWithText("迟到工作区").assertDoesNotExist()
        assertEquals(listOf(TARGET, TARGET, TARGET, TARGET, TARGET), leasedHosts)
        assertEquals(setOf(saved), selected.value)
    }

    @Test fun 断网马上恢复也不能复用旧目录请求() = runBlocking {
        runtime.restoreSessionIfAvailable().finish()
        val directory = runtime.pushDirectory
        val host = directory.currentHosts().hosts.single { it.deviceId == TARGET }
        val codex = directory.agents(host).single { it.backend == "codex" }
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        projectRead = {
            entered.complete(Unit)
            release.await()
            "旧工作区"
        }
        val pending = async { runCatching { directory.workspaces(codex) }.exceptionOrNull() }
        try {
            withTimeout(5_000) { entered.await() }
            runtime.onNetworkLost()
            runtime.onNetworkAvailable()
            assertTrue(directory.currentHosts().hosts.single { it.deviceId == TARGET }.online)
        } finally {
            release.complete(Unit)
        }

        assertTrue(pending.await() is PushDirectoryUnavailable)
        assertTrue(runCatching { directory.workspaces(codex) }.exceptionOrNull() is PushDirectoryUnavailable)
        assertEquals(listOf(TARGET, TARGET), leasedHosts)
    }

    private fun workbenchSelection(): List<Any?> = with(runtime.agentConnection.value) {
        listOf(selectedHostId, activeAgent, runtime.workspaceContext.value.activeWorkspace,
            runtime.controller.value?.state?.value?.activeThreadId)
    }

    private fun showTree() = compose.setContent {
        MaterialTheme {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                PushTargetTree(runtime.pushDirectory, selected.value, enabled = true) { selected.value = it }
            }
        }
    }

    private fun awaitText(label: String) = compose.waitUntil(5_000) {
        compose.onAllNodes(hasText(label)).fetchSemanticsNodes().isNotEmpty()
    }

    private fun click(label: String) {
        awaitText(label)
        compose.onNodeWithText(label).performScrollTo().performClick()
    }

    private fun assertOffline(label: String) {
        val offline = context.getString(UiR.string.capability_status_offline)
        val row = hasText(label) and hasText(offline)
        compose.waitUntil(5_000) { compose.onAllNodes(row).fetchSemanticsNodes().isNotEmpty() }
    }

    private fun awaitReads(count: Int) = compose.waitUntil(5_000) { rpcReads.size >= count }

    private fun networkCallback(): ConnectivityManager.NetworkCallback {
        lateinit var callback: ConnectivityManager.NetworkCallback
        GatewayNetworkMonitor(
            onAvailable = { runtime.onNetworkAvailable() }, onLost = runtime::onNetworkLost,
            onRouteChanged = { runtime.onNetworkAvailable(routeChanged = true) }, register = { callback = it },
        ).start()
        return callback
    }

    private fun savedCodex(): RemotePushTarget = connection.restorableAccount.let { owner ->
        RemotePushTarget(owner.origin, owner.accountId, owner.epoch, "push-client", fingerprint(1), TARGET,
            fingerprint(2), "phone-host", fingerprint(3), "codex", "project", "saved",
            RemotePushTargetNames("目标主机", "Codex", "已保存工作区", "已保存会话"))
    }

    override fun accountBoundary(): RemoteAccountConnection = object : RemoteAccountConnection by connection {
        override suspend fun listHosts() = connection.listHosts().map { host ->
            host.copy(name = when (host.deviceId) {
                PRIMARY -> "工作台主机"
                TARGET -> "目标主机"
                else -> host.name
            })
        }

        override suspend fun <T> withPushHost(
            account: RemoteActiveAccount,
            hostDeviceId: String,
            action: suspend (RemotePushPeerChannel) -> T,
        ): T {
            leasedHosts += hostDeviceId
            val channel = DirectoryChannel(account, hostDeviceId)
            return try {
                action(testLease(channel) { !channel.closed && connection.account.value == account })
            } finally {
                channel.close()
            }
        }
    }

    private inner class DirectoryChannel(owner: RemoteActiveAccount, host: String) : RemoteRpcChannel {
        override val scope = RemoteRpcConnectionScope(owner.origin, owner.accountId, host, "push-client", "push-lease", 1)
        override val capabilities = setOf(CODEX, "agent.acp.v1", "agent.acp.pi.v1")
        override val events = emptyFlow<RemoteRpcEvent>()
        @Volatile var closed = false
            private set

        override suspend fun invoke(method: String, params: JsonValue.JObject, requestId: String, timeoutMs: Long): JsonValue {
            check(!closed)
            check(method == "codex.app.call" || method == "agent.acp.call")
            val route = requireNotNull(params.text("method"))
            rpcReads += "${scope.hostDeviceId}/$route"
            return when (route) {
                "project/list" -> obj("data" to listOf(obj("id" to "project", "name" to projectRead(),
                    "roots" to listOf(obj("path" to "/project")))))
                "thread/list" -> obj("data" to emptyList<Any>())
                "dsh/workspaceList" -> Json.of(listOf(obj("path" to "/pi", "title" to "Pi 工作区")))
                "dsh/sessionList" -> obj("items" to emptyList<Any>())
                else -> error("意外目录调用 $route")
            }
        }

        override suspend fun close() { closed = true }
    }

    private fun testLease(channel: RemoteRpcChannel, current: () -> Boolean): RemotePushPeerChannel {
        val peer = AuthenticatedRemotePeer(channel.scope, fingerprint(1), fingerprint(2), RemoteRole.CLIENT)
        // 测试只在认证后的连接边界构造租约，避免向业务模块开放租约构造器。
        return RemotePushPeerChannel::class.java.getConstructor(RemoteRpcChannel::class.java,
            AuthenticatedRemotePeer::class.java, Function0::class.java).newInstance(channel, peer, current)
    }

    private fun fingerprint(digit: Int) = "sha256:" + digit.toString().repeat(64)
}
