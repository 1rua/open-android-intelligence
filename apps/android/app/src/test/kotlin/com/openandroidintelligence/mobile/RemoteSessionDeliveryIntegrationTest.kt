package com.openandroidintelligence.mobile

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.openandroidintelligence.conversation.assistant.AssistantHandoffKey
import com.openandroidintelligence.conversation.batch.DebouncePolicy
import com.openandroidintelligence.conversation.model.*
import com.openandroidintelligence.conversation.state.Loadable
import com.openandroidintelligence.conversation.ports.*
import com.openandroidintelligence.conversation.data.remote.RemoteWorkspace
import com.openandroidintelligence.conversation.data.remote.RemoteConversationRepository
import com.openandroidintelligence.conversation.data.remote.CodexSessionCarrier
import com.openandroidintelligence.conversation.data.remote.RemoteHistoryPage
import com.openandroidintelligence.conversation.data.remote.RemoteModelCatalog
import com.openandroidintelligence.conversation.data.remote.RemoteModelSelection
import com.openandroidintelligence.conversation.data.remote.RemoteSessionCarrier
import com.openandroidintelligence.conversation.data.remote.RemoteSessionPage
import com.openandroidintelligence.conversation.data.remote.RemoteSessionRow
import com.openandroidintelligence.mobile.conversations.EncryptedConversationMirror
import com.openandroidintelligence.mobile.conversations.MirroredConversationRepository
import com.openandroidintelligence.conversation.remote.*
import com.openandroidintelligence.conversation.state.WorkbenchController
import kotlin.time.Duration
import com.openandroidintelligence.encrypted.store.AesGcmKeyProvider
import com.openandroidintelligence.gateway.remote.auth.RemoteLoginResult
import com.openandroidintelligence.gateway.remote.authproduction.RemoteActiveAccount
import com.openandroidintelligence.gateway.remote.identity.RemoteRole
import com.openandroidintelligence.gateway.remote.network.*
import com.openandroidintelligence.gateway.remote.rpc.*
import com.openandroidintelligence.gateway.remote.runtime.RemoteAccountConnectionState
import com.openandroidintelligence.gateway.remote.runtime.RemoteHostConnectionState
import com.openandroidintelligence.gateway.schema.*
import com.openandroidintelligence.kernel.*
import com.openandroidintelligence.mobile.plugins.thirdPartyOnlyHost
import com.openandroidintelligence.mobile.assistant.AssistantHandoffResult
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.test.*
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** 从认证后的 RPC 帧穿过真实载体、仓储、镜像、工作台和通知，不绕过生产投影。 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class RemoteSessionDeliveryIntegrationTest {
    private val context get() = ApplicationProvider.getApplicationContext<Application>()
    private val root = SupervisorJob()
    private val scope = CoroutineScope(root + Dispatchers.Unconfined)
    private val connection = Account()
    private var runtimeConnection: RemoteAccountConnection = connection
    private val runtimeFixture = lazy { createRuntime(runtimeConnection) }
    private val runtime by runtimeFixture
    private val native = "opaque-thread-identity"
    private val assistantNative = "first-assistant-thread"
    private val local get() = RemoteLocalIds.encode(native)
    private val key = object : AesGcmKeyProvider {
        override fun getOrCreate() = SecretKeySpec(ByteArray(32) { 61 }, "AES")
        override fun delete() = Unit
    }
    @Before fun setup() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
    }
    private fun createRuntime(connection: RemoteAccountConnection): RemoteRuntime {
        val audit = AndroidAuditStore(InMemoryAuditSink())
        val grants = PairingGrantStateHolder(InMemoryPairingGrantStore(), audit)
        val trust = DeveloperTrustMode()
        val host = thirdPartyOnlyHost(context, grants, trust, NativePluginLoader(trust), "remote-delivery-tests")
        host.attach(PluginKernel(HostEnvelope(host.hostCapabilities), PhoneLimits(host.phoneCapabilities), host.runtimes,
            audit, trust, host.nativeLoader, host.selector, grants::currentKernelGrant,
            mediate = host::mediate, authorizeInvocation = host::authorizeKernelInvocation))
        return RemoteRuntime(context, scope, host, grants, { _, _, _ -> false }, { connection }, key)
    }
    @After fun close() = runBlocking {
        if (runtimeFixture.isInitialized()) runtime.logout().join()
        root.cancelAndJoin()
        Dispatchers.resetMain()
    }
    private fun obj(vararg pairs: Pair<String, Any?>) = Json.of(linkedMapOf(*pairs)) as JsonValue.JObject
    private suspend fun ready(): WorkbenchController {
        runtime.restoreSessionIfAvailable().join()
        val workspace = RemoteWorkspace(AgentEndpoint(EndpointKey(RemoteServiceOrigin.fromCanonicalOrigin("https://delivery.example"),
            "account", "host", BackendId("codex"), "workspace"), "工作区"), "/workspace")
        runtime.select(workspace).join()
        val controller = requireNotNull(runtime.controller.value)
        withTimeout(5_000) { controller.state.first { it.activeThreadId == local && (it.timeline is Loadable.Ready || it.timeline is Loadable.Empty) } }
        while (connection.rpc.historyReads.tryReceive().isSuccess) Unit
        return controller
    }
    private fun rows(controller: WorkbenchController) = (controller.state.value.timeline as? Loadable.Ready)?.value.orEmpty()

    @Test fun `赫尔墨斯工作区为空时仍可切换并在宿主规范目录新建会话和收发消息`() = runBlocking {
        val account = HermesAccount()
        runtimeConnection = account
        runtime.restoreSessionIfAvailable().join()
        runtime.discover(account.listHosts().single()).join()
        val agents = runtime.agentConnection.value.agents
        val cursor = agents.single { it.key.backendId.value == "cursor" }
        val hermes = agents.single { it.key.backendId.value == "hermes" }
        assertEquals(EndpointAvailability.AVAILABLE, hermes.availability)

        runtime.selectAgent(cursor).join()
        assertEquals(cursor.key, runtime.agentConnection.value.activeAgent)
        runtime.selectAgent(hermes).join()
        assertNull("应能从 Cursor 切换到赫尔墨斯", runtime.agentConnection.value.errorCode)
        assertEquals(hermes.key, runtime.agentConnection.value.activeAgent)
        val workspace = runtime.workspaceContext.value.workspaces.single()
        assertEquals(workspace.endpoint.key, runtime.workspaceContext.value.activeWorkspace)
        assertEquals(HERMES_CWD, workspace.endpoint.key.workspaceId)
        assertEquals(HERMES_CWD, workspace.path)
        assertTrue("应实际读取赫尔墨斯的空工作区目录", account.calls.any {
            it.method == "dsh/workspaceList" && JsonFields.string(it.params, "backend") == "hermes"
        })
        assertEquals(setOf("."), account.calls.filter { it.method == "dsh/directoryList" }
            .map { JsonFields.string(it.params, "path") }.toSet())
        assertTrue("显式创建前不应有建会话请求", account.calls.none { it.method == "session/new" })

        val controller = requireNotNull(runtime.controller.value)
        runtime.createSessionInWorkspace(workspace).join()
        val conversation = RemoteLocalIds.encode(HERMES_SESSION_ID)
        withTimeout(5_000) {
            controller.state.first { it.activeThreadId == conversation && it.historyHydrated }
        }
        val creation = account.calls.single { it.method == "session/new" }.params
        assertEquals("hermes", JsonFields.string(creation, "backend"))
        assertEquals(HERMES_CWD, JsonFields.string(creation, "cwd"))

        val draft = "请回复一条测试消息"
        controller.editDraft(draft)
        controller.sendDraft()
        val prompt = withTimeout(5_000) { account.prompt.await() }
        assertEquals(1, account.calls.count { it.method == "session/prompt" })
        assertNull(JsonFields.field(prompt.params, "_meta"))
        assertEquals("hermes", JsonFields.string(prompt.params, "backend"))
        assertEquals(HERMES_SESSION_ID, JsonFields.string(prompt.params, "sessionId"))
        assertEquals(Json.of(listOf(obj("type" to "text", "text" to draft))), JsonFields.field(prompt.params, "prompt"))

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

    @Test fun `助手订阅断流只向所属会话回传提示和详情`() = runBlocking {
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

            connection.rpc.failStream(thread, "Host 提前关闭了订阅")
            val failed = withTimeout(5_000) { assistant.state.first {
                it.notice == "EVENTS_FAILED:EVENT_STREAM_FAILED" && it.streamFailureDetail?.conversationId == threadId
            } }
            assertEquals(StreamHealth.FAILED, failed.streamHealth)
            assertEquals("Host 提前关闭了订阅", failed.streamFailureDetail?.failure?.message)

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

    private fun assertSettledUserBeforeReply(controller: WorkbenchController, userId: String, replyId: String) {
        val currentRows = rows(controller)
        val user = currentRows.single { it.key == userId && it.isUser }
        val clientId = requireNotNull(user.clientMessageId)
        val replyIndex = currentRows.indexOfFirst { it.key == replyId && !it.isUser }
        assertTrue("对应的 Assistant 回复必须存在", replyIndex >= 0)
        assertTrue("用户输入必须位于所属回复之前", currentRows.indexOf(user) < replyIndex)
        assertFalse("确认原生用户身份后对应发送成员不应残留待接收占位", controller.state.value.pendingBatch.any {
            it.key.removePrefix("local_") == clientId.value
        })
    }
    private fun turnReceipt(turnId: String, userItemId: String) = obj(
        "turn" to obj("id" to turnId, "items" to listOf(obj("id" to userItemId, "type" to "userMessage"))),
    )

    private suspend fun awaitReply(controller: WorkbenchController, text: String) {
        val observed = withTimeoutOrNull(5_000) { controller.state.first { state ->
            assertFalse("正文消费者不能因身份异常中止：${state.notice}", state.notice?.startsWith("EVENT_APPLY_FAILED:") == true)
            (state.timeline as? Loadable.Ready)?.value.orEmpty().any { !it.isUser && it.text == text }
        } }
        assertNotNull("未收到实时正文：active=${controller.state.value.activeThreadId}, notice=${controller.state.value.notice}, " +
            "health=${controller.state.value.streamHealth}, generation=${controller.state.value.generation}, " +
            "rows=${rows(controller).map { Triple(it.key, it.text, it.generationId) }}, " +
            "notifications=${runtime.nativeConversationNotifications.sessions.value.map { Triple(it.target.conversationId, it.latestReply, it.status) }}, " +
            "rpc=${connection.rpc.calls}, sent=${connection.rpc.sentFrames}, listeners=${connection.rpc.events.subscriptionCount.value}", observed)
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
        controller.sendDraft()
        val prompt = withTimeout(5_000) { connection.rpc.prompts.receive() }
        connection.rpc.frame("turn/started", obj("turn" to obj("id" to "steer-turn")))
        connection.rpc.frame("item/started", obj("turnId" to "steer-turn", "item" to obj("id" to "normal-user", "type" to "userMessage",
            "content" to listOf(obj("type" to "text", "text" to "初始问题")))))
        prompt.complete(turnReceipt("steer-turn", "normal-user"))
        connection.rpc.frame("item/agentMessage/delta", obj("turnId" to "steer-turn", "itemId" to "normal-reply", "delta" to "继续执行"))
        awaitReply(controller, "继续执行")
        val normalClientId = requireNotNull(rows(controller).single { it.key == "normal-user" }.clientMessageId)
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
        val carrier = object : RemoteSessionCarrier {
            override val backend = "codex"
            override val channel = connection.rpc
            override val capabilities = setOf(SessionCapability.SEND, SessionCapability.STREAM)
            override suspend fun workspaces() = listOf(workspace)
            override suspend fun sessions(workspace: RemoteWorkspace, page: PageRequest) = RemoteSessionPage(listOf(RemoteSessionRow(native, "已有会话标题", 1L, 1L)))
            override suspend fun create(workspace: RemoteWorkspace): RemoteSessionRow = error("不应新建")
            override suspend fun history(sessionId: String, page: PageRequest) = RemoteHistoryPage(emptyList())
            override fun follow(sessionId: String): Flow<JsonValue> = flow {
                emit(obj("type" to "remote-stream-ready"))
                emitAll(frames)
            }
            override suspend fun prompt(sessionId: String, requestId: String, content: List<JsonValue>, model: RemoteModelSelection?): JsonValue =
                CompletableDeferred<JsonValue>().also { prompts.send(requestId to it) }.await()
            override suspend fun interrupt(sessionId: String, generationId: String): JsonValue = obj()
            override suspend fun respond(sessionId: String, handle: String, allow: Boolean): JsonValue = obj()
            override suspend fun models(sessionId: String): RemoteModelCatalog = RemoteModelCatalog(emptyList(), emptyMap())
            override suspend fun selectModel(sessionId: String, selection: RemoteModelSelection) = selection
        }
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
            repeat(10) { round ->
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
        } finally {
            controller.closeAndAwait()
            repository.close()
            mirror.closeStore()
            mtRoot.cancelAndJoin()
        }
    }
    private data class AcpCall(val method: String, val params: JsonValue.JObject)

    private data class AcpPrompt(val params: JsonValue.JObject, val emitUpdate: suspend (JsonValue.JObject) -> Unit)

    private inner class HermesAccount : RemoteAccountConnection {
        override val account = MutableStateFlow<RemoteActiveAccount?>(null)
        override val state = MutableStateFlow(RemoteAccountConnectionState.READY)
        override val hostState = MutableStateFlow(RemoteHostConnectionState.ONLINE)
        val calls = CopyOnWriteArrayList<AcpCall>()
        val prompt = CompletableDeferred<AcpPrompt>()
        private val created = AtomicBoolean()
        private val nextGeneration = AtomicLong()
        private val peers = ConcurrentHashMap<String, AuthenticatedRemotePeer>()

        override suspend fun login(origin: String, email: String, password: String): RemoteLoginResult =
            error("本测试只恢复已认证账号")

        override suspend fun restore() = RemoteActiveAccount(ORIGIN, ACCOUNT_ID, 1).also { account.value = it }

        override suspend fun listHosts() = listOf(RemoteHostDevice("acp-host", "测试电脑", "linux", "membership", true))

        override suspend fun connect(hostDeviceId: String): RemoteRpcChannel {
            val generation = nextGeneration.incrementAndGet()
            val scope = RemoteRpcConnectionScope(ORIGIN, ACCOUNT_ID, hostDeviceId, "acp-client", "acp-connection-$generation", generation)
            peers[scope.connectionId] = AuthenticatedRemotePeer(
                scope, "sha256:" + "1".repeat(64), "sha256:" + "2".repeat(64), RemoteRole.CLIENT,
            )
            return AcpChannel(scope)
        }

        override fun authenticatedPeer(connectionId: String) = peers[connectionId]
            ?: throw RemoteRpcException("CONNECTION_BINDING_MISMATCH")

        override suspend fun logout() { account.value = null }

        private inner class AcpChannel(override val scope: RemoteRpcConnectionScope) : RemoteRpcChannel {
            override val capabilities = setOf("agent.acp.v1", "agent.acp.cursor.v1", "agent.acp.hermes.v1")
            override val workspaceTypes = listOf("cursor", "hermes").map { backend ->
                obj("id" to backend, "name" to backend, "capability" to "agent.acp.$backend.v1", "available" to true)
            }
            override val events = MutableSharedFlow<RemoteRpcEvent>()
            private val streams = ConcurrentHashMap<String, String>()
            private val transfers = ConcurrentHashMap<String, String>()

            override suspend fun invoke(method: String, params: JsonValue.JObject, requestId: String, timeoutMs: Long): JsonValue =
                when (method) {
                    "harness.transport.describe", "agent.acp.transfer.open" -> obj()
                    "agent.acp.call" -> call(params)
                    "agent.acp.stream.open" -> {
                        streams[params.required("streamId")] = params.required("sessionId")
                        obj()
                    }
                    "agent.acp.stream.close" -> {
                        streams.remove(params.required("streamId"))
                        obj()
                    }
                    "agent.acp.transfer.chunk" -> {
                        transfers[params.required("transferId")] = params.required("data")
                        obj()
                    }
                    "agent.acp.transfer.commit" -> {
                        val bytes = Base64.getDecoder().decode(transfers.getValue(params.required("transferId")))
                        val envelope = requireNotNull(JsonFields.obj(Json.parse(bytes.decodeToString())))
                        obj("kind" to "inline", "response" to call(envelope))
                    }
                    "agent.acp.transfer.close" -> {
                        transfers.remove(params.required("transferId"))
                        obj()
                    }
                    else -> error("未预期的宿主请求：$method")
                }

            private fun call(envelope: JsonValue.JObject): JsonValue {
                val method = envelope.required("method")
                val params = requireNotNull(JsonFields.obj(JsonFields.field(envelope, "params")))
                calls += AcpCall(method, params)
                return when (method) {
                    "dsh/workspaceList" -> when (params.required("backend")) {
                        "cursor" -> Json.of(listOf(obj("path" to "/workspace/cursor", "title" to "原工作区")))
                        "hermes" -> Json.of(emptyList<JsonValue>())
                        else -> error("未预期的后端")
                    }
                    "dsh/directoryList" -> obj("path" to HERMES_CWD, "entries" to emptyList<JsonValue>(), "truncated" to false)
                    "dsh/sessionList" -> obj("items" to if (params.required("backend") == "hermes" && created.get()) {
                        listOf(obj("conversationId" to HERMES_SESSION_ID, "title" to "测试会话", "updatedAt" to 1))
                    } else emptyList<JsonValue>())
                    "session/new" -> {
                        check(created.compareAndSet(false, true)) { "重复创建测试会话" }
                        obj("sessionId" to HERMES_SESSION_ID)
                    }
                    "dsh/sessionHistory" -> obj("events" to emptyList<JsonValue>())
                    "dsh/sessionModels" -> obj("groups" to emptyList<JsonValue>())
                    "session/prompt" -> {
                        // 固定 Host 在派发前严格校验提示字段。
                        if (JsonFields.field(params, "_meta") != null) {
                            throw RemoteRpcException("INVALID_MESSAGE", origin = RemoteRpcFailureOrigin.REMOTE,
                                diagnostic = RemoteRpcDiagnostic("INVALID_MESSAGE", obj(
                                    "code" to "INVALID_MESSAGE", "message" to "The ACP parameters are invalid.",
                                )))
                        }
                        val sessionId = params.required("sessionId")
                        prompt.complete(AcpPrompt(params) { update -> emitUpdate(sessionId, update) })
                        obj("accepted" to true, "stopReason" to "in_progress")
                    }
                    else -> error("未预期的 ACP 请求：$method")
                }
            }

            private suspend fun emitUpdate(sessionId: String, update: JsonValue.JObject) {
                val streamIds = streams.filterValues { it == sessionId }.keys
                check(streamIds.isNotEmpty()) { "客户端尚未订阅该会话的 ACP 流" }
                val frame = obj("method" to "session/update", "params" to obj("sessionId" to sessionId, "update" to update))
                for (streamId in streamIds) {
                    events.emit(RemoteRpcEvent("agent.acp.frame", obj("streamId" to streamId, "frame" to frame)))
                }
            }

            override suspend fun close() { peers.remove(scope.connectionId) }
        }
    }

    private fun JsonValue.JObject.required(name: String): String =
        requireNotNull(JsonFields.string(this, name)) { "缺少请求字段 $name" }

    private companion object {
        const val ORIGIN = "https://acp-switch.example"
        const val ACCOUNT_ID = "acp-switch-account"
        const val HERMES_CWD = "/workspace/canonical-hermes"
        const val HERMES_SESSION_ID = "hermes-session-native"
    }

    private inner class Account : RemoteAccountConnection {
        override val account = MutableStateFlow<RemoteActiveAccount?>(null)
        override val state = MutableStateFlow(RemoteAccountConnectionState.READY)
        override val hostState = MutableStateFlow(RemoteHostConnectionState.ONLINE)
        val rpc = Rpc()
        override suspend fun login(origin: String, email: String, password: String): RemoteLoginResult = error("测试只恢复账号")
        override suspend fun restore() = RemoteActiveAccount("https://delivery.example", "account", 1).also { account.value = it }
        override suspend fun listHosts() = listOf(RemoteHostDevice("host", "电脑", "linux", "membership", true))
        override suspend fun connect(hostDeviceId: String): RemoteRpcChannel = rpc
        override fun authenticatedPeer(connectionId: String) = AuthenticatedRemotePeer(rpc.scope, "sha256:" + "1".repeat(64), "sha256:" + "2".repeat(64), RemoteRole.CLIENT)
        override suspend fun logout() { account.value = null }
    }
    private inner class Rpc : RemoteRpcChannel {
        override val scope = RemoteRpcConnectionScope("https://delivery.example", "account", "host", "client", "connection", 1)
        override val capabilities = setOf("codex.appserver.v1")
        override val events = MutableSharedFlow<RemoteRpcEvent>()
        val prompts = Channel<CompletableDeferred<JsonValue>>(Channel.UNLIMITED)
        val steers = Channel<CompletableDeferred<JsonValue>>(Channel.UNLIMITED)
        val historyReads = Channel<Unit>(Channel.UNLIMITED)
        var historyRecords: List<JsonValue> = emptyList()
        private val streamIds = java.util.concurrent.ConcurrentHashMap<String, String>()
        // RPC 回调和失败诊断同时读写，诊断必须读取稳定快照。
        val calls = java.util.concurrent.CopyOnWriteArrayList<String>()
        val sentFrames = java.util.concurrent.CopyOnWriteArrayList<String>()
        private val transfers = mutableMapOf<String, MutableList<ByteArray>>()
        fun followCount(thread: String): Int = streamIds.values.count { it == thread }
        suspend fun failStream(thread: String, message: String) {
            val stream = streamIds.entries.single { it.value == thread }.key
            events.emit(RemoteRpcEvent("codex.app.stream.closed", obj(
                "streamId" to stream, "reason" to "failed", "failure" to obj("message" to message),
            )))
        }
        suspend fun frame(method: String, params: JsonValue.JObject, thread: String = native) {
            sentFrames += method
            val fields = params.fields + ("threadId" to JsonValue.JString(thread))
            val subscribed = streamIds.entries.filter { it.value == thread }.map { it.key }
            check(subscribed.isNotEmpty()) { "没有订阅目标会话" }
            subscribed.forEach { stream ->
                events.emit(RemoteRpcEvent("codex.app.frame", obj("streamId" to stream,
                    "frame" to obj("method" to method, "params" to JsonValue.JObject(fields)))))
            }
        }
        override suspend fun invoke(method: String, params: JsonValue.JObject, requestId: String, timeoutMs: Long): JsonValue {
            calls += method + ":" + JsonFields.string(params, "method").orEmpty()
            fun text(value: JsonValue.JObject, name: String) = JsonFields.string(value, name) ?: error("缺少$name")
            when (method) {
                "codex.app.stream.open" -> { streamIds[text(params, "streamId")] = text(params, "threadId"); return obj() }
                "codex.app.stream.close" -> { streamIds.remove(text(params, "streamId")); return obj() }
                "codex.app.transfer.close" -> return obj()
                "codex.app.transfer.open" -> { transfers[text(params, "transferId")] = mutableListOf(); return obj() }
                "codex.app.transfer.chunk" -> { transfers.getValue(text(params, "transferId")) += Base64.getDecoder().decode(text(params, "data")); return obj() }
                "codex.app.transfer.commit" -> {
                    val bytes = transfers.getValue(text(params, "transferId")).fold(byteArrayOf()) { all, part -> all + part }
                    val envelope = JsonFields.obj(Json.parse(bytes.decodeToString())) ?: error("传输包无效")
                    return obj("kind" to "inline", "response" to call(envelope))
                }
            }
            assertEquals("codex.app.call", method)
            return call(params)
        }
        private suspend fun call(envelope: JsonValue.JObject): JsonValue = when (JsonFields.string(envelope, "method")) {
            "project/list" -> obj("data" to listOf(obj("id" to "workspace", "name" to "工作区", "roots" to listOf(obj("path" to "/workspace")))))
            "thread/list" -> obj("data" to listOf(obj("id" to native, "name" to "已有会话标题", "cwd" to "/workspace"),
                obj("id" to "other-thread", "name" to "另一个会话", "cwd" to "/workspace")))
            "thread/start" -> obj("thread" to obj("id" to assistantNative))
            "thread/read", "thread/resume" -> obj("thread" to obj("id" to (JsonFields.string(JsonFields.obj(JsonFields.field(envelope, "params")), "threadId") ?: native)))
            "dsh/sessionHistory" -> {
                historyReads.trySend(Unit)
                obj("cursor" to historyRecords.size, "records" to historyRecords, "hasMore" to false)
            }
            "model/list" -> obj("data" to emptyList<Any>())
            "turn/start" -> CompletableDeferred<JsonValue>().also { prompts.send(it) }.await()
            "turn/steer" -> CompletableDeferred<JsonValue>().also { steers.send(it) }.await()
            else -> obj()
        }
        override suspend fun close() = Unit
    }
}
