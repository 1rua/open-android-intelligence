package com.openandroidintelligence.mobile

import android.app.Application
import com.openandroidintelligence.conversation.remote.SessionTaskStatus
import com.openandroidintelligence.conversation.state.Loadable
import com.openandroidintelligence.conversation.state.WorkbenchController
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcException
import com.openandroidintelligence.mobile.RemoteRuntimeRedesignTestData.ACP_SESSION
import com.openandroidintelligence.mobile.RemoteRuntimeRedesignTestData.CHILD_SESSION
import com.openandroidintelligence.mobile.RemoteRuntimeRedesignTestData.CHILD_TITLE
import com.openandroidintelligence.mobile.RemoteRuntimeRedesignTestData.CODEX_SESSION
import com.openandroidintelligence.mobile.RemoteRuntimeRedesignTestData.JOB_ID
import com.openandroidintelligence.mobile.RemoteRuntimeRedesignTestData.MAIN_SESSION
import com.openandroidintelligence.mobile.RemoteRuntimeRedesignTestData.NEXT_SESSION
import com.openandroidintelligence.mobile.RemoteRuntimeRedesignTestData.PRIMARY
import com.openandroidintelligence.mobile.RemoteRuntimeRedesignTestData.TEST_TIMEOUT
import com.openandroidintelligence.mobile.RemoteRuntimeRedesignTestData.assistantRecord
import com.openandroidintelligence.mobile.RemoteRuntimeRedesignTestData.child
import com.openandroidintelligence.mobile.RemoteRuntimeRedesignTestData.job
import com.openandroidintelligence.mobile.RemoteRuntimeRedesignTestData.jobRows
import com.openandroidintelligence.mobile.RemoteRuntimeRedesignTestData.local
import com.openandroidintelligence.mobile.RemoteRuntimeRedesignTestData.obj
import com.openandroidintelligence.mobile.RemoteRuntimeRedesignTestData.permissions
import com.openandroidintelligence.mobile.RemoteRuntimeRedesignTestData.text
import com.openandroidintelligence.mobile.RemoteRuntimeRedesignTestData.todos
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class RemoteRuntimeRedesignQuickControlTest : RemoteRuntimeRedesignTestSupport() {
    @Test
    fun `会话快照和控制流同步任务及权限且草稿状态独立`(): Unit = runBlocking {
        openPrimary()
        val channel = connection.channel(PRIMARY)
        val controller = requireNotNull(runtime.controller.value)
        val initial = awaitQuick { it.snapshot.tasks.singleOrNull()?.content == "初始待办" }
        assertEquals(local(MAIN_SESSION), initial.conversationId)
        assertEquals("workspace-write", initial.snapshot.permission?.currentPreset)
        controller.editDraft("仍在输入的草稿")
        assertEquals(initial, runtime.quickControlState.value)

        val control = channel.awaitStream("session/control")
        channel.emitFrame(control, obj("type" to "baseline", "value" to obj("projections" to obj(
            MAIN_SESSION to obj("values" to obj("todos" to todos("实时基线"))),
        ))))
        awaitQuick { it.snapshot.tasks.singleOrNull()?.content == "实时基线" }

        channel.emitFrame(control, obj("type" to "projection", "sessionId" to MAIN_SESSION, "changes" to listOf(
            obj("key" to "todos", "val" to todos("开始检查", "in_progress")),
            obj("key" to "permissions", "val" to permissions("danger-full-access")),
        )))
        val updated = awaitQuick {
            it.snapshot.tasks.singleOrNull()?.content == "开始检查" && it.snapshot.permission?.currentPreset == "danger-full-access"
        }
        assertEquals(SessionTaskStatus.IN_PROGRESS, updated.snapshot.tasks.single().status)
        assertEquals("仍在输入的草稿", controller.state.value.draft)

        runtime.selectPermissionPreset("workspace-write").finish()
        assertEquals("workspace-write", runtime.quickControlState.value.snapshot.permission?.currentPreset)
        assertEquals(obj("agentId" to MAIN_SESSION, "line" to "/permission workspace-write", "submittedAttachments" to emptyList<Any>()),
            channel.calls.single { it.endpoint == "commands/execute" }.args)
    }

    @Test
    fun `团队切换和子会话预览独立于主会话 切线程释放旧订阅`(): Unit = runBlocking {
        openPrimary()
        val channel = connection.channel(PRIMARY)
        val controller = requireNotNull(runtime.controller.value)
        val oldControl = channel.awaitStream("session/control")
        val oldJobs = channel.awaitStream("job/list")
        val previousTeam = awaitQuick { it.snapshot.agentTeam?.enabled == false }.snapshot.agentTeam
        assertEquals(true, previousTeam?.canToggle)
        runtime.setAgentTeamsEnabled(true).finish()
        val enabled = awaitQuick { it.snapshot.agentTeam?.enabled == true }.snapshot.agentTeam
        assertEquals(CHILD_SESSION, enabled?.subagents?.single()?.sessionId)
        assertEquals(obj("agentId" to MAIN_SESSION, "enabled" to true),
            channel.calls.single { it.endpoint == "agentTeams/setEnabled" }.args)

        val closedPreview = verifySubagentPreview(channel, controller)

        controller.openThread(local(NEXT_SESSION))
        awaitQuick { it.conversationId == local(NEXT_SESSION) && it.snapshot.tasks.singleOrNull()?.content == "新会话待办" }
        channel.awaitClosed(oldControl)
        channel.awaitClosed(oldJobs)
        channel.emitFrame(oldControl, obj("type" to "projection", "sessionId" to MAIN_SESSION, "key" to "todos", "value" to todos("旧会话迟到待办")))
        channel.emitFrame(oldJobs, jobRows(job(JOB_ID, MAIN_SESSION)))
        channel.emitFrame(closedPreview, assistantRecord(3, "旧会话迟到回复"))
        val newJobs = channel.awaitStream("job/list") { it.args.child("request").text("sessionId") == NEXT_SESSION }
        channel.emitFrame(newJobs, jobRows(job("new-job", NEXT_SESSION)))
        val switched = awaitQuick { it.snapshot.jobs.singleOrNull()?.id == "new-job" }
        assertEquals(local(NEXT_SESSION), switched.conversationId)
        assertEquals("新会话待办", switched.snapshot.tasks.single().content)
        assertNull(switched.subagentPreviewId)
        assertTrue(switched.subagentPreviewLines.isEmpty())
        assertTrue(switched.snapshot.agentTeam?.subagents.orEmpty().isEmpty())

        runtime.onNetworkLost()
        awaitAgent { it.phase == AgentConnectionPhase.OFFLINE }
        assertEquals(SessionQuickControlState(), runtime.quickControlState.value)
    }

    @Test
    fun `ACP 历史确认后权限状态自动升级且旧宿主拒绝后永久隐藏`(): Unit = runBlocking {
        connection.primaryCapabilities = setOf("agent.acp.v1", "agent.acp.pi.v1")
        val historyRequested = CompletableDeferred<Unit>()
        val releaseHistory = CompletableDeferred<Unit>()
        connection.acpHistoryHook = {
            historyRequested.complete(Unit)
            releaseHistory.await()
            "read-only"
        }
        openPrimary(backend = "pi", session = ACP_SESSION)
        val channel = connection.channel(PRIMARY)
        try {
            withTimeout(TEST_TIMEOUT) { historyRequested.await() }
            awaitQuick { it.snapshot.permission?.supported == false }
            runtime.selectPermissionPreset("workspace-write").finish()
            assertTrue(channel.calls.none { it.endpoint == "dsh/selectPermission" })
        } finally {
            releaseHistory.complete(Unit)
        }
        awaitQuick { state -> state.snapshot.permission?.let { it.supported && it.currentPreset == "read-only" } == true }
        runtime.selectPermissionPreset("workspace-write").finish()
        awaitQuick { it.snapshot.permission?.currentPreset == "workspace-write" }
        connection.acpPresetHook = { throw RemoteRpcException("METHOD_NOT_ALLOWED") }
        runtime.selectPermissionPreset("danger-full-access").finish()
        awaitQuick { it.snapshot.permission?.supported == false }
        runtime.selectPermissionPreset("workspace-write").finish()
        assertEquals(2, channel.calls.count { it.endpoint == "dsh/selectPermission" })
    }

    @Test
    fun `Codex 投影更新任务及只读团队且权限切换忙碌时保留已确认值`(): Unit = runBlocking {
        openPrimary(backend = "codex", session = CODEX_SESSION)
        awaitQuick { it.snapshot.permission?.currentPreset == "workspace-write" }
        val channel = connection.channel(PRIMARY)
        verifyCodexQuickControlProjection(channel)

        runtime.selectPermissionPreset("workspace-write").finish()
        awaitQuick { it.snapshot.permission?.currentPreset == "workspace-write" }
        val presetEntered = CompletableDeferred<Unit>()
        val rejectPreset = CompletableDeferred<Unit>()
        connection.codexPresetHook = {
            presetEntered.complete(Unit)
            rejectPreset.await()
            throw RemoteRpcException("CODEX_THREAD_BUSY")
        }
        val request = runtime.selectPermissionPreset("danger-full-access")
        try {
            withTimeout(TEST_TIMEOUT) { presetEntered.await() }
            val pending = runtime.quickControlState.value
            assertEquals("workspace-write", pending.snapshot.permission?.currentPreset)
            assertEquals(true, pending.snapshot.permission?.busy)
            assertNull(pending.permissionError)
        } finally {
            rejectPreset.complete(Unit)
        }
        request.finish()
        val failed = runtime.quickControlState.value
        assertEquals("CODEX_THREAD_BUSY", failed.permissionError)
        assertEquals("CODEX_THREAD_BUSY", failed.snapshot.permission?.error)
        assertEquals(false, failed.snapshot.permission?.busy)
        assertEquals("workspace-write", failed.snapshot.permission?.currentPreset)
        assertEquals(listOf("workspace-write", "danger-full-access"),
            channel.calls.filter { it.endpoint == "thread/resume" }.map { call ->
                assertEquals(CODEX_SESSION, call.args.text("threadId"))
                call.args.text("permissionPreset")
            })
    }

    private suspend fun verifySubagentPreview(channel: FakeChannel, controller: WorkbenchController): OpenStream {
        runtime.openSubagentPreview(CHILD_SESSION)
        val follow = channel.awaitStream("session/follow") { it.args.child("request")?.child("address")?.text("kind") == "subagent" }
        val childAddress = obj("kind" to "subagent", "parentSessionId" to MAIN_SESSION, "childSessionId" to CHILD_SESSION, "mode" to "unknown")
        assertEquals(childAddress, follow.args.child("request")?.child("address"))
        assertTrue(channel.calls.any { it.endpoint == "session/page" && it.args.child("request")?.child("address") == childAddress })

        val preview = awaitQuick { !it.subagentPreviewLoading && it.subagentPreviewLines.any { line -> line.contains("子会话历史回复") } }
        assertEquals(CHILD_SESSION, preview.subagentPreviewId)
        assertEquals(CHILD_TITLE, preview.subagentPreviewTitle)
        channel.emitFrame(follow, assistantRecord(2, "子会话实时回复"))
        val appended = awaitQuick { it.subagentPreviewLines.any { line -> line.contains("子会话实时回复") } }
        assertEquals(preview.subagentPreviewLines, appended.subagentPreviewLines.dropLast(1))
        assertEquals(local(MAIN_SESSION), controller.state.value.activeThreadId)
        assertTrue((controller.state.value.timeline as? Loadable.Ready)?.value.orEmpty().none { it.text.contains("子会话") })

        runtime.closeSubagentPreview()
        channel.awaitClosed(follow)
        with(runtime.quickControlState.value) {
            assertNull(subagentPreviewId)
            assertNull(subagentPreviewTitle)
            assertTrue(subagentPreviewLines.isEmpty())
            assertFalse(subagentPreviewLoading)
        }
        return follow
    }

    private suspend fun verifyCodexQuickControlProjection(channel: FakeChannel) {
        val follow = channel.awaitStream("codex.app") { it.args.text("threadId") == CODEX_SESSION }
        channel.emitFrame(follow, codexFrame("thread/settings/updated", "approvalPolicy" to "never"))
        channel.emitFrame(follow, codexFrame("turn/plan/updated", "plan" to listOf(obj("step" to "运行检查", "status" to "inProgress"))))
        val plan = awaitQuick { it.snapshot.tasks.singleOrNull()?.content == "运行检查" }
        assertEquals("workspace-write", plan.snapshot.permission?.currentPreset)
        channel.emitFrame(follow, codexFrame("thread/settings/updated", "approvalPolicy" to "never",
            "sandboxPolicy" to obj("type" to "dangerFullAccess")))
        channel.emitFrame(follow, codexFrame("item/started", "turnId" to "turn-1", "item" to obj(
            "id" to "tool-1", "type" to "collabAgentToolCall", "tool" to "spawnAgent", "status" to "inProgress",
            "receiverThreadIds" to listOf("reviewer"), "agentsStates" to obj("reviewer" to obj("status" to "running")),
        )))
        val projected = awaitQuick {
            it.snapshot.tasks.singleOrNull()?.content == "运行检查" &&
                it.snapshot.permission?.currentPreset == "danger-full-access" && it.snapshot.agentTeam?.readOnlyOnly == true
        }.snapshot
        assertEquals(SessionTaskStatus.IN_PROGRESS, projected.tasks.single().status)
        assertEquals(false, projected.agentTeam?.canToggle)
        assertEquals("reviewer", projected.agentTeam?.members?.single()?.id)
    }

    private fun codexFrame(method: String, vararg fields: Pair<String, Any?>) =
        obj("method" to method, "params" to obj("threadId" to CODEX_SESSION, *fields))
}
