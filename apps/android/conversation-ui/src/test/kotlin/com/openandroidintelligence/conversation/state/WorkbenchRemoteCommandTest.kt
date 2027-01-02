package com.openandroidintelligence.conversation.state

import com.openandroidintelligence.conversation.data.remote.CodexSessionCarrier
import com.openandroidintelligence.conversation.data.remote.RemoteConversationRepository
import com.openandroidintelligence.conversation.data.remote.RemoteWorkspace
import com.openandroidintelligence.conversation.model.AttachmentState
import com.openandroidintelligence.conversation.ports.AttachmentContentSource
import com.openandroidintelligence.conversation.ports.ConversationScope
import com.openandroidintelligence.conversation.ports.LocalAttachmentSelection
import com.openandroidintelligence.conversation.remote.AgentEndpoint
import com.openandroidintelligence.conversation.remote.BackendId
import com.openandroidintelligence.conversation.remote.EndpointKey
import com.openandroidintelligence.conversation.remote.RemoteLocalIds
import com.openandroidintelligence.conversation.remote.RemoteServiceOrigin
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcChannel
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcConnectionScope
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcEvent
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcException
import com.openandroidintelligence.gateway.remote.rpc.RemoteDeliveryOutcome
import com.openandroidintelligence.gateway.schema.Json
import com.openandroidintelligence.gateway.schema.JsonFields
import com.openandroidintelligence.gateway.schema.JsonValue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

/** 仅替换电脑通道，核对用户提交后电脑收到的操作及工作台可见结果。 */
@OptIn(ExperimentalCoroutinesApi::class)
class WorkbenchRemoteCommandTest {
    @Test fun 切换空白草稿不会保留上一页的命令弹窗() = runTest {
        withCodexWorkbench { controller, _ ->
            controller.startDraftThread()
            controller.editDraft("/compact unexpected")
            controller.sendDraft()
            runCurrent()
            assertEquals("/compact", controller.commandFeedback.value?.command)
            controller.startDraftThread()
            runCurrent()
            assertEquals(null, controller.commandFeedback.value)
        }
    }

    @Test fun 原会话创建分支结果未知时换线仍应保留核实提醒() = runTest {
        withCodexWorkbench { controller, host ->
            controller.editDraft("/fork")
            controller.sendDraft()
            runCurrent()
            controller.updateRemoteCapabilities(true, true, false, false, false, false, steer = false, reattached = true)
            runCurrent()
            val feedback = controller.commandFeedback.value as? CommandFeedback.Failed
            assertEquals("COMMAND_OUTCOME_UNKNOWN", feedback?.code)
            assertEquals("/fork", controller.state.value.draft)
            assertEquals(listOf("thread/fork" to "first"), host.operations)
        }
    }

    @Test fun 失败命令原稿再次建会话后离页只解锁原来的一份() = runTest {
        val store = WorkbenchLocalFirstTest.MemoryStore(null)
        withCodexWorkbench(persistence = store) { controller, host ->
            host.waitForCreation = CompletableDeferred<Unit>().apply {
                completeExceptionally(RemoteRpcException("NO_ACCESS", RemoteDeliveryOutcome.REJECTED))
            }
            controller.startDraftThread()
            controller.editDraft("/status")
            controller.sendDraft()
            runCurrent()
            val first = requireNotNull(store.checkpoint?.submission)
            val retry = CompletableDeferred<Unit>()
            host.waitForCreation = retry
            controller.sendDraft()
            runCurrent()
            controller.startDraftThread()
            runCurrent()
            val pending = controller.state.value.failedDraftCreations.single()
            assertEquals(first.clientMessageId, pending.clientMessageId)
            assertEquals(true, pending.retrying)
            retry.completeExceptionally(RemoteRpcException("TIMEOUT", RemoteDeliveryOutcome.UNKNOWN))
            runCurrent()
            val failed = controller.state.value.failedDraftCreations.single()
            assertEquals(first.clientMessageId, failed.clientMessageId)
            assertEquals(false, failed.retrying)
            assertEquals(true, failed.restoreOnly)
            assertEquals(true, controller.restoreFailedDraftCreation(failed.clientMessageId))
            runCurrent()
            assertEquals("/status", controller.state.value.draft)
            assertEquals(first.creationClientId, store.checkpoint?.submission?.creationClientId)
        }
    }

