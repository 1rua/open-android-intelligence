package com.openandroidintelligence.mobile

import com.openandroidintelligence.gateway.remote.authproduction.RemoteActiveAccount
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcException
import com.openandroidintelligence.mobile.RemoteRuntimeRedesignTestData.ACCOUNT
import com.openandroidintelligence.mobile.RemoteRuntimeRedesignTestData.MAIN_SESSION
import com.openandroidintelligence.mobile.RemoteRuntimeRedesignTestData.NEXT_SESSION
import com.openandroidintelligence.mobile.RemoteRuntimeRedesignTestData.ORIGIN
import com.openandroidintelligence.mobile.RemoteRuntimeRedesignTestData.PRIMARY
import com.openandroidintelligence.mobile.RemoteRuntimeRedesignTestData.agent
import com.openandroidintelligence.mobile.RemoteRuntimeRedesignTestData.local
import com.openandroidintelligence.mobile.diagnostics.RuntimeLogCode
import com.openandroidintelligence.mobile.diagnostics.RuntimeLogEvent
import com.openandroidintelligence.mobile.diagnostics.RuntimeLogEvent.SESSION_ACTIVATED
import com.openandroidintelligence.mobile.diagnostics.RuntimeLogEvent.SESSION_SWITCHED
import com.openandroidintelligence.mobile.diagnostics.RuntimeLogLevel
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = OpenAndroidIntelligenceApplication::class)
class RemoteRuntimeDiagnosticsTest : RemoteRuntimeRedesignTestSupport() {
    private val logStore get() = requireNotNull((context as OpenAndroidIntelligenceApplication).runtimeLogStore)
    private val selected get() = requireNotNull(runtime.controller.value)

    @Test fun `从工作台发起连接超时后立即可读错误记录`(): Unit = runBlocking {
        runtime.restoreSessionIfAvailable().finish()
        connection.connectHook = { withTimeout(20L) { awaitCancellation() } }

        runtime.selectAgent(agent(PRIMARY, "harness")).finish()

        assertEquals("CONNECT_TIMEOUT", runtime.agentConnection.value.errorCode)
        val failure = logStore.snapshot().records.single { it.event == RuntimeLogEvent.CONNECTION_FAILED }
        assertEquals(RuntimeLogLevel.ERROR, failure.level)
        assertEquals(RuntimeLogCode.TIMEOUT, failure.code)
    }

    @Test fun `重复选择同一会话不记日志而跨工作区同名会话只记录一次切换`(): Unit = runBlocking {
        // 两个工作区都要实际包含 s1，且第二个工作区默认打开 s2，才能区分明确选择与目录自动恢复。
        connection.secondWorkspaceSessionIds += MAIN_SESSION
        connection.sessionsByRecentUpdate = listOf("s2", MAIN_SESSION, NEXT_SESSION, "s3", "s4")
        openPrimary()
        val old = selected
        val mainId = local(MAIN_SESSION)
        runtime.selectWorkspace(workspace("one"), mainId).finish()
        assertSame(old, selected)
        assertSessionEvents(SESSION_ACTIVATED)

        runtime.selectWorkspace(workspace("two"), mainId).finish()
        assertNotSame(old, selected)
        assertEquals(mainId, selected.state.value.activeThreadId)
        old.openThread(local(NEXT_SESSION))
        assertEquals(mainId, selected.state.value.activeThreadId)
        assertSessionEvents(SESSION_ACTIVATED, SESSION_SWITCHED)
        assertLogExcludes(ACCOUNT, PRIMARY, ORIGIN, mainId, local(NEXT_SESSION))
    }

    @Test fun `临时下线保留会话而发布空工作台后再打开算激活`(): Unit = runBlocking {
        openPrimary()
        val online = selected
        connection.connectHook = { throw RemoteRpcException("NETWORK_UNREACHABLE") }
        runtime.onNetworkLost()
        awaitAgent { it.phase == AgentConnectionPhase.OFFLINE }
        assertSame(online, selected)
        assertEquals(local(MAIN_SESSION), selected.state.value.activeThreadId)
        assertSessionEvents(SESSION_ACTIVATED)

        runtime.selectWorkspace(workspace("two")).finish()
        assertEquals("two", runtime.workspaceContext.value.activeWorkspace?.workspaceId)
        assertNull(selected.state.value.activeThreadId)
        assertSessionEvents(SESSION_ACTIVATED)

        selected.openThread(local("s2"))
        assertEquals(local("s2"), selected.state.value.activeThreadId)
        assertSessionEvents(SESSION_ACTIVATED, SESSION_ACTIVATED)
    }

