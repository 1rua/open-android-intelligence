package com.openandroidintelligence.mobile

import android.app.Application
import com.openandroidintelligence.conversation.remote.SessionTaskStatus
import com.openandroidintelligence.conversation.state.Loadable
import com.openandroidintelligence.conversation.state.WorkbenchController
import com.openandroidintelligence.gateway.remote.rpc.RemoteDeliveryOutcome
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcChannel
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcDiagnostic
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcException
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcFailureOrigin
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
import com.openandroidintelligence.mobile.RemoteRuntimeRedesignTestData.text
import com.openandroidintelligence.mobile.RemoteRuntimeRedesignTestData.todos
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.first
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
    @Test fun `创建超时后编辑原草稿重发仍先确认已展示的只读权限`() = verifyRetry("read-only", "RPC_TIMEOUT")
    @Test fun `同页创建被拒后改选只读并重发不沿用旧的读写权限`() = verifyRetry("workspace-write", "CREATE_REJECTED")

    private fun verifyRetry(initial: String, error: String) = runBlocking {
        val failed = CompletableDeferred<Unit>()
        val sent = CompletableDeferred<Unit>()
        connection.harnessPermissionProjection = { current -> obj("currentValue" to current, "options" to
            listOf("read-only", "workspace-write").map { obj("value" to it, "name" to it) }) }
        connection.chatReply = { method, _ -> when (method) {
            "session/create" -> {
                val outcome = if (error == "RPC_TIMEOUT") RemoteDeliveryOutcome.UNKNOWN else RemoteDeliveryOutcome.REJECTED
                if (failed.complete(Unit)) throw RemoteRpcException(error, outcome)
                obj("sessionId" to "retry")
            }
            "session/prompt" -> obj("accepted" to true).also { sent.complete(Unit) }
            else -> null
        } }
        openPrimary()
        awaitQuick { it.snapshot.permission?.options?.any { option -> option.value == "read-only" } == true }
        val controller = requireNotNull(runtime.controller.value)
        controller.createThread()
        runtime.selectPermissionPreset(initial).finish()
        controller.editDraft("retry")
        controller.sendDraft()
        withTimeout(TEST_TIMEOUT) { failed.await(); controller.state.first { it.draft == "retry" && !it.creatingThread } }
        if (initial != "read-only") runtime.selectPermissionPreset("read-only").finish()
        controller.editDraft("编辑后重发")
        assertEquals("read-only", runtime.quickControlState.value.snapshot.permission?.currentPreset)
        controller.sendDraft()
        withTimeout(TEST_TIMEOUT) { sent.await() }
        val calls = connection.channel(PRIMARY).calls
        assertEquals("/permission read-only", calls.single { it.endpoint == "commands/execute" }.args.text("line"))
        assertTrue(calls.indexOfFirst { it.endpoint == "commands/execute" } < calls.indexOfFirst { it.endpoint == "session/prompt" })
    }

    @Test fun `按宿主能力动态发现真实后端并排除协议扩展和保留名`(): Unit = runBlocking {
        val valid = listOf("cursor", "antigravity", "pi", "opencode", "claude", "hermes", "kimi", "New_1", "x".repeat(32))
        val invalid = listOf("codex", "HARNESS", "acp", "constructor", "toString", "valueOf", "hasOwnProperty",
            "__proto__", "prototype", "invalid.id", "-agent", "x".repeat(33), "transfer", "workspace-files", "terminal")
        connection.primaryCapabilities = setOf("agent.acp.v1") + (valid + invalid).map { "agent.acp.$it.v1" }
        connection.restore()
        val channel = connection.connect(PRIMARY)
        assertEquals(valid.toSet(), prefetchCarriers(channel).map { it.backend }.toSet())
        // 有工作区清单时，必须同时匹配可用标志和后端自己的能力。
        val listed = object : RemoteRpcChannel by channel {
            override val workspaceTypes = listOf(
                obj("id" to "kimi", "available" to true, "capability" to "agent.acp.kimi.v1"),
                obj("id" to "pi", "available" to false, "capability" to "agent.acp.pi.v1"),
                obj("id" to "cursor", "available" to true, "capability" to "agent.acp.pi.v1"),
            )
        }
        assertEquals(listOf("kimi"), prefetchCarriers(listed).map { it.backend })
        val noTransport = object : RemoteRpcChannel by channel {
            override val capabilities = setOf("agent.acp.kimi.v1")
        }
        assertTrue(prefetchCarriers(noTransport).isEmpty())
    }

    private suspend fun FakeChannel.emitHarnessControl(frame: com.openandroidintelligence.gateway.schema.JsonValue) {
        awaitControls().forEach { emitFrame(it, frame) }
    }

    @Test fun `会话快照和控制流同步任务及权限且草稿状态独立`(): Unit = runBlocking {
        openPrimary()
        val channel = connection.channel(PRIMARY)
        val controller = requireNotNull(runtime.controller.value)
        val initial = awaitQuick { it.snapshot.tasks.singleOrNull()?.content == "初始待办" }
        assertEquals(local(MAIN_SESSION), initial.conversationId)
        assertEquals("workspace-write", initial.snapshot.permission?.currentPreset)
        assertEquals(listOf("workspace-write", "danger-full-access"), initial.snapshot.permission?.options?.map { it.value })
        controller.editDraft("仍在输入的草稿")
        assertEquals(initial, runtime.quickControlState.value)

        channel.emitHarnessControl(obj("type" to "baseline", "value" to obj("projections" to obj(
            MAIN_SESSION to obj("values" to obj("todos" to todos("实时基线"))),
        ))))
        awaitQuick { it.snapshot.tasks.singleOrNull()?.content == "实时基线" }

        channel.emitHarnessControl(obj("type" to "projection", "sessionId" to MAIN_SESSION, "changes" to listOf(
            obj("key" to "todos", "val" to todos("开始检查", "in_progress")),
            obj("key" to "permissions", "val" to obj("currentValue" to "danger-full-access")),
        )))
        val updated = awaitQuick {
            it.snapshot.tasks.singleOrNull()?.content == "开始检查" && it.snapshot.permission?.currentPreset == "danger-full-access"
        }
        assertEquals(SessionTaskStatus.IN_PROGRESS, updated.snapshot.tasks.single().status)
        assertEquals(initial.snapshot.permission?.options, updated.snapshot.permission?.options)
        assertEquals("仍在输入的草稿", controller.state.value.draft)

        runtime.selectPermissionPreset("workspace-write").finish()
        assertEquals("workspace-write", runtime.quickControlState.value.snapshot.permission?.currentPreset)
        assertEquals(obj("agentId" to MAIN_SESSION, "line" to "/permission workspace-write", "submittedAttachments" to emptyList<Any>()),
            channel.calls.single { it.endpoint == "commands/execute" }.args)
    }

    @Test fun `先收到纯目录时初始读取补上当前值而不覆盖新选项`() = verifyInitialValue(false)
    @Test fun `先收到明确清空的当前值时初始读取不能回滚`() = verifyInitialValue(true)

    private fun verifyInitialValue(cleared: Boolean) = runBlocking {
        val loading = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val actions = listOf(obj("value" to "review"))
        connection.harnessPermissionProjection = { obj("currentValue" to "review") }
        connection.harnessPermissionCatalog = {
            loading.complete(Unit)
            release.await()
            obj("options" to listOf(obj("value" to "old")))
        }
        connection.harnessControlBaseline = {
            loading.await()
            val value = if (cleared) obj("options" to actions, "currentValue" to null) else obj("options" to actions)
            obj("type" to "projection", "sessionId" to MAIN_SESSION, "key" to "permissions", "value" to value)
        }
        openPrimary()
        try { awaitQuick { it.snapshot.permission?.options?.singleOrNull()?.value == "review" } }
        finally { release.complete(Unit) }
        val loaded = awaitQuick { it.snapshot.tasks.singleOrNull()?.content == "初始待办" }.snapshot.permission
        assertEquals("review", loaded?.options?.singleOrNull()?.value)
        assertEquals(if (cleared) null else "review", loaded?.currentPreset)
    }

    @Test fun `当前权限已确认时后到的纯目录保留当前值`() = runBlocking {
        openPrimary()
        awaitQuick { it.snapshot.permission?.currentPreset == "workspace-write" }
        val channel = connection.channel(PRIMARY)
        val directory = obj("options" to listOf(obj("value" to "workspace-write"), obj("value" to "review")))
        channel.emitHarnessControl(obj("type" to "projection", "sessionId" to MAIN_SESSION, "changes" to listOf(
            obj("key" to "permissions", "val" to directory),
        )))
        val state = awaitQuick { it.snapshot.permission?.options?.any { item -> item.value == "review" } == true }
        assertEquals("workspace-write", state.snapshot.permission?.currentPreset)
    }

    @Test fun `权限切换中收到新目录再收到仅模式推送时无目录的成功回执保留新选项`() =
        verifyPendingOptions(listOf("read-only", "danger-full-access", "workspace-write"))
    @Test fun `权限切换中清空目录后仅推送模式不会恢复旧选项`() = verifyPendingOptions(emptyList())
    private fun verifyPendingOptions(options: List<String>) = runBlocking {
        openPrimary()
        val channel = connection.channel(PRIMARY)
        awaitQuick { it.snapshot.permission?.options?.size == 2 }
        val waiting = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        connection.chatReply = { method, _ ->
            when (method) {
                "commands/execute" -> {
                    waiting.complete(Unit)
                    release.await()
                    obj("result" to obj("kind" to "success", "currentValue" to "danger-full-access"))
                }
                "session/projections" -> obj("values" to obj())
                else -> null
            }
        }
        val request = runtime.selectPermissionPreset("danger-full-access")
        try {
            withTimeout(TEST_TIMEOUT) { waiting.await() }
            val directory = obj("currentValue" to "workspace-write", "options" to options.map { obj("value" to it) })
            channel.emitHarnessControl(obj("type" to "projection", "sessionId" to MAIN_SESSION,
                "key" to "permissions", "value" to directory))
            channel.emitHarnessControl(obj("type" to "projection", "sessionId" to MAIN_SESSION, "changes" to listOf(
                obj("key" to "permissions", "val" to obj("currentValue" to "read-only")),
                obj("key" to "todos", "val" to todos("received")),
            )))
            val pending = awaitQuick { it.snapshot.tasks.singleOrNull()?.content == "received" }
            assertEquals("workspace-write", pending.snapshot.permission?.takeIf { it.busy }?.currentPreset)
            release.complete(Unit)
            request.finish()
            val result = runtime.quickControlState.value.snapshot.permission
            assertEquals("danger-full-access", result?.currentPreset)
            assertTrue(result?.optionsReported == true)
            assertEquals(options, result?.options?.map { it.value })
        } finally {
            release.complete(Unit)
        }
    }

    @Test fun `首次进入会话时稍后返回的权限目录也能显示全部选项`(): Unit = runBlocking {
        val catalogRequested = CompletableDeferred<Unit>()
        val releaseCatalog = CompletableDeferred<Unit>()
        // 问答和权限面板均订阅控制流。每条流都要收到目录返回前的同一条模式更新。
        connection.harnessControlBaseline = {
            catalogRequested.await()
            obj("type" to "projection", "sessionId" to MAIN_SESSION,
                "key" to "permissions", "value" to obj("currentValue" to "workspace-write"))
        }
        connection.harnessPermissionProjection = { obj("currentValue" to "read-only") }
        connection.harnessPermissionCatalog = {
            catalogRequested.complete(Unit)
            releaseCatalog.await()
            obj("options" to listOf(
                obj("value" to "read-only", "name" to "Read only"),
                obj("value" to "workspace-write", "name" to "Workspace"),
                obj("value" to "danger-full-access", "name" to "Full access"),
            ))
        }
        openPrimary()
        val channel = connection.channel(PRIMARY)
        try {
            withTimeout(TEST_TIMEOUT) { catalogRequested.await() }
            val current = awaitQuick { it.snapshot.permission?.currentPreset == "workspace-write" }
            assertTrue(current.snapshot.permission?.options.orEmpty().isEmpty())
        } finally {
            releaseCatalog.complete(Unit)
        }
        // 初始快照的待办已出现，说明读取权限目录的同一个请求已完成。
        val loaded = awaitQuick { it.snapshot.tasks.singleOrNull()?.content == "初始待办" }
        assertEquals(listOf("read-only", "workspace-write", "danger-full-access"),
            loaded.snapshot.permission?.options?.map { it.value })
        assertEquals("workspace-write", loaded.snapshot.permission?.currentPreset)
        assertTrue(channel.calls.none { it.endpoint == "commands/execute" })
    }

    @Test fun `初始已知当前权限但首次读目录暂不可用时主动补查`(): Unit = runBlocking {
        var attempts = 0
        connection.harnessPermissionProjection = { obj("currentValue" to it) }
        connection.harnessPermissionCatalog = {
            if (++attempts == 1) throw RemoteRpcException("METHOD_NOT_ALLOWED")
            RemoteRuntimeRedesignTestData.permissions("workspace-write")
        }
        openPrimary()
        val loaded = awaitQuick { it.snapshot.permission?.options?.size == 2 }
        assertEquals("workspace-write", loaded.snapshot.permission?.currentPreset)
        assertEquals(2, attempts)
        assertTrue(connection.channel(PRIMARY).calls.none { it.endpoint == "commands/execute" })
    }

    @Test fun `切换失败保留等待期间补齐的目录与已确认模式`(): Unit = runBlocking {
        val selecting = CompletableDeferred<Unit>()
        val reject = CompletableDeferred<Unit>()
        connection.harnessPermissionProjection = { current -> obj("currentValue" to current, "options" to
            listOf(obj("value" to "danger-full-access"))) }
        connection.harnessPresetHook = {
            selecting.complete(Unit)
            reject.await()
            throw RemoteRpcException("COMMAND_FAILED")
        }
        openPrimary()
        val channel = connection.channel(PRIMARY)
        try {
            awaitQuick { it.snapshot.permission?.options?.singleOrNull()?.value == "danger-full-access" }
            val request = runtime.selectPermissionPreset("danger-full-access")
            withTimeout(TEST_TIMEOUT) { selecting.await() }
            channel.emitHarnessControl(obj("type" to "projection", "sessionId" to MAIN_SESSION, "changes" to listOf(
                obj("key" to "permissions", "val" to RemoteRuntimeRedesignTestData.permissions("workspace-write")),
                obj("key" to "todos", "val" to todos("权限目录已收到")),
            )))
            awaitQuick { it.snapshot.tasks.singleOrNull()?.content == "权限目录已收到" }
            reject.complete(Unit)
            request.finish()
            val permission = runtime.quickControlState.value.snapshot.permission
            assertEquals(2, permission?.options?.size)
            assertEquals("workspace-write", permission?.currentPreset)
            assertEquals(false, permission?.busy)
            assertEquals("COMMAND_FAILED", permission?.error)
            // 回读推送可能在失败回调之后才被界面接收，错误保留到用户重试。
            channel.emitHarnessControl(obj("type" to "projection", "sessionId" to MAIN_SESSION,
                "key" to "permissions", "value" to obj("currentValue" to "read-only")))
            val latest = awaitQuick { it.snapshot.permission?.currentPreset == "read-only" }
            assertEquals("COMMAND_FAILED", latest.snapshot.permission?.error)
            connection.harnessPresetHook = {}
            runtime.selectPermissionPreset("workspace-write").finish()
            assertNull(runtime.quickControlState.value.snapshot.permission?.error)
        } finally {
            reject.complete(Unit)
        }
    }

    @Test fun `迁移提示未报告权限时由后续控制流补齐目录且实时模式继续更新`(): Unit = runBlocking {
        val baselineReady = CompletableDeferred<Unit>()
        val catalogStarted = CompletableDeferred<Unit>()
        val releaseCatalog = CompletableDeferred<Unit>()
        connection.harnessProjectionReply = {
            obj("kind" to "migration-required", "values" to obj("todos" to todos("初始待办")))
        }
        connection.harnessControlBaseline = {
            baselineReady.await()
            obj("type" to "baseline", "value" to obj("projections" to obj(
                MAIN_SESSION to obj("values" to obj("permissions" to obj("currentValue" to "workspace-write"))),
            )))
        }
        connection.harnessPermissionCatalog = {
            catalogStarted.complete(Unit)
            releaseCatalog.await()
            obj("options" to listOf(
                obj("value" to "workspace-write", "name" to "Workspace"),
                obj("value" to "danger-full-access", "name" to "Full access"),
            ))
        }
        openPrimary()
        val channel = connection.channel(PRIMARY)
        val initial = awaitQuick { it.snapshot.tasks.singleOrNull()?.content == "初始待办" }
        assertNull(initial.snapshot.permission)
        assertFalse(catalogStarted.isCompleted)
        try {
            baselineReady.complete(Unit)
            awaitQuick { it.snapshot.permission?.currentPreset == "workspace-write" }
            withTimeout(TEST_TIMEOUT) { catalogStarted.await() }

            // 等待目录时控制流仍须处理新的权限值和待办。
            channel.emitHarnessControl(obj("type" to "projection", "sessionId" to MAIN_SESSION, "changes" to listOf(
                obj("key" to "permissions", "val" to obj("currentValue" to "danger-full-access")),
                obj("key" to "todos", "val" to todos("后续待办")),
            )))
            awaitQuick { it.snapshot.permission?.currentPreset == "danger-full-access" &&
                it.snapshot.tasks.singleOrNull()?.content == "后续待办" }
        } finally {
            baselineReady.complete(Unit)
            releaseCatalog.complete(Unit)
        }
        val loaded = awaitQuick { it.snapshot.permission?.options?.size == 2 }
        assertEquals("danger-full-access", loaded.snapshot.permission?.currentPreset)
        assertEquals(listOf("workspace-write", "danger-full-access"), loaded.snapshot.permission?.options?.map { it.value })
        assertEquals(1, channel.calls.count { it.endpoint == "permissionPresets/catalog" })
        assertTrue(channel.calls.none { it.endpoint == "commands/execute" })
    }

    @Test fun `团队切换和子会话预览独立于主会话 切线程释放旧订阅`(): Unit = runBlocking {
        openPrimary()
        val channel = connection.channel(PRIMARY)
        val controller = requireNotNull(runtime.controller.value)
        val controls = channel.awaitControls()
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
        val oldControl = (controls - channel.awaitControls(controls).toSet()).first()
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

    @Test fun `ACP 历史补充原生选项且宿主拒绝后可重试`(): Unit = runBlocking {
        connection.primaryCapabilities = setOf("agent.acp.v1", "agent.acp.pi.v1")
        val historyRequested = CompletableDeferred<Unit>()
        val releaseHistory = CompletableDeferred<Unit>()
        connection.acpHistoryHook = {
            historyRequested.complete(Unit)
            releaseHistory.await()
            obj("currentModeId" to "review", "availableModes" to listOf(
                obj("id" to "review", "name" to "Review"),
                obj("id" to "edit", "name" to "Edit"),
            ))
        }
        openPrimary(backend = "pi", session = ACP_SESSION)
        val channel = connection.channel(PRIMARY)
        try {
            withTimeout(TEST_TIMEOUT) { historyRequested.await() }
            awaitQuick { it.snapshot.permission?.supported == false }
        } finally {
            releaseHistory.complete(Unit)
        }
        awaitQuick { state -> state.snapshot.permission?.let { it.supported && it.currentPreset == "review" } == true }
        assertTrue(channel.calls.any { it.endpoint == "initialize" })
        runtime.selectPermissionPreset("workspace-write").finish()
        assertTrue(channel.calls.none { it.endpoint == "dsh/selectPermission" || it.endpoint == "session/set_mode" })
        connection.acpPresetHook = {
            throw RemoteRpcException("METHOD_NOT_ALLOWED", origin = RemoteRpcFailureOrigin.REMOTE,
                diagnostic = RemoteRpcDiagnostic("METHOD_NOT_ALLOWED", obj("message" to "Stop the ACP reply before changing its mode.")))
        }
        runtime.selectPermissionPreset("edit").finish()
        val denied = requireNotNull(runtime.quickControlState.value.snapshot.permission)
        assertEquals("review", denied.currentPreset)
        assertTrue(requireNotNull(denied.error).contains("METHOD_NOT_ALLOWED"))
        assertTrue(requireNotNull(denied.error).contains("Stop the ACP reply before changing its mode."))
        connection.acpPresetHook = {}
        runtime.selectPermissionPreset("edit").finish()
        val retried = runtime.quickControlState.value
        assertEquals("edit", retried.snapshot.permission?.currentPreset)
        assertNull(retried.snapshot.permission?.error)
        assertEquals(2, channel.calls.count { it.endpoint == "session/set_mode" })
    }

    @Test fun `Codex 投影照常更新但没有权限目录时禁止写入`(): Unit = runBlocking {
        openPrimary(backend = "codex", session = CODEX_SESSION)
        val initial = awaitQuick { it.snapshot.permission?.supported == false }
        assertNull(initial.snapshot.permission?.currentPreset)
        val channel = connection.channel(PRIMARY)
        verifyCodexQuickControlProjection(channel)
        runtime.selectPermissionPreset("danger-full-access").finish()
        assertTrue(channel.calls.none { it.endpoint == "thread/resume" && it.args.text("permissionPreset") != null })
        assertTrue(runtime.quickControlState.value.snapshot.permission?.options.orEmpty().isEmpty())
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
        assertNull(plan.snapshot.permission?.currentPreset)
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