    @Test fun 等待命令建会话时切到新草稿并重启仍按原号取回原稿() = runTest {
        val store = WorkbenchLocalFirstTest.MemoryStore(null)
        withCodexWorkbench(persistence = store) { controller, host ->
            host.waitForCreation = CompletableDeferred()
            controller.startDraftThread()
            controller.editDraft("/fork")
            controller.sendDraft()
            runCurrent()
            val id = requireNotNull(store.checkpoint?.pendingConversationCreation?.clientId)
            controller.startDraftThread()
            controller.editDraft("另一个问题")
            runCurrent()
            val checkpoint = requireNotNull(store.checkpoint)
            val original = checkpoint.failedDraftCreations.single()
            assertEquals(id, original.creationClientId)
            assertEquals("/fork", original.submission.text)
            val restored = WorkbenchLocalFirstTest.MemoryStore(checkpoint)
            withCodexWorkbench(persistence = restored, openExisting = false) { restarted, remote ->
                assertEquals("另一个问题", restarted.state.value.draft)
                restarted.editDraft("")
                assertEquals(true, restarted.restoreFailedDraftCreation(original.submission.clientMessageId))
                runCurrent()
                assertEquals("/fork", restarted.state.value.draft)
                assertEquals(id, restored.checkpoint?.submission?.creationClientId)
                assertEquals(emptyList<Any>(), remote.operations)
            }
        }
    }

    @Test fun 新通道不会继承旧连接的命令拒绝提示() = runTest {
        withCodexWorkbench { controller, host ->
            val response = CompletableDeferred<Unit>()
            host.waitForStatus = response
            controller.editDraft("/status")
            controller.sendDraft()
            runCurrent()
            controller.updateRemoteCapabilities(true, true, false, false, false, false, steer = false, reattached = true)
            response.completeExceptionally(RemoteRpcException("METHOD_NOT_ALLOWED", RemoteDeliveryOutcome.REJECTED))
            runCurrent()
            assertEquals("/status", controller.state.value.draft)
            assertEquals(null, controller.commandFeedback.value)
        }
    }

    @Test fun 关闭工作台后已显示的会话内容随之清空() = runTest {
        withCodexWorkbench { controller, _ ->
            controller.editDraft("/status")
            controller.sendDraft()
            runCurrent()
            assertEquals("/status", controller.commandFeedback.value?.command)
            controller.close()
            runCurrent()
            assertEquals(null, controller.commandFeedback.value)
        }
    }

    @Test fun 在线替换连接后旧状态不得在新连接下展示或清空原稿() = runTest {
        withCodexWorkbench { controller, host ->
            val response = CompletableDeferred<Unit>()
            host.waitForStatus = response
            controller.editDraft("/status")
            controller.sendDraft()
            runCurrent()
            controller.updateRemoteCapabilities(true, true, false, false, false, false, steer = false, reattached = true)
            response.complete(Unit)
            runCurrent()
            assertEquals("/status", controller.state.value.draft)
            assertEquals(null, controller.commandFeedback.value)
            assertEquals(listOf("thread/read" to "first"), host.operations)
        }
    }

    @Test fun 新建会话结果未知时离页原稿只能取回编辑不能作为文字重试() = runTest {
        withCodexWorkbench { controller, host ->
            val created = CompletableDeferred<Unit>()
            host.waitForCreation = created
            controller.startDraftThread()
            controller.editDraft("/fork")
            controller.sendDraft()
            runCurrent()
            controller.startDraftThread()
            controller.editDraft("另一份草稿")
            created.completeExceptionally(RemoteRpcException("TIMEOUT", RemoteDeliveryOutcome.UNKNOWN))
            runCurrent()
            assertEquals("另一份草稿", controller.state.value.draft)
            val pending = controller.state.value.failedDraftCreations.single()
            assertEquals("/fork", pending.text)
            controller.retryFailedDraftCreation(pending.clientMessageId)
            runCurrent()
            controller.editDraft("")
            assertEquals(true, controller.restoreFailedDraftCreation(pending.clientMessageId))
            assertEquals("/fork", controller.state.value.draft)
            assertEquals(listOf("thread/start" to null), host.operations)
        }
    }

