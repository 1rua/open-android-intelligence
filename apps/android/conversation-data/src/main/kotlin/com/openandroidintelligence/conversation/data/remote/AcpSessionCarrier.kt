package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.conversation.ports.PageRequest
import com.openandroidintelligence.conversation.remote.*
import com.openandroidintelligence.conversation.sanitizer.ContextInjectionFilter
import com.openandroidintelligence.gateway.diagnostics.GatewayLog
import com.openandroidintelligence.gateway.remote.question.CursorQuestionAdapter
import com.openandroidintelligence.gateway.remote.question.RemoteQuestionUpdate
import com.openandroidintelligence.gateway.remote.question.cursorQuestionRemoval
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcChannel
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcException
import com.openandroidintelligence.gateway.schema.JsonValue
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** 各 ACP 后端直接走 agent.acp.*，后端标识不会因统一界面而丢失。 */
class AcpSessionCarrier(override val channel: RemoteRpcChannel, override val backend: String) : RemoteSessionCarrier {
    private val wire = RemoteCarrierWire(channel, "agent.acp")
    private class SessionPreparation(var loaded: Boolean = false) {
        val mutex = Mutex()
    }
    private val sessionPreparations = ConcurrentHashMap<String, SessionPreparation>()
    private val loadCapabilityMutex = Mutex()
    private var loadSessionSupported: Boolean? = null
    override val capabilities: Set<SessionCapability> = buildSet {
        if ("agent.acp.v1" in channel.capabilities && "agent.acp.$backend.v1" in channel.capabilities) {
            addAll(setOf(SessionCapability.LIST, SessionCapability.HISTORY, SessionCapability.CREATE,
                SessionCapability.SEND, SessionCapability.STREAM, SessionCapability.CANCEL, SessionCapability.APPROVAL,
                SessionCapability.MODEL_SELECTION, SessionCapability.EFFORT_SELECTION))
            if (backend == "opencode" && "agent.acp.opencode.archive.v1" in channel.capabilities) add(SessionCapability.ARCHIVE)
        }
    }
    private suspend fun call(
        method: String, params: JsonValue.JObject, transfer: Boolean = false, beforeDispatch: (suspend () -> Unit)? = null,
    ): JsonValue {
        val timeout = when (method) {
            "session/prompt" -> 10 * 60_000L
            "session/load", "dsh/sessionHistory" -> 150_000L
            else -> 30_000L
        }
        return wire.call(obj("method" to method, "params" to params), transfer, timeout, beforeDispatch)
    }

    override suspend fun workspaces(): List<RemoteWorkspace> {
        val entries = call("dsh/workspaceList", obj("backend" to backend)).listValue()
        if (backend == "hermes" && entries.isEmpty()) {
            // 首次使用时没有会话目录，请 Host 解析并确认默认工作目录。
            val directory = call("dsh/directoryList", obj("path" to "."))
            return listOf(workspaceFrom(directory))
        }
        return entries.map(::workspaceFrom)
    }

    private fun workspaceFrom(row: JsonValue): RemoteWorkspace {
        val path = row.requiredText("path")
        val key = EndpointKey(RemoteServiceOrigin.fromCanonicalOrigin(channel.scope.origin), channel.scope.accountId,
            channel.scope.hostDeviceId, BackendId(backend), path)
        return RemoteWorkspace(AgentEndpoint(key, row.text("title") ?: path, EndpointAvailability.AVAILABLE), path)
    }

    override suspend fun sessions(workspace: RemoteWorkspace, page: PageRequest): RemoteSessionPage {
        if (page.cursor != null) throw RemoteSessionException("CURSOR_EXPIRED")
        val result = call("dsh/sessionList", obj("path" to workspace.path, "backend" to backend))
        return RemoteSessionPage(result.requiredArray("items").map { row ->
            RemoteSessionRow(row.requiredText("conversationId"), ContextInjectionFilter.sanitizeTitleText(row.text("title")),
                millis(row, "createdAt"), millis(row, "updatedAt"), row.flag("archived") == true)
        })
    }

    override suspend fun create(workspace: RemoteWorkspace): RemoteSessionRow {
        requireWorkspaceConnection(workspace)
        val result = call("session/new", obj("cwd" to workspace.path, "backend" to backend, "mcpServers" to emptyList<Any>()))
        val sessionId = result.requiredText("sessionId")
        sessionPreparations[sessionId] = SessionPreparation(loaded = true)
        return RemoteSessionRow(sessionId, "", 0, 0)
    }

