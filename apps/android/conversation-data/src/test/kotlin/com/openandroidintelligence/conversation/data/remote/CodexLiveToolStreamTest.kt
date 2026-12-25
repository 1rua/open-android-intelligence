package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.conversation.model.ClientMessageId
import com.openandroidintelligence.conversation.model.GenerationState
import com.openandroidintelligence.conversation.model.MessagePart
import com.openandroidintelligence.conversation.model.NativeExecutionStatus
import com.openandroidintelligence.conversation.model.NativeExecutionStep
import com.openandroidintelligence.conversation.ports.OutgoingMessage
import com.openandroidintelligence.conversation.ports.VerifiedConversationEvent
import com.openandroidintelligence.conversation.remote.AgentEndpoint
import com.openandroidintelligence.conversation.remote.BackendId
import com.openandroidintelligence.conversation.remote.EndpointKey
import com.openandroidintelligence.conversation.remote.RemoteLocalIds
import com.openandroidintelligence.conversation.remote.RemoteServiceOrigin
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcChannel
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcConnectionScope
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcEvent
import com.openandroidintelligence.gateway.schema.JsonValue
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class CodexLiveToolStreamTest {
    @Test fun `线程设置实时写回权限快照且其他线程或缺字段不能覆盖`() = runTest {
        val channel = Wire()
        val carrier = CodexSessionCarrier(channel)
        backgroundScope.launch { carrier.follow(THREAD).collect {} }
        runCurrent()
        deliver(channel, "thread/settings/updated", "permissionPreset" to "read-only")
        assertEquals("read-only", carrier.readQuickControlSnapshot(THREAD).permission?.currentPreset)
        deliver(channel, "thread/settings/updated", "threadSettings" to obj(
            "approvalPolicy" to "on-request", "sandboxPolicy" to obj("type" to "dangerFullAccess"),
        ))
        deliver(channel, "thread/settings/updated", "threadId" to "another", "permissionPreset" to "workspace-write")
        deliver(channel, "thread/settings/updated", "approvalPolicy" to "never")
        assertEquals("custom", carrier.readQuickControlSnapshot(THREAD).permission?.currentPreset)
    }

    @Test fun `存储短暂失败后仍按顺序发布并合并等待期间的连续分片`() = runTest {
        val channel = Wire()
        val local = RemoteLocalIds.encode(THREAD)
        val endpoint = AgentEndpoint(
            EndpointKey(RemoteServiceOrigin.fromCanonicalOrigin(channel.scope.origin), "account", "host", BackendId("codex"), "workspace"),
            "工作区",
        )
        val saved = mutableListOf<String>()
        val delivered = mutableListOf<String>()
        val release = CompletableDeferred<Unit>()
        var attempts = 0
        fun reply(event: VerifiedConversationEvent): String? {
            val message = (event as? VerifiedConversationEvent.TimelineUpsert)?.message ?: return null
            return (message.parts.singleOrNull() as? MessagePart.Text)?.value?.takeIf { message.id == "live" }
        }
        val repository = RemoteConversationRepository(CodexSessionCarrier(channel), RemoteWorkspace(endpoint, "/workspace"),
            backgroundScope, { local }, commitEvent = { event, checkpoint ->
                reply(event)?.let { text ->
                    assertTrue(checkpoint)
                    if (++attempts == 1) throw IOException("模拟首次写入失败")
                    release.await()
                    saved.add(text)
                }
            }, onEvent = { _, event ->
                reply(event)?.let {
                    assertTrue("交付前必须已持久化到该位置", saved.last().startsWith(it))
                    delivered.add(it)
                }
            })
        try {
            repository.submitMessage(local, OutgoingMessage(ClientMessageId("request"), "查询"))
            runCurrent()
            deliver(channel, "turn/started", "turn" to obj("id" to TURN))
            val chunks = "甲乙丙丁戊己庚辛"
            for (char in chunks) deliver(channel, "item/agentMessage/delta", "itemId" to "live", "delta" to char.toString())
            assertTrue(delivered.isEmpty())
            release.complete(Unit)
            advanceTimeBy(5_000)
            runCurrent()
            assertEquals(chunks.indices.map { chunks.take(it + 1) }, delivered)
            assertEquals(chunks, saved.last())
            assertTrue("同一回复积压的分片应合并保存", saved.size < delivered.size)
            deliver(channel, "item/completed", "item" to obj("id" to "live", "type" to "agentMessage", "text" to "最终正文"))
            assertEquals("最终正文", saved.last())
            assertEquals("最终正文", delivered.last())
        } finally {
            release.complete(Unit)
            repository.close()
        }
    }

    @Test fun `连续四次本地提交失败后可重新开流且不重发问题`() = runTest {
        val channel = Wire()
        val local = RemoteLocalIds.encode(THREAD)
        val endpoint = AgentEndpoint(
            EndpointKey(RemoteServiceOrigin.fromCanonicalOrigin(channel.scope.origin), "account", "host", BackendId("codex"), "workspace"),
            "工作区",
        )
        var failures = 0
        val delivered = mutableListOf<String>()
        val repository = RemoteConversationRepository(CodexSessionCarrier(channel), RemoteWorkspace(endpoint, "/workspace"),
            backgroundScope, { local }, commitEvent = { event, _ ->
                if (event is VerifiedConversationEvent.TimelineUpsert && event.message.id == "blocked") {
                    failures++
                    throw IOException("模拟磁盘写入失败")
                }
            }, onEvent = { _, event -> if (event is VerifiedConversationEvent.TimelineUpsert) delivered += event.message.id })
        try {
            repository.submitMessage(local, OutgoingMessage(ClientMessageId("q"), "测试"))
            runCurrent()
            val first = channel.streamId
            deliver(channel, "item/agentMessage/delta", "itemId" to "blocked", "delta" to "未保存")
            advanceTimeBy(5_000)
            runCurrent()
            assertEquals(4, failures)
            assertTrue("写入失败不能广播", "blocked" !in delivered)
            repository.ensureFollow(local)
            assertTrue("应建立新订阅", first != channel.streamId)
            deliver(channel, "item/agentMessage/delta", "itemId" to "next", "delta" to "恢复")
            assertTrue("恢复后能继续接收", "next" in delivered)
            assertEquals(1, channel.promptCount)
        } finally { repository.close() }
    }

    @Test fun `原生工具完成帧通过事件去重后在回合结束前更新原步骤`() = runTest {
        val channel = Wire()
        val local = RemoteLocalIds.encode(THREAD)
        val endpoint = AgentEndpoint(
            EndpointKey(RemoteServiceOrigin.fromCanonicalOrigin(channel.scope.origin), "account", "host", BackendId("codex"), "workspace"),
            "工作区",
        )
        val deliveredEventIds = mutableSetOf<String>()
        val steps = linkedMapOf<String, NativeExecutionStep>()
        val repository = RemoteConversationRepository(CodexSessionCarrier(channel), RemoteWorkspace(endpoint, "/workspace"),
            backgroundScope, { local }, onEvent = { _, event ->
                // 工作台按事件 ID 去重，再按工具步骤 ID 更新原记录。
                if (event is VerifiedConversationEvent.ExecutionStepsUpdated && deliveredEventIds.add(event.eventId)) {
                    event.steps.forEach { steps[it.stepId] = it }
                }
            })
        try {
            repository.submitMessage(local, OutgoingMessage(ClientMessageId("request"), "查询"))
            runCurrent()
            deliver(channel, "item/started", "item" to command("first", "inProgress"))
            deliver(channel, "item/started", "item" to command("second", "inProgress"))
            deliver(channel, "item/commandExecution/outputDelta", "itemId" to "first", "delta" to "一行")
            assertEquals("一行", steps.getValue("first").output)

            deliver(channel, "item/completed", "item" to command("first", "completed", "一行\n二行"))
            assertEquals(GenerationState.RUNNING, repository.generationState.value)
            assertEquals(listOf("first", "second"), steps.keys.toList())
            assertEquals(NativeExecutionStatus.COMPLETED, steps.getValue("first").status)
            assertEquals("一行\n二行", steps.getValue("first").output)
            assertEquals(NativeExecutionStatus.RUNNING, steps.getValue("second").status)

            deliver(channel, "item/commandExecution/outputDelta", "itemId" to "first", "delta" to "迟到")
            assertEquals("一行\n二行", steps.getValue("first").output)
        } finally {
            repository.close()
        }
    }

    @Test fun `回合终帧只补有完成证据的工具结果`() {
        val projection = projection()
        projection.accept(frame("item/started", "item" to command("first", "inProgress")))
        projection.accept(frame("item/started", "item" to command("missing", "inProgress")))
        val events = projection.accept(frame("turn/completed", "turn" to obj("id" to TURN, "status" to "completed", "items" to listOf(
            command("first", "completed", "终帧输出"), command("missing", "inProgress"),
        ))))
        val updated = events.execution().single()
        assertEquals("first", updated.stepId)
        assertEquals(NativeExecutionStatus.COMPLETED, updated.status)
        assertEquals("终帧输出", updated.output)
        assertEquals(GenerationState.COMPLETED, projection.generationState)

        val empty = projection()
        empty.accept(frame("item/started", "item" to command("missing", "inProgress")))
        assertTrue(empty.accept(frame("turn/completed", "turn" to obj(
            "id" to TURN, "status" to "completed", "items" to emptyList<JsonValue>(),
        ))).execution().isEmpty())
    }

    @Test fun `动态工具失败和文件变更完成读取原生结果字段`() {
        val projection = projection()
        val failed = projection.accept(frame("item/completed", "item" to obj(
            "id" to "dynamic", "type" to "dynamicToolCall", "tool" to "read_file", "success" to false,
            "contentItems" to listOf(obj("type" to "inputText", "text" to "读取失败")),
        ))).execution().single()
        assertEquals(NativeExecutionStatus.FAILED, failed.status)
        assertEquals("读取失败", failed.output)
        val changes = projection.accept(frame("item/completed", "item" to obj(
            "id" to "patch", "type" to "fileChange", "status" to "completed",
            "changes" to listOf(obj("path" to "sample.kt", "kind" to obj("type" to "update"))),
        ))).execution().single()
        assertEquals(NativeExecutionStatus.COMPLETED, changes.status)
        assertTrue(changes.output.orEmpty().contains("sample.kt"))
    }

    @Test fun `增量提供的条目与调用别名使后续完成和结果更新同一工具`() {
        val projection = projection()
        val started = projection.accept(frame("item/started", "item" to command("item", "inProgress"))).execution().single()
        val delta = projection.accept(frame("item/commandExecution/outputDelta", "itemId" to "item", "callId" to "call", "delta" to "输出")).execution().single()
        assertEquals(started.stepId, delta.stepId)
        assertEquals("输出", delta.output)
        val done = projection.accept(frame("item/completed", "item" to obj(
            "id" to "result-item", "type" to "functionCallOutput", "call_id" to "call", "output" to "完整输出",
        ))).execution().single()
        assertEquals(started.stepId, done.stepId)
        assertEquals(NativeExecutionStatus.COMPLETED, done.status)
        assertEquals("完整输出", done.output)
    }

    @Test fun `先到的独立结果不受调用开始前的迟到增量污染`() {
        for (deltaId in listOf("callId" to "call", "itemId" to "tool-item")) {
            val projection = projection()
            assertTrue(projection.accept(frame("item/completed", "item" to obj(
                "type" to "functionCallOutput", "id" to "result-item", "call_id" to "call", "output" to "结果先到",
            ))).execution().isEmpty())
            assertTrue(projection.accept(frame("item/commandExecution/outputDelta", deltaId, "delta" to "迟到片段")).execution().isEmpty())
            val step = projection.accept(frame("item/started", "item" to obj(
                "type" to "functionCall", "id" to "tool-item", "callId" to "call", "name" to "exec_command",
            ))).execution().single()
            assertEquals("call", step.stepId)
            assertEquals(NativeExecutionStatus.COMPLETED, step.status)
            assertEquals("结果先到", step.output)
        }
    }

    @Test fun `终帧中成对的独立调用与嵌套结果可以恢复原工具步骤`() {
        val projection = projection()
        val events = projection.accept(frame("turn/completed", "turn" to obj("id" to TURN, "status" to "completed", "items" to listOf(
            obj("id" to "result-item", "type" to "functionCallOutput", "message" to obj("content" to listOf(obj(
                "type" to "tool-result", "toolCallId" to "call", "content" to listOf(obj("type" to "text", "text" to "终帧结果")),
            )))),
            obj("id" to "tool-item", "type" to "functionCall", "callId" to "call", "name" to "read_file", "status" to "inProgress"),
            obj("id" to "unpaired", "type" to "functionCall", "callId" to "unpaired", "name" to "read_file"),
        ))))
        val recovered = events.execution().single()
        assertEquals("call", recovered.stepId)
        assertEquals(NativeExecutionStatus.COMPLETED, recovered.status)
        assertEquals("终帧结果", recovered.output)
    }

    @Test fun `独立完成项保留原生消息中的调用引用`() {
        val projection = projection()
        projection.accept(frame("item/started", "item" to obj(
            "id" to "tool-item", "type" to "functionCall", "callId" to "call", "name" to "read_file",
        )))
        val completed = projection.accept(frame("item/completed", "item" to obj(
            "id" to "result-item", "type" to "functionCallOutput", "message" to obj("callId" to "call", "output" to "工具输出"),
        ))).execution().single()
        assertEquals("call", completed.stepId)
        assertEquals(NativeExecutionStatus.COMPLETED, completed.status)
        assertEquals("工具输出", completed.output)
    }

    @Test fun `文件补丁预览可实时替换且最终采用完成项的文件列表`() {
        val projection = projection()
        projection.accept(frame("item/started", "item" to obj("id" to "patch", "type" to "fileChange", "status" to "inProgress")))
        val first = listOf(obj("path" to "first.kt", "kind" to obj("type" to "update")))
        val preview = projection.accept(frame("item/fileChange/patchUpdated", "itemId" to "patch", "changes" to first)).execution().single()
        assertEquals(NativeExecutionStatus.RUNNING, preview.status)
        assertTrue(preview.arguments.contains("first.kt"))
        assertEquals(null, preview.output)
        val second = listOf(obj("path" to "second.kt", "kind" to obj("type" to "add")))
        val replaced = projection.accept(frame("item/fileChange/patchUpdated", "itemId" to "patch", "changes" to second)).execution().single()
        assertTrue(replaced.arguments.contains("second.kt"))
        assertTrue(!replaced.arguments.contains("first.kt"))
        val completed = projection.accept(frame("item/completed", "item" to obj(
            "id" to "patch", "type" to "fileChange", "status" to "completed", "changes" to first + second,
        ))).execution().single()
        assertEquals("patch", completed.stepId)
        assertEquals(NativeExecutionStatus.COMPLETED, completed.status)
        assertEquals("update first.kt\nadd second.kt", completed.output)
    }

    @Test fun `文件工具的真实输出先到时完成摘要不覆盖输出`() {
        for (started in listOf(false, true)) {
            val projection = projection()
            if (started) projection.accept(frame("item/started", "item" to obj("id" to "patch", "type" to "fileChange", "status" to "inProgress")))
            projection.accept(frame("item/fileChange/outputDelta", "itemId" to "patch", "delta" to "实际输出"))
            val changes = listOf(obj("path" to "sample.kt", "kind" to obj("type" to "update")))
            projection.accept(frame("item/fileChange/patchUpdated", "itemId" to "patch", "changes" to changes))
            val completed = projection.accept(frame("item/completed", "item" to obj(
                "id" to "patch", "type" to "fileChange", "status" to "completed", "changes" to changes,
            ))).execution().single()
            assertEquals(NativeExecutionStatus.COMPLETED, completed.status)
            assertEquals("实际输出", completed.output)
            assertTrue(completed.arguments.contains("sample.kt"))
        }
    }

    @Test fun `文件工具完成帧绑定别名后保留此前缓冲的真实输出`() {
        val projection = projection()
        projection.accept(frame("item/fileChange/outputDelta", "callId" to "call", "delta" to "实际输出"))
        projection.accept(frame("item/started", "item" to obj("id" to "patch", "type" to "fileChange", "status" to "inProgress")))
        val changes = listOf(obj("path" to "sample.kt", "kind" to obj("type" to "update")))
        val preview = projection.accept(frame("item/fileChange/patchUpdated", "itemId" to "patch", "changes" to changes)).execution().single()
        assertTrue(preview.arguments.contains("sample.kt"))
        val completed = projection.accept(frame("item/completed", "item" to obj(
            "id" to "patch", "callId" to "call", "type" to "fileChange", "status" to "completed", "changes" to changes,
        ))).execution().single()
        assertEquals("patch", completed.stepId)
        assertEquals(NativeExecutionStatus.COMPLETED, completed.status)
        assertEquals("实际输出", completed.output)
    }

    @Test fun `空补丁快照清除预览且完成项不重复显示旧文件`() {
        val projection = projection()
        projection.accept(frame("item/started", "item" to obj("id" to "patch", "type" to "fileChange", "status" to "inProgress")))
        val changes = listOf(obj("path" to "sample.kt", "kind" to "update"))
        projection.accept(frame("item/fileChange/patchUpdated", "itemId" to "patch", "changes" to changes))
        val cleared = projection.accept(frame("item/fileChange/patchUpdated", "itemId" to "patch", "changes" to emptyList<JsonValue>())).execution().single()
        assertEquals("[]", cleared.arguments)
        val completed = projection.accept(frame("item/completed", "item" to obj(
            "id" to "patch", "type" to "fileChange", "status" to "completed", "changes" to emptyList<JsonValue>(),
        ))).execution().single()
        assertEquals("[]", completed.arguments)
        assertEquals(null, completed.output)
    }

    @Test fun `终帧仍在运行的文件工具按实际变更列表撤下旧预览`() {
        val projection = projection()
        projection.accept(frame("item/started", "item" to obj("id" to "patch", "type" to "fileChange", "status" to "inProgress")))
        val changes = listOf(obj("path" to "sample.kt", "kind" to "update"))
        projection.accept(frame("item/fileChange/patchUpdated", "itemId" to "patch", "changes" to changes))
        val updated = projection.accept(frame("turn/completed", "turn" to obj("id" to TURN, "status" to "completed", "items" to listOf(obj(
            "id" to "patch", "type" to "fileChange", "status" to "inProgress", "changes" to emptyList<JsonValue>(),
        ))))).execution().single()
        assertEquals("patch", updated.stepId)
        assertEquals("[]", updated.arguments)
        assertEquals(NativeExecutionStatus.RUNNING, updated.status)
        assertEquals(null, updated.output)
    }

    @Test fun `终帧独立结果内的条目标识能回写既有步骤`() {
        val projection = projection()
        projection.accept(frame("item/started", "item" to command("first", "inProgress")))
        val updated = projection.accept(frame("turn/completed", "turn" to obj("id" to TURN, "status" to "completed", "items" to listOf(
            obj("id" to "result-item", "itemId" to "first", "type" to "functionCallOutput", "output" to "终帧输出"),
        )))).execution().single()
        assertEquals("first", updated.stepId)
        assertEquals(NativeExecutionStatus.COMPLETED, updated.status)
        assertEquals("终帧输出", updated.output)
    }

    @Test fun `终帧结果的条目引用与内容块调用标识更新同一步骤`() {
        val projection = projection()
        projection.accept(frame("item/started", "item" to command("tool-item", "inProgress")))
        val updated = projection.accept(frame("turn/completed", "turn" to obj("id" to TURN, "status" to "completed", "items" to listOf(
            obj("id" to "result-item", "itemId" to "tool-item", "type" to "functionCallOutput", "message" to obj("content" to listOf(
                obj("type" to "tool-result", "toolCallId" to "call", "content" to listOf(obj("type" to "text", "text" to "真实结果"))),
            ))),
        )))).execution().single()
        assertEquals("tool-item", updated.stepId)
        assertEquals(NativeExecutionStatus.COMPLETED, updated.status)
        assertEquals("真实结果", updated.output)
    }

    private fun projection() = RemoteTimelineProjection(RemoteLocalIds.encode(THREAD), backend = "codex").also {
        it.accept(frame("turn/started", "turn" to obj("id" to TURN)))
    }

    private fun List<VerifiedConversationEvent>.execution() =
        filterIsInstance<VerifiedConversationEvent.ExecutionStepsUpdated>().flatMap { it.steps }

    private fun command(id: String, status: String, output: String? = null) = obj(
        "id" to id, "type" to "commandExecution", "command" to "printf sample", "status" to status, "aggregatedOutput" to output,
    )

    private fun frame(method: String, vararg params: Pair<String, Any?>) = obj(
        "method" to method, "params" to obj("threadId" to THREAD, "turnId" to TURN, *params),
    )

    private suspend fun TestScope.deliver(channel: Wire, method: String, vararg params: Pair<String, Any?>) {
        channel.events.emit(RemoteRpcEvent("codex.app.frame", obj("streamId" to channel.streamId, "frame" to frame(method, *params))))
        runCurrent()
    }

    private class Wire : RemoteRpcChannel {
        override val scope = RemoteRpcConnectionScope("https://remote.example", "account", "host", "client", "connection", 1)
        override val capabilities = setOf("codex.appserver.v1")
        override val events = MutableSharedFlow<RemoteRpcEvent>()
        lateinit var streamId: String
        var promptCount = 0

        override suspend fun invoke(method: String, params: JsonValue.JObject, requestId: String, timeoutMs: Long): JsonValue {
            if (method == "codex.app.stream.open") streamId = params.requiredText("streamId")
            if (params.text("method") == "turn/start") promptCount++
            return if (params.text("method") == "turn/start") obj("turn" to obj("id" to TURN)) else obj()
        }

        override suspend fun close() = Unit
    }

    private companion object {
        const val THREAD = "thread"
        const val TURN = "turn"
    }
}