    @Test fun `目标缓存会话和指定会话不重复计数`(): Unit = runBlocking {
        // 生产环境在连接协程之外另有独立界面队列，不能依赖同步替身立即打开。
        restartRuntime(Dispatchers.Default.limitedParallelism(1))
        openPrimary()
        val first = workspace("one")
        val second = workspace("two")
        runtime.selectWorkspace(second, local("s2")).finish()
        selected.flushPendingPersistence()
        runtime.selectWorkspace(first, local(MAIN_SESSION)).finish()
        assertSessionEvents(SESSION_ACTIVATED, SESSION_SWITCHED, SESSION_SWITCHED)

        // 在订阅者实际收到新工作台时取值，不能先发布缓存的会话再改成用户点选的会话。
        val previous = selected
        val firstFrame = async(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
            withTimeout(5_000) { runtime.controller.filterNotNull().first { it !== previous }.state.value.activeThreadId }
        }
        runtime.selectWorkspace(second, local("s3")).finish()
        assertEquals(local("s3"), firstFrame.await())
        assertEquals(local("s3"), selected.state.value.activeThreadId)
        assertSessionEvents(SESSION_ACTIVATED, SESSION_SWITCHED, SESSION_SWITCHED, SESSION_SWITCHED)
    }

    @Test fun `跨工作区点开回复通知只发布指定会话`(): Unit = runBlocking {
        openPrimary()
        val first = workspace("one")
        runtime.selectWorkspace(workspace("two"), local("s2")).finish()
        selected.flushPendingPersistence()
        val destination = selected.localConversationScope
        val message = ReplyNotificationTarget(destination.profileId, destination.accountId, local("s3"), destination.gatewayId)
        runtime.selectWorkspace(first, local(MAIN_SESSION)).finish()
        assertTrue(runtime.openReplyNotification(message))
        assertEquals(message.conversationId, selected.state.value.activeThreadId)
        assertSessionEvents(SESSION_ACTIVATED, SESSION_SWITCHED, SESSION_SWITCHED, SESSION_SWITCHED)
    }

    @Test fun `退出原账号后新账号同名会话算激活`(): Unit = runBlocking {
        openPrimary()
        val old = selected
        val next = RemoteActiveAccount(ORIGIN, "diagnostics-next-account", 2)
        runtime.logout().finish()
        assertNull(runtime.controller.value)
        connection.restorableAccount = next
        runtime.restoreSessionIfAvailable().finish()
        runtime.selectAgent(agent(PRIMARY, "harness").copy(accountId = next.accountId), initialThreadId = local(MAIN_SESSION)).finish()

        assertEquals(next.accountId, selected.localConversationScope.accountId)
        assertEquals(local(MAIN_SESSION), selected.state.value.activeThreadId)
        old.openThread(local(NEXT_SESSION))
        assertSessionEvents(SESSION_ACTIVATED, SESSION_ACTIVATED)
        assertLogExcludes(ACCOUNT, next.accountId, local(MAIN_SESSION))
    }

    private fun workspace(id: String) = runtime.workspaceContext.value.workspaces.single { it.endpoint.key.workspaceId == id }

    private fun assertSessionEvents(vararg expected: RuntimeLogEvent) {
        // 同步标记提交普通日志，断言可立即读取当前记录。
        logStore.record(RuntimeLogLevel.ERROR, RuntimeLogEvent.RTC_DIAGNOSTIC, RuntimeLogCode.RTC_TEXT_DECODE_FAILED)
        val sessions = logStore.snapshot().records.map { it.event }.filter { it == SESSION_ACTIVATED || it == SESSION_SWITCHED }
        assertEquals(expected.toList(), sessions)
    }

    private fun assertLogExcludes(vararg identifiers: String) {
        val text = context.noBackupFilesDir.resolve("diagnostics/runtime-log-v1.jsonl").readText()
        identifiers.forEach { assertFalse(text.contains(it)) }
    }
}