    private fun requireWorkspaceConnection(workspace: RemoteWorkspace) {
        val connection = channel.scope
        val key = workspace.endpoint.key
        check(key.origin.value == connection.origin && key.accountId == connection.accountId &&
            key.hostId == connection.hostDeviceId && key.backendId.value == backend) { "REMOTE_WORKSPACE_MISMATCH" }
    }

    override suspend fun history(sessionId: String, page: PageRequest): RemoteHistoryPage {
        if (page.cursor != null) throw RemoteSessionException("CURSOR_EXPIRED")
        val result = call("dsh/sessionHistory", obj("sessionId" to sessionId, "backend" to backend), transfer = true)
        val records = result.requiredArray("events")
        return RemoteHistoryPage(
            if (backend == "pi") records.withPiHistorySources(sessionId) else records,
            activityKnown = false,
            origin = RemoteHistoryOrigin.ACP_SESSION_HISTORY,
        )
    }

    override fun follow(sessionId: String): Flow<JsonValue> = wire.stream(
        { id -> obj("streamId" to id, "sessionId" to sessionId) }, acceptsSessionId = sessionId)
        .onCompletion { sessionPreparations.remove(sessionId) }

    override val supportsAgentQuestions: Boolean get() = backend == "cursor" &&
        "agent.acp.v1" in channel.capabilities && "agent.acp.cursor.v1" in channel.capabilities

    override fun followWithApprovalSource(sessionId: String, questionControls: Flow<JsonValue>?): Flow<RemoteFollowFrame> {
        if (!supportsAgentQuestions) return super.followWithApprovalSource(sessionId, questionControls)
        return flow {
            val approvalSource = RemoteApprovalSource { handle, allow -> respond(sessionId, handle, allow) }
            val questions = CursorQuestionAdapter(sessionId, channel)
            try {
                follow(sessionId).collect { frame ->
                    val question = questions.acceptLive(frame)
                    if (question != null) emit(RemoteFollowFrame(JsonValue.JNull, questionUpdate = question))
                    else emit(RemoteFollowFrame(frame, approvalSource))
                }
            } finally {
                approvalSource.close()
            }
        }
    }

