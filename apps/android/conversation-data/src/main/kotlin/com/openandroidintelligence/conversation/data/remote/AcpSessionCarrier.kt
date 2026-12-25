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
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.updateAndGet
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

private const val ACP_SELECT_PERMISSION = "dsh/selectPermission"
private const val ACP_SESSION_LIST_MAX = 100
private const val ACP_SESSION_OFFSET_MAX = 100_000
private val unavailableAcpMethods = setOf("METHOD_NOT_ALLOWED", "METHOD_NOT_FOUND")
private val unsupportedAcpPermission = SessionPermissionState(supported = false)

/** 各 ACP 后端直接走 agent.acp.*，后端标识不会因统一界面而丢失。 */
class AcpSessionCarrier(override val channel: RemoteRpcChannel, override val backend: String) : RemoteSessionCarrier {
    /** 每个 RemoteRuntime 持有一个实例，让相同认证身份的连接代次共享 Antigravity 回执。 */
    class Factory {
        @Volatile private var antigravityHistories = AcpAntigravityHistory.Registry()

        fun create(channel: RemoteRpcChannel, backend: String): AcpSessionCarrier =
            AcpSessionCarrier(channel, backend).also { carrier ->
                if (backend == "antigravity") {
                    carrier.antigravityHistory = antigravityHistories.forConnection(channel.scope)
                }
            }

        /** 显式退出时隔离旧载体。它们的迟到回执只会写入此前绑定的映射。 */
        fun clear() {
            antigravityHistories = AcpAntigravityHistory.Registry()
        }
    }

    private val wire = RemoteCarrierWire(channel, "agent.acp")
    private var antigravityHistory = if (backend == "antigravity") AcpAntigravityHistory() else null
    private class SessionPreparation {
        val mutex = Mutex()
        private val revision = AtomicLong()
        @Volatile private var loadedRevision = -1L

        fun invalidate() { revision.incrementAndGet() }
        fun created() { loadedRevision = revision.get() }

        suspend fun ensureLoaded(load: suspend () -> Unit) = mutex.withLock {
            val requested = revision.get()
            if (loadedRevision != requested) {
                load()
                // 加载期间若订阅结束，旧响应不能替代新订阅的首次加载。
                loadedRevision = requested
            }
        }
    }
    private data class NegotiatedMethods(val loadSession: Boolean, val selectPermission: Boolean)
    private data class PermissionPreset(val value: String, val order: Long)
    private data class PermissionEvidence(
        val methods: NegotiatedMethods? = null,
        val methodRejected: Boolean = false,
        val sessions: Map<String, PermissionPreset> = emptyMap(),
    )

    private val sessionPreparations = ConcurrentHashMap<String, SessionPreparation>()
    private val capabilityMutex = Mutex()
    private val permissionOrder = AtomicLong()
    // 同一个快照保存会话证据和永久拒绝标记，防止迟到的响应恢复权限入口。
    private val permissionEvidence = MutableStateFlow(PermissionEvidence())