    @Test fun 首发创建期间离开草稿不执行命令并可在原会话取回() = runTest {
        withCodexWorkbench { controller, host ->
            val created = CompletableDeferred<Unit>()
            host.waitForCreation = created
            controller.startDraftThread()
            controller.editDraft("/status")
            controller.sendDraft()
            runCurrent()
            controller.startDraftThread()
            controller.editDraft("新的输入")
            created.complete(Unit)
            runCurrent()
            assertEquals(listOf("thread/start" to null), host.operations)
            assertEquals("新的输入", controller.state.value.draft)
            assertEquals(null, controller.commandFeedback.value)
            controller.openThread(RemoteLocalIds.encode("created"))
            runCurrent()
            assertEquals("/status", controller.state.value.draft)
        }
    }

    @Test fun 恢复连接及原地替换通道时不必再编辑输入框就能看到新目录() = runTest {
        withCodexWorkbench { controller, host ->
            fun skills() = (controller.state.value.catalog as Loadable.Ready).value.commands
                .map { it.command }.filter { it.startsWith("$") }
            assertEquals(listOf("\$check"), skills())
            controller.setRemoteConversationOnline(false)
            runCurrent()
            assertEquals(Loadable.Idle, controller.state.value.catalog)
            host.skill = "restored"
            controller.setRemoteConversationOnline(true)
            runCurrent()
            assertEquals(listOf("\$restored"), skills())
            host.skill = "replaced"
            controller.updateRemoteCapabilities(true, true, false, false, false, false, steer = false, reattached = true)
            runCurrent()
            assertEquals(listOf("\$replaced"), skills())
            assertEquals(emptyList<Any>(), host.operations)
        }
    }

    @Test fun 电脑明确拒绝操作后立即撤下对应菜单项() = runTest {
        withCodexWorkbench { controller, host ->
            host.rejectStatus = true
            controller.editDraft("/status")
            runCurrent()
            fun names() = (controller.state.value.catalog as Loadable.Ready).value.commands.map { it.command }
            val before = names()
            assertEquals(true, "/status" in before)
            controller.sendDraft()
            runCurrent()
            assertEquals(before - "/status", names())
            assertEquals("METHOD_NOT_ALLOWED", (controller.commandFeedback.value as CommandFeedback.Failed).code)
        }
    }

    @Test fun 参数无效时保留输入且不创建会话() = runTest {
        withCodexWorkbench { controller, host ->
            controller.startDraftThread()
            controller.editDraft("/compact unexpected")
            controller.sendDraft()
            runCurrent()
            assertEquals(emptyList<Any>(), host.operations)
            assertEquals("/compact unexpected", controller.state.value.draft)
            assertEquals("COMMAND_INVALID_ARGUMENT", (controller.commandFeedback.value as CommandFeedback.Failed).code)
        }
    }

    @Test fun 新草稿命令附带文件时先提示不支持并保留原文和文件() = runTest {
        val uploads = AttachmentSubmissionUploads()
        withCodexWorkbench(uploads) { controller, host ->
            controller.startDraftThread()
            uploads.transition("shot", AttachmentState.VERIFIED)
            controller.addAttachment(LocalAttachmentSelection("shot.png", "image/png",
                AttachmentContentSource { byteArrayOf(1).inputStream() }))
            runCurrent()
            controller.editDraft("/status")
            controller.sendDraft()
            runCurrent()
            assertEquals(emptyList<Any>(), host.operations)
            assertEquals("/status", controller.state.value.draft)
            assertEquals("shot.png", controller.state.value.composerAttachments.single().filename)
            assertEquals("COMMAND_ATTACHMENTS_UNSUPPORTED", (controller.commandFeedback.value as CommandFeedback.Failed).code)
        }
    }