    override fun questionRemovals(onReady: () -> Unit): Flow<RemoteQuestionUpdate.Ended>? {
        if (!supportsAgentQuestions || "attention.inbox.v1" !in channel.capabilities) return null
        val rpc = channel
        return channelFlow {
            questionConnectionLocks(rpc).cursorAttention.withLock {
                val events = Channel<JsonValue>(Channel.BUFFERED)
                val listener = launch(start = CoroutineStart.UNDISPATCHED) {
                    try {
                        rpc.events.collect { event ->
                            if (event.event == "attention.follow.event") events.send(event.data)
                        }
                    } finally {
                        events.close()
                    }
                }
                try {
                    val baseline = rpc.invoke("attention.follow", obj("enabled" to true), timeoutMs = 5_000)
                    var revision = baseline.number("revision") ?: return@withLock
                    onReady()
                    for (event in events) {
                        val next = event.number("revision") ?: continue
                        if (next < revision) continue
                        revision = next
                        cursorQuestionRemoval(event)?.let { send(it) }
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    GatewayLog.protocolEvidence("question.attention", mapOf("code" to "QUESTION_ATTENTION_UNAVAILABLE"))
                } finally {
                    onReady()
                    listener.cancel()
                    withContext(NonCancellable) {
                        runCatching { rpc.invoke("attention.unfollow", obj(), timeoutMs = 5_000) }
                    }
                }
            }
        }
    }

    override val promptPreparation: suspend (String) -> Unit = ::preparePrompt

    /** 历史由独立读取器提供，发送前要确认当前 ACP 进程也加载过此会话。 */
    private suspend fun preparePrompt(sessionId: String) {
        val preparation = sessionPreparations.computeIfAbsent(sessionId) { SessionPreparation() }
        preparation.mutex.withLock {
            if (preparation.loaded || !canLoadSession()) return
            val result = call("session/load", obj("sessionId" to sessionId, "backend" to backend)).objectValue()
            val returnedId = result.at("sessionId")
            if (returnedId != null && returnedId != JsonValue.JString(sessionId)) {
                throw RemoteSessionException("ACP_INVALID_SESSION")
            }
            preparation.loaded = true
        }
    }

    private suspend fun canLoadSession(): Boolean = loadCapabilityMutex.withLock {
        loadSessionSupported?.let { return@withLock it }
        val capabilities = try {
            call("initialize", obj("protocolVersion" to 1, "backend" to backend)).at("capabilities")
        } catch (failure: RemoteRpcException) {
            if (failure.code !in setOf("METHOD_NOT_ALLOWED", "METHOD_NOT_FOUND")) throw failure
            null
        }
        val methods = capabilities?.array("methods")
        val supported = capabilities?.flag("loadSession") == true &&
            (methods == null || methods.any { it.stringValue() == "session/load" })
        loadSessionSupported = supported
        supported
    }

    override fun commandAnnouncements(workspace: RemoteWorkspace): Flow<RemoteCommandAnnouncement> {
        requireWorkspaceConnection(workspace)
        return channel.events.catch { cause ->
            // 创建和订阅各自保留连接错误及原有的送达状态。
            if (cause !is RemoteRpcException) throw cause
        }.mapNotNull { event ->
            if (event.event != "agent.acp.frame") return@mapNotNull null
            val frame = event.data.at("frame") ?: return@mapNotNull null
            if (frame.text("method") != "session/update") return@mapNotNull null
            val params = frame.at("params") ?: return@mapNotNull null
            val sessionId = params.text("sessionId")?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
            val streamId = event.data.text("streamId")?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
            // 显式订阅 ID 不携带会话标识，公告以帧内的会话为准。
            if (streamId.startsWith("session:") && streamId != "session:$sessionId") return@mapNotNull null
            val update = params.at("update") ?: return@mapNotNull null
            if (update.text("sessionUpdate") != "available_commands_update") return@mapNotNull null
            try {
                RemoteCommandAnnouncement(sessionId, RemoteCommandCatalog.decode(update))
            } catch (cause: RemoteSessionException) {
                GatewayLog.protocolEvidence("command.catalog", mapOf("code" to cause.code))
                null
            }
        }
    }

    override suspend fun prompt(sessionId: String, requestId: String, content: List<JsonValue>, model: RemoteModelSelection?): JsonValue =
        sendPrompt(sessionId, content)

    override suspend fun dispatchPrompt(
        sessionId: String, requestId: String, content: List<JsonValue>, model: RemoteModelSelection?,
        beforeDispatch: suspend () -> Unit,
    ): JsonValue = sendPrompt(sessionId, content, beforeDispatch)

    private suspend fun sendPrompt(sessionId: String, content: List<JsonValue>, beforeDispatch: (suspend () -> Unit)? = null): JsonValue =
        call("session/prompt", obj("sessionId" to sessionId, "backend" to backend, "prompt" to content),
            transfer = content.any { it.text("type") == "image" }, beforeDispatch = beforeDispatch)

    override suspend fun interrupt(sessionId: String, generationId: String): JsonValue =
        call("session/cancel", obj("sessionId" to sessionId))

    override suspend fun respond(sessionId: String, handle: String, allow: Boolean): JsonValue =
        channel.invoke("agent.acp.respond", obj("requestHandle" to handle,
            "decision" to if (allow) "allow-once" else "reject-once"))

    override suspend fun models(sessionId: String): RemoteModelCatalog =
        parseModelCatalog(call("dsh/sessionModels", obj("sessionId" to sessionId, "backend" to backend)))

    override suspend fun selectModel(sessionId: String, selection: RemoteModelSelection): RemoteModelSelection {
        require(selection.key.providerId == backend) { "ACP_MODEL_PROVIDER_MISMATCH" }
        val params = obj(*(listOf("sessionId" to sessionId, "backend" to backend, "model" to selection.key.modelId) +
            listOfNotNull(selection.effortId?.let { "reasoningEffort" to it })).toTypedArray())
        val result = call("dsh/selectModel", params)
        return parseSelection(result.at("selected") ?: throw RemoteSessionException("REMOTE_MODEL_NOT_CONFIRMED"))
    }

    override suspend fun archive(sessionId: String, archived: Boolean) {
        if (!archived || SessionCapability.ARCHIVE !in capabilities) throw RemoteSessionException("ARCHIVE_UNSUPPORTED")
        val result = call("dsh/sessionArchive", obj("sessionId" to sessionId, "backend" to backend))
        if (result.text("sessionId") != sessionId || result.flag("archived") != true) throw RemoteSessionException("REMOTE_ARCHIVE_NOT_CONFIRMED")
    }
}