    private val baseCapabilities: Set<SessionCapability> = buildSet {
        if ("agent.acp.v1" in channel.capabilities && "agent.acp.$backend.v1" in channel.capabilities) {
            addAll(setOf(SessionCapability.LIST, SessionCapability.HISTORY, SessionCapability.CREATE,
                SessionCapability.SEND, SessionCapability.STREAM, SessionCapability.CANCEL, SessionCapability.APPROVAL,
                SessionCapability.MODEL_SELECTION, SessionCapability.EFFORT_SELECTION, SessionCapability.SESSION_TASKS))
            if (backend == "opencode" && "agent.acp.opencode.archive.v1" in channel.capabilities) add(SessionCapability.ARCHIVE)
        }
    }
    override val capabilities: Set<SessionCapability>
        get() = if (permissionEvidence.value.canSelectPermission()) {
            baseCapabilities + SessionCapability.PERMISSION_PRESETS
        } else baseCapabilities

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
        return RemoteSessionPage(result.requiredArray("items").map(::sessionRow))
    }

    /** 历史预取按固定 Host 支持的最大目录范围读取会话。 */
    internal suspend fun prefetchSessions(workspace: RemoteWorkspace): List<RemoteSessionRow> =
        workspaceSessionList(workspace, ACP_SESSION_LIST_MAX).rowsFor(workspace).map(::sessionRow)

    internal suspend fun prefetchDirectoryPage(workspace: RemoteWorkspace, cursor: String?, limit: Int): RemoteSessionPage {
        val offset = if (cursor == null) 0 else cursor.toIntOrNull()?.takeIf { it in 0..ACP_SESSION_OFFSET_MAX }
            ?: throw RemoteSessionException("CURSOR_EXPIRED")
        val result = workspaceSessionList(workspace, limit, offset)
        val next = (offset + limit).takeIf { it <= ACP_SESSION_OFFSET_MAX && result.flag("hasMore") == true }
        return RemoteSessionPage(result.rowsFor(workspace).map(::sessionRow), next?.toString())
    }

    private suspend fun workspaceSessionList(workspace: RemoteWorkspace, limit: Int, offset: Int? = null): JsonValue {
        requireWorkspaceConnection(workspace)
        check(workspace.path.isNotBlank() && workspace.endpoint.key.workspaceId == workspace.path) { "REMOTE_WORKSPACE_MISMATCH" }
        val args = obj("path" to workspace.path, "backend" to backend, "limit" to limit, "prewarm" to false)
        val params = offset?.let { JsonValue.JObject(args.fields + obj("offset" to it).fields) } ?: args
        return call("dsh/sessionList", params)
    }

    private fun JsonValue.rowsFor(workspace: RemoteWorkspace): List<JsonValue> = requiredArray("items").filter { row ->
        // 有些后端由 Host 按请求路径筛选，不返回 cwd。有该字段时应与工作区一致。
        (row.at("cwd") ?: JsonValue.JString(workspace.path)) == JsonValue.JString(workspace.path)
    }

    private fun sessionRow(row: JsonValue): RemoteSessionRow = RemoteSessionRow(
        row.requiredText("conversationId"), ContextInjectionFilter.sanitizeTitleText(row.text("title")),
        millis(row, "createdAt"), millis(row, "updatedAt"), row.flag("archived") == true,
    )

    override suspend fun create(workspace: RemoteWorkspace): RemoteSessionRow {
        requireWorkspaceConnection(workspace)
        val result = call("session/new", obj("cwd" to workspace.path, "backend" to backend, "mcpServers" to emptyList<Any>()))
        val sessionId = result.requiredText("sessionId")
        sessionPreparations.computeIfAbsent(sessionId) { SessionPreparation() }.created()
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
        val readOrder = permissionOrder.incrementAndGet()
        val result = call("dsh/sessionHistory", obj("sessionId" to sessionId, "backend" to backend), transfer = true)
        val records = result.requiredArray("events")
        if (antigravityHistory != null || backend == "pi") {
            GatewayLog.protocolEvidence("acp.history.received", mapOf("backend" to backend, "eventCount" to records.size))
        }
        val history = antigravityHistory?.page(sessionId, records) ?: RemoteHistoryPage(
            if (backend == "pi") records.withPiHistorySources(sessionId) else records,
            activityKnown = false,
            origin = RemoteHistoryOrigin.ACP_SESSION_HISTORY,
        )
        result.nonBlankText("permissionPreset")?.let { recordPermissionPreset(sessionId, it, readOrder) }
        return history.copy(windowActivity = result.flag("running"))
    }

    override suspend fun readQuickControlSnapshot(sessionId: String): SessionQuickControlSnapshot =
        SessionQuickControlSnapshot(permission = readPermissionState(sessionId))

    private suspend fun readPermissionState(sessionId: String): SessionPermissionState {
        if (baseCapabilities.isEmpty()) return unsupportedAcpPermission
        negotiateMethods()
        return permissionEvidence.value.permissionFor(sessionId)
    }

    override fun observeQuickControl(sessionId: String): Flow<RemoteQuickControlUpdate> = permissionEvidence
        .map { RemoteQuickControlUpdate.PermissionUpdated(it.permissionFor(sessionId)) }
        .distinctUntilChanged()

    override suspend fun selectPermissionPreset(sessionId: String, preset: String): SessionPermissionState {
        if (!readPermissionState(sessionId).supported) return unsupportedAcpPermission
        val result = try {
            call(ACP_SELECT_PERMISSION, obj("sessionId" to sessionId, "backend" to backend, "preset" to preset))
        } catch (failure: RemoteRpcException) {
            if (!failure.isUnavailableAcpMethod()) throw failure
            return disablePermissionPresets()
        } catch (failure: RemoteSessionException) {
            if (!failure.isUnavailableAcpMethod()) throw failure
            return disablePermissionPresets()
        }
        val confirmed = result.nonBlankText("preset") ?: preset
        return recordPermissionPreset(sessionId, confirmed, permissionOrder.incrementAndGet()).permissionFor(sessionId)
    }

    private fun disablePermissionPresets(): SessionPermissionState {
        permissionEvidence.update { it.copy(methodRejected = true, sessions = emptyMap()) }
        return unsupportedAcpPermission
    }

    private fun PermissionEvidence.canSelectPermission(): Boolean =
        baseCapabilities.isNotEmpty() && methods?.selectPermission == true && !methodRejected

    private fun PermissionEvidence.permissionFor(sessionId: String): SessionPermissionState =
        if (canSelectPermission()) standardPermissionState(sessions[sessionId]?.value) else unsupportedAcpPermission

    private fun recordPermissionPreset(sessionId: String, preset: String, order: Long): PermissionEvidence =
        permissionEvidence.updateAndGet { current ->
            val previous = current.sessions[sessionId]
            if (current.methodRejected || (previous != null && previous.order >= order)) current
            else current.copy(sessions = current.sessions + (sessionId to PermissionPreset(preset, order)))
        }

    override fun follow(sessionId: String): Flow<JsonValue> = wire.stream(
        { id -> obj("streamId" to id, "sessionId" to sessionId) }, acceptsSessionId = sessionId)
        .onCompletion { sessionPreparations[sessionId]?.invalidate() }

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
                    remoteOperation {
                        val baseline = rpc.invoke("attention.follow", obj("enabled" to true), timeoutMs = 5_000)
                        val initial = baseline.number("revision") ?: return@withLock
                        onReady()
                        collectRemovals(events, initial) { send(it) }
                    }.onFailure {
                        GatewayLog.protocolEvidence("question.attention", mapOf("code" to "QUESTION_ATTENTION_UNAVAILABLE"))
                    }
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

    private suspend fun collectRemovals(
        events: Channel<JsonValue>, initial: Long, publish: suspend (RemoteQuestionUpdate.Ended) -> Unit,
    ) {
        var revision = initial
        for (event in events) {
            val next = event.number("revision") ?: continue
            if (next < revision) continue
            revision = next
            cursorQuestionRemoval(event)?.let { publish(it) }
        }
    }

    override val promptPreparation: suspend (String) -> Unit = ::preparePrompt

    /** 历史由独立读取器提供，发送前要确认当前 ACP 进程也加载过此会话。 */
    private suspend fun preparePrompt(sessionId: String) {
        val preparation = sessionPreparations.computeIfAbsent(sessionId) { SessionPreparation() }
        preparation.ensureLoaded {
            if (!negotiateMethods().loadSession) return@ensureLoaded
            val result = call("session/load", obj("sessionId" to sessionId, "backend" to backend)).objectValue()
            val returnedId = result.at("sessionId")
            if (returnedId != null && returnedId != JsonValue.JNull && returnedId != JsonValue.JString(sessionId)) {
                throw RemoteSessionException("ACP_INVALID_SESSION")
            }
        }
    }

    private suspend fun negotiateMethods(): NegotiatedMethods = capabilityMutex.withLock {
        permissionEvidence.value.methods?.let { return@withLock it }
        val capabilities = readInitializeCapabilities()
        val methods = capabilities?.array("methods")?.mapNotNull(JsonValue::stringValue)?.toSet()
        // 老 Host 只声明 loadSession 时仍可加载会话；权限切换须有方法声明。
        val negotiated = NegotiatedMethods(
            loadSession = capabilities?.flag("loadSession") == true && (methods == null || "session/load" in methods),
            selectPermission = methods?.contains(ACP_SELECT_PERMISSION) == true,
        )
        permissionEvidence.update { it.copy(methods = negotiated) }
        negotiated
    }

    private suspend fun readInitializeCapabilities(): JsonValue? = try {
        call("initialize", obj("protocolVersion" to 1, "backend" to backend)).at("capabilities")
    } catch (failure: RemoteRpcException) {
        if (!failure.isUnavailableAcpMethod()) throw failure
        null
    } catch (failure: RemoteSessionException) {
        if (!failure.isUnavailableAcpMethod()) throw failure
        null
    }

    private fun RemoteRpcException.isUnavailableAcpMethod(): Boolean =
        code in unavailableAcpMethods || diagnostic?.wireCode in unavailableAcpMethods

    private fun RemoteSessionException.isUnavailableAcpMethod(): Boolean =
        code in unavailableAcpMethods || failure?.code in unavailableAcpMethods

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
            decodeAnnouncement(params, event.data)
        }
    }

    private fun decodeAnnouncement(params: JsonValue, data: JsonValue): RemoteCommandAnnouncement? {
        val sessionId = params.text("sessionId")?.takeIf { it.isNotEmpty() } ?: return null
        val streamId = data.text("streamId")?.takeIf { it.isNotEmpty() } ?: return null
        // 显式订阅 ID 不携带会话标识，公告以帧内的会话为准。
        if (streamId.startsWith("session:") && streamId != "session:$sessionId") return null
        return decodeCommands(params, sessionId)
    }

    private fun decodeCommands(params: JsonValue, sessionId: String): RemoteCommandAnnouncement? {
        val update = params.at("update") ?: return null
        if (update.text("sessionUpdate") != "available_commands_update") return null
        return try {
            RemoteCommandAnnouncement(sessionId, RemoteCommandCatalog.decode(update))
        } catch (cause: RemoteSessionException) {
            GatewayLog.protocolEvidence("command.catalog", mapOf("code" to cause.code))
            null
        }
    }

    override suspend fun prompt(sessionId: String, requestId: String, content: List<JsonValue>, model: RemoteModelSelection?): JsonValue =
        sendPrompt(sessionId, requestId, content)

    override suspend fun dispatchPrompt(
        sessionId: String, requestId: String, content: List<JsonValue>, model: RemoteModelSelection?,
        beforeDispatch: suspend () -> Unit,
    ): JsonValue = sendPrompt(sessionId, requestId, content, beforeDispatch)

    private suspend fun sendPrompt(
        sessionId: String, requestId: String, content: List<JsonValue>, beforeDispatch: (suspend () -> Unit)? = null,
    ): JsonValue {
        validateAcpPrompt(content)
        if (requestId.isBlank() || requestId.length > 128 || requestId.any { it in "\r\n\u0000" }) {
            throw unsentPromptError("INVALID_MESSAGE")
        }
        val meta = obj("openandroidintelligence/clientRequestId" to requestId)
        val params = obj("sessionId" to sessionId, "backend" to backend, "prompt" to content, "_meta" to meta)
        val transfer = content.any { it.text("type") == "image" }
        val result = call("session/prompt", params, transfer, beforeDispatch)
        if (result.flag("accepted") == true || result.flag("accepted") == null && result.nonBlankText("stopReason") != null) {
            antigravityHistory?.recordAcceptedPrompt(sessionId)
        }
        return result
    }

    // 宿主按会话绑定选择后端，固定协议的停止参数只接收原生会话 ID。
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