    @Test fun 分支创建成功后刷新目录并留在原会话() = runTest {
        withCodexWorkbench { controller, host ->
            host.allowFork = true
            controller.editDraft("/fork")
            controller.sendDraft()
            runCurrent()
            assertEquals(RemoteLocalIds.encode("first"), controller.state.value.activeThreadId)
            val entries = (controller.state.value.threads as? Loadable.Ready)?.value.orEmpty()
            assertEquals(listOf(RemoteLocalIds.encode("forked")), entries.map { it.id.value })
        }
    }

    @Test fun 创建分支回执未知时保留原文并明确提示禁止自动重发() = runTest {
        withCodexWorkbench { controller, host ->
            controller.editDraft("/fork")
            controller.sendDraft()
            runCurrent()
            assertEquals("/fork", controller.state.value.draft)
            controller.retryPendingSubmissions()
            runCurrent()
            assertEquals(listOf("thread/fork" to "first"), host.operations)
            assertEquals("/fork", controller.commandFeedback.value?.command)
            assertEquals("COMMAND_OUTCOME_UNKNOWN", (controller.commandFeedback.value as CommandFeedback.Failed).code)
        }
    }

    @Test fun 恢复窗口内的命令不得排队或在重连时自动执行() = runTest {
        withCodexWorkbench { controller, host ->
            controller.localSendRecoveryClock = { testScheduler.currentTime }
            controller.setRemoteConversationOnline(false, 5_000)
            controller.editDraft("/status")
            controller.sendDraft()
            runCurrent()
            controller.setRemoteConversationOnline(true)
            runCurrent()
            assertEquals(emptyList<Any>(), host.operations)
            assertEquals("/status", controller.state.value.draft)
        }
    }

    @Test fun 同一命令连点不重发且迟到回执不清空随后编辑的文字() = runTest {
        withCodexWorkbench { controller, host ->
            val paused = CompletableDeferred<Unit>()
            host.waitForStatus = paused
            controller.editDraft("/status")
            controller.sendDraft()
            controller.sendDraft()
            runCurrent()
            controller.editDraft("下一条消息")
            paused.complete(Unit)
            runCurrent()
            assertEquals(listOf("thread/read" to "first"), host.operations)
            assertEquals("下一条消息", controller.state.value.draft)
        }
    }

    @Test fun 手输命令交给当前会话执行且没有模型消息() = runTest {
        withCodexWorkbench { controller, host ->
            controller.editDraft("/status")
            controller.sendDraft()
            runCurrent()
            assertEquals(listOf("thread/read" to "first"), host.operations)
            assertEquals("", controller.state.value.draft)
            assertEquals(Loadable.Empty, controller.state.value.timeline)
        }
    }

