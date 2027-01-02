package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.conversation.ports.AgentCommandCatalog
import com.openandroidintelligence.conversation.ports.PageRequest
import com.openandroidintelligence.conversation.remote.*
import com.openandroidintelligence.conversation.sanitizer.ContextInjectionFilter
import com.openandroidintelligence.gateway.diagnostics.GatewayLog
import com.openandroidintelligence.gateway.remote.question.AcpQuestionAdapter
import com.openandroidintelligence.gateway.remote.question.RemoteQuestionUpdate
import com.openandroidintelligence.gateway.remote.question.acpQuestionRemoval
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcChannel
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcException
import com.openandroidintelligence.gateway.schema.JsonValue
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

private const val ACP_SESSION_TOOLS = "agent.acp.session.tools.v1"
internal const val ACP_SESSION_COMMANDS = "dsh/sessionCommands"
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
    private val sessionPreparations = ConcurrentHashMap<String, AcpSessionPreparation>()
    private val commandCatalogs = ConcurrentHashMap<String, AcpCommandCatalog>()
    private val capabilityMutex = Mutex()
    private val permissions = AcpModeControl(backend) { method, params -> call(method, params) }

    private val baseCapabilities: Set<SessionCapability> = buildSet {
        if ("agent.acp.v1" in channel.capabilities && "agent.acp.$backend.v1" in channel.capabilities) {
            addAll(setOf(SessionCapability.LIST, SessionCapability.HISTORY, SessionCapability.CREATE,
                SessionCapability.SEND, SessionCapability.STREAM, SessionCapability.CANCEL, SessionCapability.APPROVAL,
                SessionCapability.MODEL_SELECTION, SessionCapability.EFFORT_SELECTION, SessionCapability.SESSION_TASKS))
            addAll(setOf(SessionCapability.AGENT_QUESTIONS, SessionCapability.COMMANDS,
                SessionCapability.SLASH_COMMANDS, SessionCapability.SKILL_COMMANDS))
            if (ACP_SESSION_TOOLS in channel.capabilities) add(SessionCapability.RENAME)
            if (backend == "opencode" && "agent.acp.opencode.archive.v1" in channel.capabilities) add(SessionCapability.ARCHIVE)
        }
    }
    override val requiresSessionForDraftOptions = true
    override val capabilities: Set<SessionCapability> get() = permissions.capabilities(baseCapabilities)
    internal fun restoreDraftPermission(id: String, state: SessionPermissionState) = permissions.restoreDraft(id, state)

    internal fun restoreOpenDraft(id: String) {
        if (backend == "pi") sessionPreparations.computeIfAbsent(id) { AcpSessionPreparation(restoredPiDraft = true) }
    }

    private suspend fun call(
        method: String, params: JsonValue.JObject, transfer: Boolean = false, beforeDispatch: (suspend () -> Unit)? = null,
    ): JsonValue {
        val timeout = when (method) {
            "session/prompt" -> 10 * 60_000L
            "session/load", "dsh/sessionHistory", "dsh/sessionModels", ACP_SESSION_COMMANDS, ACP_SESSION_MODES -> 150_000L
            "dsh/selectModel", ACP_SET_MODE, "session/fork" -> 270_000L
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

    /** 只有用户显式提交新目录才允许登记。由 Host 校验、规范化并返回可信工作区。 */
    suspend fun registerWorkspace(path: String): RemoteWorkspace {
        require(path.isNotBlank()) { "WORKSPACE_PATH_REQUIRED" }
        val reply = call("dsh/workspaceCreate", obj("backend" to backend, "path" to path))
        return workspaceFrom(reply)
    }

    private fun workspaceFrom(row: JsonValue): RemoteWorkspace {
        val path = row.requiredText("path")
        val key = EndpointKey(RemoteServiceOrigin.fromCanonicalOrigin(channel.scope.origin), channel.scope.accountId,
            channel.scope.hostDeviceId, BackendId(backend), path)
        return RemoteWorkspace(AgentEndpoint(key, row.text("title") ?: path, EndpointAvailability.AVAILABLE), path)
    }

    override suspend fun sessions(workspace: RemoteWorkspace, page: PageRequest): RemoteSessionPage {
        val limit = page.limit.coerceIn(1, ACP_SESSION_LIST_MAX)
        // 声明会话工具的宿主支持偏移续页，旧宿主只接受首屏。
        if (ACP_SESSION_TOOLS in channel.capabilities) return prefetchDirectoryPage(workspace, page.cursor, limit)
        if (page.cursor != null) throw RemoteSessionException("CURSOR_EXPIRED")
        val result = requestSessionList(workspace, limit, null)
        return RemoteSessionPage(result.rowsFor(workspace).map(::sessionRow))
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
        return requestSessionList(workspace, limit, offset)
    }

    private suspend fun requestSessionList(workspace: RemoteWorkspace, limit: Int, offset: Int?): JsonValue {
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
        val order = permissions.beginRead()
        val result = call("session/new", obj("cwd" to workspace.path, "backend" to backend, "mcpServers" to emptyList<Any>()))
        val sessionId = result.requiredText("sessionId")
        permissions.snapshot(sessionId, result, order)
        sessionPreparations.computeIfAbsent(sessionId) { AcpSessionPreparation() }.created(backend)
        val model = result.at("models")?.nonBlankText("currentModelId")
            ?: result.array("configOptions")?.firstOrNull {
                it.text("id") == "model" || it.text("category") == "model"
            }?.nonBlankText("currentValue")
        val effort = result.array("configOptions")?.firstOrNull {
            it.text("id") == "thought_level" || it.text("category") == "thought"
        }?.nonBlankText("currentValue")
        return RemoteSessionRow(sessionId, "", 0, 0, model = model?.let { RemoteModelSelection(ModelKey(it, backend), effort) })
    }

    private fun requireWorkspaceConnection(workspace: RemoteWorkspace) {
        val connection = channel.scope
        val key = workspace.endpoint.key
        check(key.origin.value == connection.origin && key.accountId == connection.accountId &&
            key.hostId == connection.hostDeviceId && key.backendId.value == backend) { "REMOTE_WORKSPACE_MISMATCH" }
    }

    override suspend fun history(sessionId: String, page: PageRequest): RemoteHistoryPage {
        if (page.cursor != null) throw RemoteSessionException("CURSOR_EXPIRED")
        val readOrder = permissions.beginRead()
        val catalog = catalog(sessionId)
        val commandOrder = catalog.beginRead()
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
        permissions.snapshot(sessionId, result, readOrder)
        catalog.recordHistory(commandOrder, result)
        return history.copy(windowActivity = result.flag("running"))
    }

    override suspend fun readQuickControlSnapshot(sessionId: String): SessionQuickControlSnapshot =
        SessionQuickControlSnapshot(permission = readPermissionState(sessionId))

    /** 隔离历史不会通过宿主的会话控制权限检查，也不会接管现有会话。 */
    internal suspend fun draftHistoryMetadata(workspace: RemoteWorkspace, sessionId: String): JsonValue {
        requireWorkspaceConnection(workspace)
        // 旧宿主严格拒绝未声明的字段。工作区校验与历史分页分别按协商能力启用。
        val fields = mutableListOf<Pair<String, Any>>("sessionId" to sessionId, "backend" to backend)
        if (ACP_SESSION_TOOLS in channel.capabilities) fields += "workspacePath" to workspace.path
        if ("agent.acp.history.page.v1" in channel.capabilities) fields += "maxMessages" to 1
        val params = obj(*fields.toTypedArray())
        val result = RemoteCommandCatalog.checkedReply(call("dsh/sessionHistory", params,
            transfer = "agent.acp.transfer.v1" in channel.capabilities))
        result.requiredArray("events")
        // 只缓存目录元数据，避免把旧会话正文带入草稿。
        val metadata = RemoteCommandCatalog.fields + setOf("models", "modes")
        return JsonValue.JObject(result.objectValue().fields.filter { it.first in metadata })
    }

    internal suspend fun draftHistoryPermission(value: JsonValue): SessionPermissionState? {
        val modes = value.at("modes")?.takeUnless { it == JsonValue.JNull } ?: return null
        if (baseCapabilities.isEmpty()) return null
        return permissions.draftPermission(modes, negotiateMethods())
    }

    private suspend fun readPermissionState(sessionId: String): SessionPermissionState {
        if (baseCapabilities.isEmpty()) return unsupportedAcpPermission
        negotiateMethods()
        return permissions.read(sessionId)
    }

    override fun observeQuickControl(sessionId: String): Flow<RemoteQuickControlUpdate> = permissions.observe(sessionId)

    override suspend fun selectPermissionPreset(sessionId: String, preset: String): SessionPermissionState {
        if (baseCapabilities.isEmpty()) return unsupportedAcpPermission
        val methods = negotiateMethods()
        if (!methods.canSelect) return unsupportedAcpPermission
        // 复用发送路径的单次加载。已声明的方法即使本次被拒，也允许后续重试。
        preparePrompt(sessionId)
        return permissions.select(sessionId, preset, methods)
    }

    override fun follow(sessionId: String): Flow<JsonValue> = sessionFrames(sessionId).map { it.value }

    private fun sessionFrames(sessionId: String) = flow {
        val source = RemoteApprovalSource { handle, allow -> respond(sessionId, handle, allow) }
        try {
            wire.streamWithEnvelope(
                { id -> obj("streamId" to id, "sessionId" to sessionId) },
                permissionFrameDecoder { permissions.accept(sessionId, it) }, sessionId,
            ) { data, frame ->
                val notice = data?.let { sessionPreparations[sessionId]?.startupText(sessionId, it, frame) }
                RemoteFollowFrame(frame, source, startupText = notice)
            }.collect { emit(it) }
        } finally {
            sessionPreparations[sessionId]?.invalidate()
            source.close()
        }
    }

    override fun followWithApprovalSource(sessionId: String, questionControls: Flow<JsonValue>?): Flow<RemoteFollowFrame> =
        sessionFrames(sessionId)
            .withQuestions(supportsAgentQuestions, AcpQuestionAdapter(backend, sessionId, channel)::acceptLive)

    override fun questionRemovals(onReady: () -> Unit): Flow<RemoteQuestionUpdate.Ended>? {
        if (!supportsAgentQuestions || "attention.inbox.v1" !in channel.capabilities) return null
        val locks = questionConnectionLocks(channel)
        return channelFlow {
            suspend fun subscribe() = collectAttention(locks, onReady) { send(it) }
            if (backend == "cursor") locks.cursorHandoff.withLock { subscribe() } else subscribe()
        }
    }

    private suspend fun collectAttention(
        locks: QuestionConnectionLocks, onReady: () -> Unit, publish: suspend (RemoteQuestionUpdate.Ended) -> Unit,
    ) = coroutineScope {
        val rpc = channel
        val events = Channel<JsonValue>(Channel.BUFFERED)
        val listener = launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                rpc.events.catch { failure ->
                    // 辅助订阅的缺口仅终止移除通知，正文流独立上报自己的连接故障。
                    if (failure !is RemoteRpcException) throw failure
                    GatewayLog.protocolEvidence("question.attention", mapOf("code" to "QUESTION_ATTENTION_INTERRUPTED"))
                }.collect { event ->
                    if (event.event == "attention.follow.event") events.send(event.data)
                }
            } finally {
                events.close()
            }
        }
        try {
            remoteOperation {
                locks.withAcpAttention(rpc) { initial ->
                    onReady()
                    collectRemovals(events, initial, publish)
                }
            }.onFailure {
                GatewayLog.protocolEvidence("question.attention", mapOf("code" to "QUESTION_ATTENTION_UNAVAILABLE"))
            }
        } finally {
            onReady()
            listener.cancel()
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
            acpQuestionRemoval(backend, event)?.let { publish(it) }
        }
    }

    override val promptPreparation: suspend (String) -> Unit = ::preparePrompt

    /** 历史由独立读取器提供，发送前要确认当前 ACP 进程也加载过此会话。 */
    private suspend fun preparePrompt(sessionId: String) = loadSelectedSession(sessionId) { true }

    /** 未加载的会话可能只返回空缓存。与发送、权限切换复用加载，拒绝后不尝试派发。 */
    internal suspend fun prepareCommands(sessionId: String, selected: () -> Boolean): Boolean {
        val methods = negotiateMethods()
        // 仅声明加载能力的旧宿主也可试读命令。显式缺少命令方法时不加载。
        if (!methods.loadSession || methods.sessionCommands == false || !selected()) return false
        loadSelectedSession(sessionId, selected)
        return true
    }

    private suspend fun loadSelectedSession(sessionId: String, selected: () -> Boolean) {
        val preparation = sessionPreparations.computeIfAbsent(sessionId) { AcpSessionPreparation() }
        preparation.ensureLoaded {
            if (!negotiateMethods().loadSession) return@ensureLoaded
            // 等待同一会话的加载锁期间，用户可能切走，不能把跳过加载记成成功。
            if (!selected()) throw RemoteSessionException("REMOTE_SESSION_CHANGED")
            val order = permissions.beginRead()
            val result = call("session/load", obj("sessionId" to sessionId, "backend" to backend)).objectValue()
            val returnedId = result.at("sessionId")
            if (returnedId != null && returnedId != JsonValue.JNull && returnedId != JsonValue.JString(sessionId)) {
                throw RemoteSessionException("ACP_INVALID_SESSION")
            }
            // 明确拒绝加载时不记为已加载，后续写入必须重新准备。
            permissions.snapshot(sessionId, result.checkedPermissionReply(sessionId), order)
        }
    }

    private suspend fun negotiateMethods(): AcpMethods = capabilityMutex.withLock {
        permissions.methods?.let { return@withLock it }
        val capabilities = readInitializeCapabilities()
        val methods = capabilities?.array("methods")?.mapNotNull(JsonValue::stringValue)?.toSet()
        // 老 Host 只声明布尔标记也能加载。提供方法清单时，尊重显式禁用。
        val load = capabilities?.flag("loadSession")
        val negotiated = AcpMethods(
            loadSession = if (methods == null) load == true else load != false && "session/load" in methods,
            sessionModes = methods?.contains(ACP_SESSION_MODES) == true,
            setMode = methods?.contains(ACP_SET_MODE) == true,
            sessionCommands = methods?.contains(ACP_SESSION_COMMANDS),
        )
        permissions.negotiate(negotiated)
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

    private fun catalog(sessionId: String) = commandCatalogs.computeIfAbsent(sessionId) { AcpCommandCatalog() }

    internal fun cachedCommands(sessionId: String) = commandCatalogs[sessionId]?.snapshots?.value

    internal fun observeCommands(sessionId: String): Flow<AgentCommandCatalog> = catalog(sessionId).snapshots

    override suspend fun commands(sessionId: String?): AgentCommandCatalog {
        if (sessionId == null || SessionCapability.COMMANDS !in capabilities) return RemoteCommandCatalog.empty
        val catalog = catalog(sessionId)
        val methods = permissions.methods
        if (methods?.sessionCommands == false) return catalog.snapshots.value
        val order = catalog.beginRead()
        suspend fun query(): AgentCommandCatalog {
            val response = call(ACP_SESSION_COMMANDS, obj("sessionId" to sessionId, "backend" to backend))
            return catalog.recordQuery(order, RemoteCommandCatalog.checkedReply(response))
        }
        if (methods?.sessionCommands == true) return query()
        // 旧宿主可能缺少命令方法，仍可沿用本会话已收到的目录。
        RemoteCommandCatalog.optional(ACP_SESSION_COMMANDS, ::query)
        return catalog.snapshots.value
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
            decodeAnnouncement(params, event.data)
        }
    }

    private fun decodeAnnouncement(params: JsonValue, data: JsonValue): RemoteCommandAnnouncement? {
        if (params.at("backend") != null && params.text("backend") != backend) return null
        val sessionId = params.text("sessionId")?.takeIf { it.isNotEmpty() } ?: return null
        val streamId = data.text("streamId")?.takeIf { it.isNotEmpty() } ?: return null
        // 显式订阅 ID 不携带会话标识，公告以帧内的会话为准。
        if (streamId.startsWith("session:") && streamId != "session:$sessionId") return null
        return decodeCommands(params, sessionId)
    }

    private fun decodeCommands(params: JsonValue, sessionId: String): RemoteCommandAnnouncement? {
        val update = params.at("update") ?: params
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
        val dispatch = sessionPreparations[sessionId]?.beforePrompt(beforeDispatch) ?: beforeDispatch
        val result = call("session/prompt", params, transfer, dispatch)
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

    override suspend fun rename(sessionId: String, title: String) {
        if (SessionCapability.RENAME !in capabilities) throw RemoteSessionException("RENAME_UNSUPPORTED")
        val name = title.trim()
        // 只有宿主确认同一会话及标题，才提交本次改名结果。
        val result = call("dsh/sessionRename", obj("backend" to backend, "sessionId" to sessionId, "title" to name))
        if (result.text("sessionId") != sessionId || result.text("title") != name) {
            throw RemoteSessionException("REMOTE_RENAME_NOT_CONFIRMED")
        }
    }

    override suspend fun archive(sessionId: String, archived: Boolean) {
        if (!archived || SessionCapability.ARCHIVE !in capabilities) throw RemoteSessionException("ARCHIVE_UNSUPPORTED")
        val result = call("dsh/sessionArchive", obj("sessionId" to sessionId, "backend" to backend))
        if (result.text("sessionId") != sessionId || result.flag("archived") != true) throw RemoteSessionException("REMOTE_ARCHIVE_NOT_CONFIRMED")
    }
}
