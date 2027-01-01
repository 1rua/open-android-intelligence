package com.openandroidintelligence.mobile

import android.app.Application
import com.openandroidintelligence.conversation.assistant.AssistantHandoffKey
import com.openandroidintelligence.conversation.batch.DebouncePolicy
import com.openandroidintelligence.conversation.model.*
import com.openandroidintelligence.conversation.state.Loadable
import com.openandroidintelligence.conversation.ports.*
import com.openandroidintelligence.conversation.data.remote.*
import com.openandroidintelligence.mobile.conversations.EncryptedConversationMirror
import com.openandroidintelligence.mobile.conversations.MirroredConversationRepository
import com.openandroidintelligence.conversation.remote.*
import com.openandroidintelligence.conversation.state.WorkbenchController
import kotlin.time.Duration
import com.openandroidintelligence.gateway.remote.rpc.*
import com.openandroidintelligence.gateway.schema.*
import com.openandroidintelligence.mobile.assistant.AssistantHandoffResult
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** 从认证后的 RPC 帧穿过真实载体、仓储、镜像、工作台和通知，不绕过生产投影。 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class RemoteSessionDeliveryIntegrationTest : RemoteSessionDeliveryTestSupport() {
    @Test fun `赫尔墨斯工作区为空时仍可切换并在宿主规范目录新建会话和收发消息`() = runBlocking {
        val account = HermesAccount()
        runtimeConnection = account
        runtime.restoreSessionIfAvailable().join()
        runtime.discover(account.listHosts().single()).join()
        val workspace = selectHermes(account)
        val controller = requireNotNull(runtime.controller.value)
        runtime.createSessionInWorkspace(workspace).join()
        val conversation = RemoteLocalIds.encode(HERMES_SESSION_ID)
        assertTrue(controller.state.value.isDraftSession)
        assertNull(controller.state.value.activeThreadId)
        // Hermes 必须先拿到新会话才能查询默认项。等待该次预建，首发只可复用这一个会话。
        withTimeout(5_000) {
            while (account.calls.none { it.method == "session/new" }) delay(10)
        }
        assertTrue(account.calls.none { it.method == "session/prompt" })

        val draft = "请回复一条测试消息"
        controller.editDraft(draft)
        val submittedId = requireNotNull(controller.enqueueDraft())
        val prompt = withTimeout(5_000) { account.prompt.await() }
        val creation = account.calls.single { it.method == "session/new" }.params
        assertEquals("hermes", JsonFields.string(creation, "backend"))
        assertEquals(HERMES_CWD, JsonFields.string(creation, "cwd"))
        assertEquals(conversation, controller.state.value.activeThreadId)
        assertTrue(controller.state.value.historyHydrated)
        assertTrue(account.calls.none { it.method == "dsh/sessionHistory" })
        assertEquals(1, account.calls.count { it.method == "session/prompt" })
        val meta = requireNotNull(JsonFields.obj(JsonFields.field(prompt.params, "_meta")))
        assertEquals(submittedId, JsonFields.string(meta, "openandroidintelligence/clientRequestId"))
        assertEquals("hermes", JsonFields.string(prompt.params, "backend"))
        assertEquals(HERMES_SESSION_ID, JsonFields.string(prompt.params, "sessionId"))
        assertMobileSource(JsonFields.field(prompt.params, "prompt"), "acp-client", draft)

        val reply = "赫尔墨斯实时回复"
        prompt.emitUpdate(obj("sessionUpdate" to "agent_message_chunk", "content" to obj("type" to "text", "text" to reply)))
        withTimeout(5_000) {
            controller.state.first { state ->
                state.activeThreadId == conversation &&
                    (state.timeline as? Loadable.Ready)?.value.orEmpty().any { !it.isUser && it.text == reply }
            }
        }
        prompt.emitUpdate(obj("sessionUpdate" to "prompt_completed", "stopReason" to "end_turn"))
        val completed = withTimeout(5_000) { controller.state.first { it.generation == GenerationState.COMPLETED } }
        assertEquals(conversation, completed.activeThreadId)
    }

    @Test fun `打开助手历史时从镜像恢复远端历史缺少来源的已验证回答`() = runBlocking {
        val main = ready()
        connection.rpc.frame("item/completed", obj("turnId" to "archived-turn", "item" to obj(
            "id" to "archived-reply", "type" to "agentMessage", "text" to "此前确认的完整回答",
        )))
        awaitReply(main, "此前确认的完整回答")
        connection.rpc.historyRecords = listOf(obj("type" to "event", "event" to obj(
            "seq" to 1, "type" to "assistant/message", "time" to 1L, "data" to obj(
                "turnId" to "archived-turn", "message" to obj("id" to "archived-reply", "role" to "assistant",
                    "source" to obj("kind" to "model"),
                    "content" to listOf(obj("type" to "text", "text" to "缺少来源的远端文字")),
                ),
            ),
        )))
        val assistant = requireNotNull(runtime.createAssistantSessionController("archived-assistant"))
        assistant.openThread(local)
        withTimeout(5_000) {
            assistant.state.first { it.activeThreadId == local && (it.timeline is Loadable.Ready || it.timeline is Loadable.Empty) }
        }
        assertEquals("此前确认的完整回答", rows(assistant).singleOrNull { it.key == "archived-reply" }?.text)
        runtime.releaseAssistantSession("archived-assistant")
    }

    @Test fun `助手订阅被宿主拒绝只向所属会话回传可重试提示和详情`() = runBlocking {
        val main = ready()
        val token = "assistant-stream-failure"
        val assistant = requireNotNull(runtime.createAssistantSessionController(token))
        val thread = "other-thread"
        val threadId = RemoteLocalIds.encode(thread)
        try {
            assistant.openThread(threadId)
            withTimeout(5_000) { connection.rpc.historyReads.receive() }
            connection.rpc.frame("item/completed", obj("turnId" to "assistant-turn", "item" to obj(
                "id" to "assistant-reply", "type" to "agentMessage", "text" to "助手订阅已就绪",
            )), thread)
            awaitReply(assistant, "助手订阅已就绪")
            assertEquals(StreamHealth.LIVE, assistant.state.value.streamHealth)
            assertEquals(local, main.state.value.activeThreadId)

            val rejection = "The CodeX call parameters are invalid."
            connection.rpc.failStream(thread, rejection)
            val failed = withTimeout(5_000) { assistant.state.first {
                it.streamFailureDetail?.conversationId == threadId
            } }
            assertEquals(StreamHealth.LIVE, failed.streamHealth)
            assertFalse(failed.notice?.startsWith("EVENTS_FAILED:") == true)
            val detail = requireNotNull(failed.streamFailureDetail)
            assertTrue(detail.canRetry && detail.sessionNotice)
            assertEquals("INVALID_MESSAGE", detail.failure.code)
            assertEquals(rejection, detail.failure.message)

            connection.rpc.frame("item/completed", obj("turnId" to "main-turn", "item" to obj(
                "id" to "main-reply", "type" to "agentMessage", "text" to "工作台仍可接收回答",
            )))
            awaitReply(main, "工作台仍可接收回答")
            assertEquals(StreamHealth.LIVE, main.state.value.streamHealth)
            assertNull(main.state.value.streamFailureDetail)
            assertFalse(main.state.value.notice?.startsWith("EVENTS_FAILED:") == true)
        } finally {
            runtime.releaseAssistantSession(token)
        }
    }

    @Test fun assistantFirstSendAndHandoffShareTheStreamingConversation() = runBlocking {
        val main = ready()
        val token = "assistant-first"
        val assistant = requireNotNull(runtime.createAssistantSessionController(token))
        withTimeout(5_000) { assistant.state.first { it.historyHydrated } }
        val original = "  助手第一条消息\n保留原稿  "
        assistant.editDraft(original)
        val localMessageId = requireNotNull(assistant.enqueueDraft())
        assertEquals(original, rows(assistant).single { it.clientMessageId?.value == localMessageId }.text)
        val prompt = withTimeout(5_000) { connection.rpc.prompts.receive() }
        assertMobileSource(connection.rpc.inputs.single(), "client", original)
        val threadId = RemoteLocalIds.encode(assistantNative)
        assertEquals(threadId, assistant.state.value.activeThreadId)

        connection.rpc.frame("turn/started", obj("turn" to obj("id" to "assistant-turn")), assistantNative)
        connection.rpc.frame("item/reasoning/textDelta", obj("turnId" to "assistant-turn", "itemId" to "reasoning", "delta" to "正在思考"), assistantNative)
        connection.rpc.frame("item/started", obj("turnId" to "assistant-turn", "item" to obj(
            "id" to "assistant-tool", "type" to "commandExecution", "command" to "echo regression-fixture",
        )), assistantNative)
        connection.rpc.frame("item/agentMessage/delta", obj("turnId" to "assistant-turn", "itemId" to "assistant-reply", "delta" to "流式"), assistantNative)
        awaitReply(assistant, "流式")
        assertTrue(rows(assistant).any { it.hasReasoningSteps })
        assertTrue(rows(assistant).any { it.hasExecutionSteps })
        val handoff = AssistantHandoffKey(token, "live-turn")
        assertTrue(runtime.prepareAssistantHandoff(handoff) is AssistantHandoffResult.Prepared)
        assertTrue(runtime.consumeAssistantHandoff(handoff) is AssistantHandoffResult.Accepted)
        assertEquals(threadId, main.state.value.activeThreadId)
        withTimeout(5_000) { connection.rpc.historyReads.receive() }
        awaitReply(main, "流式")
        assertEquals("两个界面应消费同一条远端订阅", 1, connection.rpc.followCount(assistantNative))
        prompt.complete(turnReceipt("assistant-turn", "assistant-user"))
        connection.rpc.frame("item/completed", obj("turnId" to "assistant-turn", "item" to obj(
            "id" to "assistant-reply", "type" to "agentMessage", "text" to "流式最终回答",
        )), assistantNative)
        awaitReply(assistant, "流式最终回答")
        awaitReply(main, "流式最终回答")
        assertFalse(rows(assistant).single { it.text == "流式最终回答" }.isStreaming)
        assertFalse(rows(main).single { it.text == "流式最终回答" }.isStreaming)
        assertFalse("交接不能重复发送", connection.rpc.prompts.tryReceive().isSuccess)
    }

    @Test fun `连续切回前台后普通消息在同一五秒窗口获得电脑回执且不重复发送`(): Unit = runBlocking {
        val controller = ready()
        runtime.onAppForegrounded()
        repeat(30) {
            runtime.onAppBackgrounded()
            runtime.onAppForegrounded()
        }
        assertSame(controller, runtime.controller.value)
        controller.editDraft("检查恢复后的普通消息")
        // 从点击发送直到原会话显示电脑确认，整段共享一次超时。此处不等待模型回答。
        withTimeout(5_000) {
            controller.sendDraft()
            connection.rpc.prompts.receive().complete(turnReceipt("resume-turn", "resume-user"))
            controller.state.first { state ->
                (state.timeline as? Loadable.Ready)?.value.orEmpty().any { it.isUser && it.generationId == "resume-turn" }
            }
        }
        assertEquals(1, connection.rpc.followCount(native))
        assertFalse(connection.rpc.prompts.tryReceive().isSuccess)
    }

    @Test fun `Codex同一原生流更新当前会话与通知且通知使用目录标题`() = runBlocking {
        val controller = ready()
        controller.editDraft("在吗")
        controller.sendDraft()
        val prompt = withTimeout(5_000) { connection.rpc.prompts.receive() }
        connection.rpc.frame("turn/started", obj("turn" to obj("id" to "turn-a")))
        connection.rpc.frame("item/started", obj("turnId" to "turn-a", "item" to obj("id" to "user-a", "type" to "userMessage",
            "content" to listOf(obj("type" to "text", "text" to "<system-reminder>内部提示尚未闭合")))))
        connection.rpc.frame("item/agentMessage/delta", obj("turnId" to "turn-a", "itemId" to "reply-a", "delta" to "实时回答"))
        awaitReply(controller, "实时回答")
        connection.rpc.frame("item/agentMessage/delta", obj("turnId" to "turn-a", "itemId" to "reply-a", "delta" to "继续"))
        awaitReply(controller, "实时回答继续")
        val notification = withTimeout(5_000) { runtime.nativeConversationNotifications.sessions.first { it.any { row -> row.latestReply == "实时回答继续" } } }.single()
        assertEquals(local, notification.target.conversationId)
        assertEquals("已有会话标题", notification.title)
        prompt.complete(turnReceipt("turn-a", "user-a"))
        connection.rpc.frame("turn/completed", obj("turn" to obj("id" to "turn-a", "status" to "completed")))
        withTimeout(5_000) { controller.state.first { it.generation == com.openandroidintelligence.conversation.model.GenerationState.COMPLETED } }
        assertEquals("实时回答继续", rows(controller).single { !it.isUser }.text)
        assertEquals("在吗", rows(controller).single { it.isUser }.text)
        assertSettledUserBeforeReply(controller, "user-a", "reply-a")
        assertFalse(controller.state.value.notice?.contains("SNAPSHOT_BASELINE_INVALID") == true)
    }
    @Test fun `工作台可原样重发尚未派发的消息并更新加密镜像`() = runBlocking {
        val controller = ready()
        val text = "验证原消息重试"
        controller.editDraft(text)
        controller.sendDraft()
        val first = withTimeout(5_000) { connection.rpc.prompts.receive() }
        first.completeExceptionally(RemoteRpcException("RPC_NOT_SENT", RemoteDeliveryOutcome.NOT_SENT, RemoteRpcFailureOrigin.LOCAL_TRANSPORT))
        withTimeout(5_000) { controller.state.first { it.generation == GenerationState.FAILED } }

        controller.editDraft(text)
        withTimeout(5_000) { controller.state.first { it.canSend } }
        assertNotNull(controller.enqueueDraft())
        val second = withTimeoutOrNull(5_000) { connection.rpc.prompts.receive() }
        assertNotNull("未重新发送，状态 ${controller.state.value.generation}，提示 ${controller.state.value.notice}", second)
        assertEquals(2, connection.rpc.inputs.size)
        connection.rpc.inputs.forEach { assertMobileSource(it, "client", text) }
        requireNotNull(second).complete(turnReceipt("retried-turn", "retried-user"))
        connection.rpc.frame("turn/completed", obj("turn" to obj("id" to "retried-turn", "status" to "completed")))
        withTimeout(5_000) { controller.state.first { it.generation == GenerationState.COMPLETED } }
        assertEquals(listOf(text), rows(controller).filter { it.isUser }.map { it.text })
    }

    @Test fun `Codex工具在工作台实时完成且真正缺少回执的步骤回合结束后为未知`() = runBlocking {
        val controller = ready()
        val turn = "tool-turn"
        val historyTransfers = connection.rpc.calls.count { it.startsWith("codex.app.transfer.commit:") }
        fun toolSteps() = rows(controller).flatMap { it.executionSteps }.associateBy { it.stepId }
        connection.rpc.frame("turn/started", obj("turn" to obj("id" to turn)))
        connection.rpc.frame("item/agentMessage/delta", obj("turnId" to turn, "itemId" to "tool-answer", "delta" to "正在检查"))
        awaitReply(controller, "正在检查")
        for (id in listOf("completed-tool", "missing-tool")) {
            connection.rpc.frame("item/started", obj("turnId" to turn, "item" to obj(
                "id" to id, "type" to "commandExecution", "command" to "printf sample", "status" to "inProgress",
            )))
        }
        withTimeout(5_000) { controller.state.first { toolSteps().size == 2 } }
        connection.rpc.frame("item/completed", obj("turnId" to turn, "item" to obj(
            "id" to "completed-tool", "type" to "commandExecution", "status" to "completed",
            "aggregatedOutput" to "真实结果", "exitCode" to 0,
        )))
        withTimeout(5_000) { controller.state.first { toolSteps()["completed-tool"]?.output == "真实结果" } }
        assertEquals(NativeExecutionStatus.COMPLETED, toolSteps().getValue("completed-tool").status)
        assertEquals(NativeExecutionStatus.RUNNING, toolSteps().getValue("missing-tool").status)
        assertEquals(historyTransfers, connection.rpc.calls.count { it.startsWith("codex.app.transfer.commit:") })
        connection.rpc.frame("turn/completed", obj("turn" to obj("id" to turn, "status" to "completed", "items" to listOf(obj(
            "id" to "snapshot-tool", "type" to "commandExecution", "command" to "printf sample", "status" to "inProgress",
        )))))
        withTimeout(5_000) { controller.state.first { toolSteps()["missing-tool"]?.status == NativeExecutionStatus.UNKNOWN } }
        assertEquals(NativeExecutionStatus.UNKNOWN, toolSteps().getValue("snapshot-tool").status)
        assertEquals("真实结果", toolSteps().getValue("completed-tool").output)
    }

    @Test fun `Codex用户回声先于回执仍回并原稿且相同文本的不同发送分别保留`() = runBlocking {
        val controller = ready()
        repeat(2) { index ->
            controller.editDraft("在吗")
            controller.sendDraft()
            val prompt = withTimeout(5_000) { connection.rpc.prompts.receive() }
            val turn = "turn-$index"
            connection.rpc.frame("turn/started", obj("turn" to obj("id" to turn)))
            connection.rpc.frame("item/started", obj("turnId" to turn, "item" to obj("id" to "user-$index", "type" to "userMessage",
                "content" to listOf(obj("type" to "text", "text" to "在吗")))))
            prompt.complete(turnReceipt(turn, "user-$index"))
            connection.rpc.frame("item/agentMessage/delta", obj("turnId" to turn, "itemId" to "reply-$index", "delta" to "回答$index"))
            awaitReply(controller, "回答$index")
            connection.rpc.frame("turn/completed", obj("turn" to obj("id" to turn, "status" to "completed")))
            withTimeout(5_000) { controller.state.first { it.generation == com.openandroidintelligence.conversation.model.GenerationState.COMPLETED } }
            val currentRows = rows(controller)
            assertEquals("远端回声和本地原稿必须属于同一次发送", index + 1, currentRows.count { it.isUser })
            assertSettledUserBeforeReply(controller, "user-$index", "reply-$index")
        }
        assertEquals(setOf("user-0", "user-1"), rows(controller).filter { it.isUser }.map { it.key }.toSet())
        assertEquals(2, rows(controller).filter { it.isUser }.mapNotNull { it.clientMessageId }.distinct().size)
    }
    @Test fun `Codex回执先于回声且历史不回传客户端身份时仍只显示一条用户消息`() = runBlocking {
        val controller = ready()
        controller.editDraft("重复历史验证")
        controller.sendDraft()
        val prompt = withTimeout(5_000) { connection.rpc.prompts.receive() }
        prompt.complete(turnReceipt("ack-turn", "ack-user"))
        withTimeout(5_000) { controller.state.first { state ->
            (state.timeline as? Loadable.Ready)?.value.orEmpty().any { it.isUser && it.generationId == "ack-turn" }
        } }
        connection.rpc.frame("turn/started", obj("turn" to obj("id" to "ack-turn")))
        connection.rpc.frame("item/started", obj("turnId" to "ack-turn", "item" to obj("id" to "ack-user", "type" to "userMessage",
            "content" to listOf(obj("type" to "text", "text" to "重复历史验证")))))
        connection.rpc.frame("item/agentMessage/delta", obj("turnId" to "ack-turn", "itemId" to "ack-reply", "delta" to "回执之后的回答"))
        awaitReply(controller, "回执之后的回答")
        connection.rpc.frame("turn/completed", obj("turn" to obj("id" to "ack-turn", "status" to "completed")))
        withTimeout(5_000) { controller.state.first { it.generation == com.openandroidintelligence.conversation.model.GenerationState.COMPLETED } }
        val user = rows(controller).single { it.isUser }
        assertEquals("ack-user", user.key)
        assertNotNull(user.clientMessageId)
        connection.rpc.historyRecords = listOf(obj("type" to "event", "event" to obj("seq" to 1, "time" to System.currentTimeMillis(),
            "type" to "user/message", "data" to obj("id" to "ack-user", "source" to obj("kind" to "user"),
                "content" to listOf(obj("type" to "text", "text" to "重复历史验证"))))),
            obj("type" to "event", "event" to obj("seq" to 2, "time" to System.currentTimeMillis(), "type" to "assistant/message",
                "data" to obj("message" to obj("id" to "history-watermark", "content" to listOf(obj("type" to "text", "source" to obj("kind" to "model"), "text" to "历史水位")))))))
        controller.retryTimeline()
        withTimeout(5_000) { connection.rpc.historyReads.receive() }
        awaitReply(controller, "历史水位")
        assertEquals(1, rows(controller).count { it.isUser })
        assertEquals(user.clientMessageId, rows(controller).single { it.isUser }.clientMessageId)
        assertSettledUserBeforeReply(controller, "ack-user", "ack-reply")
        val owner = controller.localConversationScope
        val reopened = EncryptedConversationMirror(context, owner, key)
        try {
            assertEquals("ack-user", reopened.loadSendAtoms(local).single().messageId)
            assertEquals(1, reopened.mergeTimeline(local, reopened.timeline(local)!!).messages.count { it.sender == "user" })
        } finally { reopened.closeStore() }
    }
    @Test fun `Codex同轮引导缺少请求关联时保留独立发送且不能冒认普通用户身份`() = runBlocking {
        val controller = ready()
        controller.editDraft("初始问题")
        val firstId = requireNotNull(controller.enqueueDraft())
        val prompt = withTimeout(5_000) { connection.rpc.prompts.receive() }
        connection.rpc.frame("turn/started", obj("turn" to obj("id" to "steer-turn")))
        connection.rpc.frame("item/started", obj("turnId" to "steer-turn", "item" to obj("id" to "normal-user", "type" to "userMessage",
            "content" to listOf(obj("type" to "text", "text" to "初始问题")))))
        connection.rpc.frame("item/agentMessage/delta", obj("turnId" to "steer-turn", "itemId" to "normal-reply", "delta" to "继续执行"))
        awaitReply(controller, "继续执行")
        // 固定先收到助手正文、后收到用户回执的顺序。追加引导前需确认原问题已绑定到自己的原生行。
        prompt.complete(turnReceipt("steer-turn", "normal-user"))
        val settled = withTimeout(5_000) {
            controller.state.map { (it.timeline as? Loadable.Ready)?.value.orEmpty() }.first { entries ->
                entries.any { it.isUser && it.key == "normal-user" && it.clientMessageId?.value == firstId }
            }
        }
        val normalClientId = requireNotNull(settled.single { it.key == "normal-user" }.clientMessageId)
        controller.editDraft("保留当前任务并纠正方向")
        controller.sendDraft(MessageDeliveryMode.STEER)
        val steer = withTimeout(5_000) { connection.rpc.steers.receive() }
        val localSteer = rows(controller).single { it.isUser && it.localPlaceholder && it.clientMessageId != normalClientId }
        val steerClientId = requireNotNull(localSteer.clientMessageId)
        connection.rpc.frame("item/started", obj("turnId" to "steer-turn", "item" to obj("id" to "steer-user", "type" to "userMessage",
            "content" to listOf(obj("type" to "text", "text" to "保留当前任务并纠正方向")))))
        steer.complete(obj("turnId" to "steer-turn"))
        connection.rpc.frame("item/agentMessage/delta", obj("turnId" to "steer-turn", "itemId" to "steer-reply", "delta" to "采用新方向"))
        awaitReply(controller, "采用新方向")
        val currentRows = rows(controller)
        assertEquals("后到的同轮引导不能改绑普通发送的原生用户身份", normalClientId,
            currentRows.single { it.key == "normal-user" }.clientMessageId)
        assertFalse("无独立正文来源的同轮回声不得成为单独气泡", currentRows.any { it.key == "steer-user" })
        assertTrue("尚无权威回并身份时必须保留用户自己的独立发送原子", currentRows.any {
            it.isUser && it.localPlaceholder && it.clientMessageId == steerClientId
        })
        val reopened = EncryptedConversationMirror(context, controller.localConversationScope, key)
        try {
            val atoms = reopened.loadSendAtoms(local)
            assertEquals("normal-user", atoms.single { it.clientMessageId == normalClientId }.messageId)
            assertTrue("未关联的 STEER 回声不能产生将本地原子绑定到服务器行的错误受理事实",
                atoms.single { it.clientMessageId == steerClientId }.messageId in setOf(null, steerClientId.value))
        } finally { reopened.closeStore() }
    }
    @Test fun `切换会话后的迟到Codex回执只升级原会话用户身份`() = runBlocking {
        val controller = ready()
        controller.editDraft("原会话消息")
        controller.sendDraft()
        val prompt = withTimeout(5_000) { connection.rpc.prompts.receive() }
        connection.rpc.frame("turn/started", obj("turn" to obj("id" to "late-turn")))
        connection.rpc.frame("item/started", obj("turnId" to "late-turn", "item" to obj("id" to "late-user", "type" to "userMessage",
            "content" to listOf(obj("type" to "text", "text" to "原会话消息")))))
        val other = RemoteLocalIds.encode("other-thread")
        controller.openThread(other)
        withTimeout(5_000) { controller.state.first { it.activeThreadId == other && (it.timeline is Loadable.Empty || it.timeline is Loadable.Ready) } }
        prompt.complete(turnReceipt("late-turn", "late-user"))
        connection.rpc.frame("item/agentMessage/delta", obj("turnId" to "late-turn", "itemId" to "late-reply", "delta" to "原会话迟到回答"))
        withTimeout(5_000) { runtime.nativeConversationNotifications.sessions.first { sessions -> sessions.any { it.latestReply == "原会话迟到回答" } } }
        assertEquals(other, controller.state.value.activeThreadId)
        assertTrue("旧回执不得借当前会话归属写入用户行", rows(controller).isEmpty())
        controller.openThread(local)
        withTimeout(5_000) { controller.state.first { state ->
            state.activeThreadId == local && (state.timeline as? Loadable.Ready)?.value.orEmpty().any { it.key == "late-user" && it.clientMessageId != null }
        } }
        awaitReply(controller, "原会话迟到回答")
        assertEquals(1, rows(controller).count { it.isUser })
        assertSettledUserBeforeReply(controller, "late-user", "late-reply")
    }
    @Test fun `生产Codex事件的不透明游标不能中断镜像后的正文订阅`() = runBlocking {
        val owner = ConversationScope("source-profile", "source-endpoint", "account", "source-install")
        val workspace = RemoteWorkspace(AgentEndpoint(EndpointKey(RemoteServiceOrigin.fromCanonicalOrigin("https://delivery.example"),
            "account", "host", BackendId("codex"), "workspace"), "工作区"), "/workspace")
        val mirror = EncryptedConversationMirror(context, owner, key)
        val repository = RemoteConversationRepository(CodexSessionCarrier(connection.rpc), workspace, scope, { local },
            onEvent = { _, event -> mirror.commitNativeEvents(listOf(event)) })
        val source = MirroredConversationRepository(repository, mirror)
        val received = scope.async(start = CoroutineStart.UNDISPATCHED) {
            source.observeEvents(owner).first { it is VerifiedConversationEvent.TimelineUpsert }
        }
        try {
            repository.timeline(local, PageRequest())
            connection.rpc.frame("turn/started", obj("turn" to obj("id" to "source-turn")))
            connection.rpc.frame("item/agentMessage/delta", obj("turnId" to "source-turn", "itemId" to "source-reply", "delta" to "源订阅回答"))
            val event = withTimeout(5_000) { received.await() } as VerifiedConversationEvent.TimelineUpsert
            assertTrue("合法事件身份由生产投影生成，不应继承旧线协议字母表限制", event.eventId.contains(':'))
            assertEquals(event.eventId, mirror.loadCursor(owner.accountId))
        } finally {
            received.cancelAndJoin()
            repository.close()
            mirror.closeStore()
        }
    }
    @Test fun `Codex多线程调度下镜像与持久化未落盘时终态快照不得穿透pendingBatch`() = runBlocking {
        val owner = ConversationScope("mt-profile", "mt-endpoint", "account", "mt-install")
        val endpointKey = EndpointKey(RemoteServiceOrigin.fromCanonicalOrigin("https://delivery.example"), "account", "host", BackendId("codex"), "workspace")
        val workspace = RemoteWorkspace(AgentEndpoint(endpointKey, "工作区"), "/workspace")
        val mtRoot = SupervisorJob()
        val mtScope = CoroutineScope(mtRoot + Dispatchers.Default)
        val mirror = EncryptedConversationMirror(context, owner, key)
        val frames = MutableSharedFlow<JsonValue>()
        val prompts = Channel<Pair<String, CompletableDeferred<JsonValue>>>(Channel.UNLIMITED)
        val carrier = deliveryCarrier(workspace, frames, prompts)
        val acceptedEmitted = Channel<String>(Channel.UNLIMITED)
        val repository = RemoteConversationRepository(carrier, workspace, mtScope, { local }, onEvent = { _, event ->
            mirror.commitNativeEvents(listOf(event))
            if (event is VerifiedConversationEvent.MessageAccepted) {
                acceptedEmitted.trySend(event.correlationId)
            }
        })
        val source = MirroredConversationRepository(repository, mirror)
        val controller = WorkbenchController(
            mtScope, source, object : AgentCommandCatalogRepository {
                override suspend fun get(gatewayId: String, languageCode: String) = AgentCommandCatalog(CatalogVersion("test"), emptyList())
            }, { owner }, debouncePolicy = DebouncePolicy(delay = Duration.ZERO), supportsMessageBatches = true,
            replyTimeouts = WorkbenchController.ReplyTimeouts(enabled = false), clock = { 1000 }, persistence = mirror,
        )
        try {
            controller.openThread(local)
            withTimeout(5_000) {
                controller.state.first { it.activeThreadId == local && (it.timeline is Loadable.Ready || it.timeline is Loadable.Empty) }
            }
            repeat(10) { verifyDeliveryRound(it, controller, frames, prompts, acceptedEmitted) }
        } finally {
            controller.closeAndAwait()
            repository.close()
            mirror.closeStore()
            mtRoot.cancelAndJoin()
        }
    }

    private suspend fun verifyDeliveryRound(
        round: Int, controller: WorkbenchController, frames: MutableSharedFlow<JsonValue>,
        prompts: Channel<Pair<String, CompletableDeferred<JsonValue>>>, acceptedEmitted: Channel<String>,
    ) {
        val turnId = "mt-turn-$round"
        val userId = "mt-user-$round"
        val replyId = "mt-reply-$round"
        controller.editDraft("并发$round")
        controller.sendDraft()
        val (clientIdValue, prompt) = withTimeout(5_000) { prompts.receive() }
        frames.emit(obj("method" to "turn/started", "params" to obj("threadId" to native, "turn" to obj("id" to turnId))))
        withTimeout(5_000) {
            controller.state.first { it.generation == GenerationState.RUNNING || it.generation == GenerationState.QUEUED }
        }
        frames.emit(obj("method" to "item/started", "params" to obj("threadId" to native, "turnId" to turnId,
            "item" to obj("id" to userId, "type" to "userMessage", "content" to listOf(obj("type" to "text", "text" to "并发$round"))))))
        frames.emit(obj("method" to "item/agentMessage/delta", "params" to obj("threadId" to native, "turnId" to turnId,
            "itemId" to replyId, "delta" to "回答$round")))
        // 完成 prompt 并确认回执已进入镜像与 IO 管道后立即触发 turn/completed，验证跨调度器零间隙屏障。
        prompt.complete(turnReceipt(turnId, userId))
        withTimeout(5_000) {
            while (acceptedEmitted.receive() != clientIdValue) Unit
        }
        frames.emit(obj("method" to "turn/completed", "params" to obj("threadId" to native,
            "turn" to obj("id" to turnId, "status" to "completed"))))
        val terminalState = withTimeout(5_000) {
            controller.state.first { it.generation == GenerationState.COMPLETED }
        }
        assertFalse("第${round}轮进入 COMPLETED 时不应残留待接收占位", terminalState.pendingBatch.any {
            it.key.removePrefix("local_") == clientIdValue
        })
        assertSettledUserBeforeReply(controller, userId, replyId)
    }
}