    @Test fun 新草稿点选只填入并在发送后使用自己的会话() = runTest {
        withCodexWorkbench { controller, host ->
            controller.startDraftThread()
            controller.editDraft("/sta")
            controller.selectCommand("/status")
            runCurrent()
            assertEquals("/status ", controller.state.value.draft)
            assertEquals(emptyList<Any>(), host.operations)
            controller.sendDraft()
            runCurrent()
            assertEquals(listOf("thread/start" to null, "thread/read" to "created"), host.operations)
            assertEquals(RemoteLocalIds.encode("created"), controller.state.value.activeThreadId)
            assertEquals("", controller.state.value.draft)
        }
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
internal suspend fun TestScope.withCodexWorkbench(
    uploads: AttachmentSubmissionUploads? = null,
    persistence: WorkbenchPersistence? = null,
    openExisting: Boolean = true,
    test: suspend (WorkbenchController, CommandWorkbenchHost) -> Unit,
) {
    val host = CommandWorkbenchHost()
    val key = EndpointKey(RemoteServiceOrigin.fromCanonicalOrigin(host.scope.origin),
        "account", "host", BackendId("codex"), "work")
    val workspace = RemoteWorkspace(AgentEndpoint(key, "work"), "/work")
    var active: String? = null
    val repo = RemoteConversationRepository(CodexSessionCarrier(host), workspace, backgroundScope, { active })
    val controller = WorkbenchController(workbenchTestScope(), repo, repo.commandCatalog,
        { ConversationScope("profile", "gateway", "account", "install") },
        persistence = persistence, persistenceDispatcher = StandardTestDispatcher(testScheduler),
        attachmentCoordinator = uploads,
        onActiveThreadChanged = { active = it }, authoritativeMessageIds = true, lazyDraftCreation = true,
        replyTimeouts = WorkbenchController.ReplyTimeouts(enabled = false))
    try {
        runCurrent()
        if (openExisting) {
            controller.openThread(RemoteLocalIds.encode("first"))
            controller.state.first { it.activeThreadId != null && it.timeline == Loadable.Empty }
            host.operations.clear()
        }
        test(controller, host)
    } finally {
        controller.close()
        repo.close()
    }
}

internal class CommandWorkbenchHost : RemoteRpcChannel {
    override val scope = RemoteRpcConnectionScope("https://remote.example", "account", "host", "client", "connection", 1)
    override val capabilities = setOf("codex.appserver.v1", "codex.commands.v1")
    override val events = MutableSharedFlow<RemoteRpcEvent>()
    val operations = mutableListOf<Pair<String, String?>>()
    var skill = "check"
    var truncated = false
    var waitForCreation: CompletableDeferred<Unit>? = null
    var waitForStatus: CompletableDeferred<Unit>? = null
    var rejectStatus = false
    var allowFork = false
    private var forked = false

    override suspend fun invoke(method: String, params: JsonValue.JObject, requestId: String, timeoutMs: Long): JsonValue =
        when (method) {
            "codex.app.stream.open", "codex.app.stream.close", "codex.app.transfer.open",
            "codex.app.transfer.chunk", "codex.app.transfer.close" -> obj()
            "codex.app.transfer.commit" -> obj("kind" to "inline", "response" to obj(
                "cursor" to 0, "records" to emptyList<Any>(), "hasMore" to false))
            "codex.app.call" -> call(params)
            else -> error("未预期的电脑请求 $method")
        }

    private suspend fun call(params: JsonValue.JObject): JsonValue {
        val action = requireNotNull(JsonFields.string(params, "method"))
        val args = JsonFields.obj(JsonFields.field(params, "params"))
        val thread = JsonFields.string(args, "threadId")
        if (action !in setOf("dsh/skills", "thread/list")) operations += action to thread
        return when (action) {
            "dsh/skills" -> obj("names" to skill.lines(), "truncated" to truncated)
            "thread/list" -> listThreads(JsonFields.bool(args, "archived") == true)
            "thread/start" -> {
                waitForCreation?.await()
                obj("thread" to obj("id" to "created", "cwd" to "/work"))
            }
            "thread/fork" -> forkThread()
            "thread/read", "thread/resume" -> readThread(requireNotNull(thread), action == "thread/read")
            "turn/start" -> obj("turn" to obj("id" to "turn", "status" to "inProgress"))
            else -> error("未预期的电脑请求 $action")
        }
    }

    private fun listThreads(archived: Boolean): JsonValue {
        val entries = if (forked && !archived) listOf(obj("id" to "forked", "cwd" to "/work")) else emptyList()
        return obj("data" to entries)
    }

    private fun forkThread(): JsonValue {
        if (!allowFork) throw RemoteRpcException("TIMEOUT", RemoteDeliveryOutcome.UNKNOWN)
        forked = true
        return obj("thread" to obj("id" to "forked", "cwd" to "/work"))
    }

    private suspend fun readThread(thread: String, status: Boolean): JsonValue {
        if (status) {
            if (rejectStatus) throw RemoteRpcException("METHOD_NOT_ALLOWED", RemoteDeliveryOutcome.REJECTED)
            waitForStatus?.await()
        }
        return obj("thread" to obj("id" to thread, "status" to obj("type" to "idle"), "model" to "test-model"))
    }

    private fun obj(vararg fields: Pair<String, Any>) = Json.of(mapOf(*fields)) as JsonValue.JObject
    override suspend fun close() = Unit
}
