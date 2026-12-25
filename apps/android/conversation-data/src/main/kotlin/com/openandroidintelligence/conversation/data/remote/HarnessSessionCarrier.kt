package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.conversation.ports.AgentCommandCatalog
import com.openandroidintelligence.conversation.ports.PageRequest
import com.openandroidintelligence.conversation.remote.*
import com.openandroidintelligence.conversation.sanitizer.ContextInjectionFilter
import com.openandroidintelligence.gateway.diagnostics.GatewayLog
import com.openandroidintelligence.gateway.remote.protocol.RemoteWireJson
import com.openandroidintelligence.gateway.remote.rpc.RemoteDeliveryOutcome
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcChannel
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcException
import com.openandroidintelligence.gateway.schema.Json
import com.openandroidintelligence.gateway.schema.JsonValue
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Harness 只走官方 Session V3；不经过 Codex 或 ACP 的虚拟 Harness。 */
class HarnessSessionCarrier(override val channel: RemoteRpcChannel) : RemoteSessionCarrier {
    override val backend = "harness"
    private val wire = RemoteCarrierWire(channel, "harness.remote")
    private val sessionFollow = HarnessSessionFollow(channel, wire, ::stream)
    private val modelWrites = ConcurrentHashMap<String, CompletableDeferred<Exception?>>()
    private val sessionRowsLock = Mutex()
    @Volatile private var cachedSessionRows: List<JsonValue> = emptyList()
    private val permissionOptionsBySession = ConcurrentHashMap<String, List<PermissionPresetOption>>()
    override val capabilities: Set<SessionCapability> = if ("harness.remote.v3" in channel.capabilities) setOf(SessionCapability.LIST, SessionCapability.HISTORY,
        SessionCapability.CREATE, SessionCapability.SEND, SessionCapability.STREAM, SessionCapability.CANCEL,
        SessionCapability.STEER, SessionCapability.APPROVAL, SessionCapability.MODEL_SELECTION,
        SessionCapability.EFFORT_SELECTION, SessionCapability.RENAME, SessionCapability.SESSION_TASKS,
        SessionCapability.BACKGROUND_JOBS, SessionCapability.AGENT_TEAMS, SessionCapability.PERMISSION_PRESETS,
        SessionCapability.AGENT_QUESTIONS, SessionCapability.COMMANDS,
        SessionCapability.SLASH_COMMANDS, SessionCapability.SKILL_COMMANDS) else emptySet()

    private suspend fun invoke(endpoint: String, args: JsonValue.JObject = obj()): JsonValue =
        wire.call(obj("endpoint" to endpoint, "payload" to obj("args" to args))).unwrapResult().unwrapResult()

    private fun stream(endpoint: String, args: JsonValue.JObject): Flow<JsonValue> {
        val negotiated = "harness.remote.stream.transfer.v1" in channel.capabilities
        return wire.stream({ id -> obj("streamId" to id, "endpoint" to endpoint, "payload" to obj("args" to args),
            "transferFrames" to negotiated) }, decoder = harnessFrameDecoder(negotiated))
    }

    override suspend fun workspaces(): List<RemoteWorkspace> {
        val baseline = stream("workspace/follow", obj()).first { it.text("type") == "baseline" }
        return (baseline.at("value") ?: throw RemoteSessionException("REMOTE_INVALID_WORKSPACE_BASELINE"))
            .requiredArray("items").map { row ->
                val id = row.requiredText("workspaceId")
                RemoteWorkspace(endpoint(id, row.text("title") ?: id), row.requiredText("path"),
                    row.requiredArray("sessionIds").map { it.stringValue() ?: throw RemoteSessionException("REMOTE_INVALID_WORKSPACE") }.toSet())
            }
    }

    private fun endpoint(id: String, name: String): AgentEndpoint = AgentEndpoint(EndpointKey(
        RemoteServiceOrigin.fromCanonicalOrigin(channel.scope.origin), channel.scope.accountId,
        channel.scope.hostDeviceId, BackendId(backend), id), name, EndpointAvailability.AVAILABLE)

    override suspend fun sessions(workspace: RemoteWorkspace, page: PageRequest): RemoteSessionPage {
        if (page.cursor != null) throw RemoteSessionException("CURSOR_EXPIRED")
        val allowed = workspaces().firstOrNull { it.endpoint.key == workspace.endpoint.key }?.sessionIds
            ?: throw RemoteSessionException("REMOTE_WORKSPACE_NOT_FOUND")
        val rows = refreshSessionRows()
            .filter { it.text("sessionId") in allowed && it.text("parentSessionId") == null && it.text("origin") != "subagent" }
            .map { row -> RemoteSessionRow(row.requiredText("sessionId"), ContextInjectionFilter.sanitizeTitleText(row.text("title")),
                millis(row, "createdAt"), millis(row, "updatedAt"), row.flag("archived") == true) }
        return RemoteSessionPage(rows)
    }

    private suspend fun refreshSessionRows(): List<JsonValue> = sessionRowsLock.withLock {
        // 先保存完整目录，主列表过滤不会影响子会话归属和团队运行状态的核对。
        invoke("session/list", obj("_request" to obj())).requiredArray("items").also { cachedSessionRows = it }
    }

    override suspend fun create(workspace: RemoteWorkspace): RemoteSessionRow {
        val result = invoke("session/create", obj("request" to obj("workspaceId" to workspace.endpoint.key.workspaceId)))
        return RemoteSessionRow(result.requiredText("sessionId"), "", 0, 0)
    }

    override suspend fun history(sessionId: String, page: PageRequest): RemoteHistoryPage =
        historyAt(obj("kind" to "session", "sessionId" to sessionId), page)

    private suspend fun historyAt(address: JsonValue.JObject, page: PageRequest): RemoteHistoryPage {
        val request = mutableListOf<Pair<String, Any?>>("address" to address, "maxMessages" to page.limit)
        page.cursor?.let { cursor ->
            val parsed = RemoteWireJson.parse(cursor)
            request += "throughSeq" to (parsed.number("throughSeq") ?: throw RemoteSessionException("CURSOR_EXPIRED"))
            request += "beforeSeq" to (parsed.number("beforeSeq") ?: throw RemoteSessionException("CURSOR_EXPIRED"))
        }
        val result = invoke("session/page", obj("request" to obj(*request.toTypedArray())))
        return harnessHistoryPage(result)
    }

    override fun follow(sessionId: String): Flow<JsonValue> =
        followWithApprovalSource(sessionId).filter {
            it.questionUpdate == null && it.sharedEventsStatus == null && it.questionControlStatus == null
        }.map { it.value }

    private fun followAt(address: JsonValue.JObject): Flow<JsonValue> =
        stream("session/follow", obj("request" to obj("address" to address, "assistantStream" to true)))

    @Volatile private var hostImageLimits: RemoteImageLimits? = null
    private val imageLimitsLock = Mutex()

    /** 图片限额是宿主启动常量，在新连接的载体上重新读取。 */
    internal suspend fun loadImageLimits(sessionId: String): RemoteImageLimits {
        hostImageLimits?.let { return it }
        return imageLimitsLock.withLock {
            hostImageLimits?.let { return@withLock it }
            requestProjections(sessionId)
            cachedImageLimits()
        }
    }

    internal fun cachedImageLimits(): RemoteImageLimits =
        hostImageLimits ?: RemoteImageLimits()

    private suspend fun requestProjections(sessionId: String): JsonValue {
        val projection = invoke("session/projections", obj("request" to obj("sessionId" to sessionId)))
        val values = projection.at("values") as? JsonValue.JObject ?: return projection
        val limits = values.at("imageLimits")
        // 迁移期间的缓存投影可能省略宿主限额，等待下一次完整投影。
        if (limits != null || projection.text("kind") != "cached") hostImageLimits = parseImageLimits(limits)
        return projection
    }

    override suspend fun readQuickControlSnapshot(sessionId: String): SessionQuickControlSnapshot {
        val projection = requestProjections(sessionId)
        val snapshot = parseHarnessQuickControl(projection.at("values"))
        val permission = snapshot.permission?.let { current ->
            // 内嵌会话目录优先，补查期间到达的控制更新不能被全局目录覆盖。
            if (!current.supported || current.options.isNotEmpty()) retainPermissionOptions(sessionId, current)
            else current.copy(options = readPermissionOptions(sessionId))
        }
        val rows = readQuickControlSessionRows()
        return snapshot.copy(permission = permission, agentTeam = enrichTeam(sessionId, snapshot.agentTeam, rows))
    }

    override suspend fun readPermissionOptions(sessionId: String): List<PermissionPresetOption> {
        permissionOptionsBySession[sessionId]?.let { return it }
        val options = fetchPermissionOptions()
        // 若期间收到宿主内嵌的目录，沿用已收到的会话选项。
        return if (options.isEmpty()) permissionOptionsBySession[sessionId].orEmpty()
        else permissionOptionsBySession.putIfAbsent(sessionId, options) ?: options
    }

    private suspend fun fetchPermissionOptions(): List<PermissionPresetOption> =
        optionalHarnessEndpoint { parseHarnessPermissionOptions(invoke("permissionPresets/catalog")) }.orEmpty()

    override fun observeQuickControl(sessionId: String): Flow<RemoteQuickControlUpdate> = flow {
        stream("session/control", obj()).collect { frame ->
            when (frame.text("type")) {
                "baseline" -> {
                    val values = frame.at("value")?.at("projections")?.at(sessionId)?.at("values") as? JsonValue.JObject
                        ?: return@collect
                    values.at("imageLimits")?.let { hostImageLimits = parseImageLimits(it) }
                    val snapshot = parseHarnessQuickControl(values)
                    emit(RemoteQuickControlUpdate.SnapshotUpdated(snapshot.copy(
                        agentTeam = enrichTeam(sessionId, snapshot.agentTeam, cachedSessionRows),
                        permission = retainPermissionOptions(sessionId, snapshot.permission),
                    )))
                }
                "projection" -> {
                    if (frame.text("sessionId") != sessionId) return@collect
                    val changes = frame.array("changes")
                    if (changes != null) {
                        changes.forEach { change ->
                            quickControlUpdate(sessionId, change.text("key"), change.at("val"))?.let { emit(it) }
                        }
                    } else {
                        quickControlUpdate(sessionId, frame.text("key"), frame.at("value"))?.let { emit(it) }
                    }
                }
            }
        }
    }

    private fun quickControlUpdate(sessionId: String, key: String?, value: JsonValue?): RemoteQuickControlUpdate? {
        if (value == null) return null
        return when (key) {
            "imageLimits" -> {
                hostImageLimits = parseImageLimits(value)
                null
            }
            "todos" -> RemoteQuickControlUpdate.TasksUpdated(parseHarnessTaskItems(value))
            "agentTeam" -> RemoteQuickControlUpdate.AgentTeamUpdated(enrichTeam(sessionId, parseHarnessAgentTeam(value), cachedSessionRows))
            "permissions" -> RemoteQuickControlUpdate.PermissionUpdated(retainPermissionOptions(sessionId, parseHarnessPermission(value)))
            else -> null
        }
    }

    override fun observeBackgroundJobs(sessionId: String): Flow<List<BackgroundJobItem>> =
        stream("job/list", obj("request" to obj("sessionId" to sessionId))).mapNotNull { frame ->
            if (frame.text("type") != "rows") null
            else frame.array("jobs")?.mapNotNull { parseHarnessBackgroundJob(it, sessionId) }
        }

    override fun followBackgroundJob(sessionId: String, jobId: String, fromOffset: Long?): Flow<RemoteBackgroundJobLogEvent> {
        val request = mutableListOf<Pair<String, Any?>>("sessionId" to sessionId, "jobId" to jobId)
        fromOffset?.let { request.add("from" to it) }
        return stream("job/follow", obj("request" to obj(*request.toTypedArray()))).mapNotNull(::parseHarnessJobLog)
    }

    override suspend fun killBackgroundJob(sessionId: String, jobId: String) {
        invoke("job/kill", obj("request" to obj("sessionId" to sessionId, "jobId" to jobId)))
    }

    override suspend fun setAgentTeamsEnabled(sessionId: String, enabled: Boolean) {
        invoke("agentTeams/setEnabled", obj("agentId" to sessionId, "enabled" to enabled))
    }

    override suspend fun listSubagents(sessionId: String): List<SubagentSummary> =
        subagentsFrom(sessionId, readQuickControlSessionRows())

    private suspend fun readQuickControlSessionRows(): List<JsonValue> =
        optionalHarnessEndpoint { refreshSessionRows() } ?: cachedSessionRows

    private fun subagentsFrom(sessionId: String, rows: List<JsonValue>): List<SubagentSummary> = rows.mapNotNull { row ->
        if (row.text("parentSessionId") != sessionId || row.text("origin") == "fork") return@mapNotNull null
        val id = row.nonBlankText("sessionId") ?: return@mapNotNull null
        val title = row.nonBlankText("title") ?: row.at("projections")?.at("values")?.text("title")
        SubagentSummary(id, sessionId, ContextInjectionFilter.sanitizeTitleText(title), row.text("role"),
            row.flag("running") == true, row.harnessTimestamp("updatedAt"), canFollow = true)
    }

    private fun enrichTeam(
        sessionId: String,
        team: AgentTeamSnapshot?,
        rows: List<JsonValue>,
    ): AgentTeamSnapshot? {
        val owner = rows.firstOrNull { it.text("sessionId") == sessionId }
        val isRoot = owner?.text("parentSessionId") == null && owner?.text("origin") != "subagent"
        val canToggle = isRoot && SessionCapability.AGENT_TEAMS in capabilities
        val subagents = subagentsFrom(sessionId, rows)
        val state = team ?: if (canToggle || subagents.isNotEmpty()) AgentTeamSnapshot() else return null
        val runningIds = rows.filter { it.flag("running") == true }.mapNotNull { it.text("sessionId") }.toSet()
        return state.copy(canToggle = canToggle, subagents = subagents,
            members = state.members.map { member -> member.copy(running = member.id in runningIds) })
    }

    override suspend fun subagentHistory(parentSessionId: String, childSessionId: String, page: PageRequest): RemoteHistoryPage =
        historyAt(subagentAddress(parentSessionId, childSessionId), page)

    override fun followSubagent(parentSessionId: String, childSessionId: String): Flow<JsonValue> =
        followAt(subagentAddress(parentSessionId, childSessionId))

    /** 子会话只能通过所属父会话寻址，复用分页和观察逻辑时也保留这个约束。 */
    private fun subagentAddress(parentSessionId: String, childSessionId: String): JsonValue.JObject =
        obj("kind" to "subagent", "parentSessionId" to parentSessionId, "childSessionId" to childSessionId, "mode" to "unknown")

    override suspend fun selectPermissionPreset(sessionId: String, preset: String): SessionPermissionState {
        if (!harnessPresetId.matches(preset)) {
            throw RemoteSessionException("REMOTE_INVALID_PERMISSION_PRESET", deliveryOutcome = RemoteDeliveryOutcome.NOT_SENT)
        }
        val result = invoke("commands/execute", obj("agentId" to sessionId, "line" to "/permission $preset",
            "submittedAttachments" to emptyList<Any>())).at("result")
            ?: throw RemoteSessionException("REMOTE_INVALID_RESPONSE")
        when (result.text("kind")) {
            "success" -> Unit
            "error" -> throw RemoteSessionException("COMMAND_FAILED", remoteConversationFailure(result, "COMMAND_FAILED"),
                RemoteDeliveryOutcome.REJECTED)
            else -> throw RemoteSessionException("REMOTE_INVALID_RESPONSE")
        }
        val permission = readQuickControlSnapshot(sessionId).permission ?: SessionPermissionState(supported = true)
        // 命令执行成功只表示已处理，优先采用投影回读，再看明确的当前值。
        val confirmed = permission.currentPreset ?: result.nonBlankText("currentValue") ?: result.nonBlankText("permissionPreset")
            ?: throw RemoteSessionException("REMOTE_PERMISSION_NOT_CONFIRMED")
        return permission.copy(currentPreset = confirmed)
    }

    private fun retainPermissionOptions(sessionId: String, permission: SessionPermissionState?): SessionPermissionState? {
        if (permission == null) return null
        if (permission.options.isNotEmpty()) {
            permissionOptionsBySession[sessionId] = permission.options
            return permission
        }
        return permission.copy(options = permissionOptionsBySession[sessionId].orEmpty())
    }

    private suspend fun <T> optionalHarnessEndpoint(call: suspend () -> T): T? = try {
        call()
    } catch (cause: RemoteRpcException) {
        if (cause.code in unavailableHarnessEndpoints || cause.diagnostic?.wireCode in unavailableHarnessEndpoints) null else throw cause
    } catch (cause: RemoteSessionException) {
        if (cause.code in unavailableHarnessEndpoints || cause.failure?.code in unavailableHarnessEndpoints) null else throw cause
    }

    override fun questionControlFrames(): Flow<JsonValue> = flow {
        questionConnectionLocks(channel).harnessControl.withLock {
            remoteOperation {
                stream("session/control", obj()).collect { emit(it) }
            }.onFailure {
                // 旧 Host 的控制流不可用时，保留原有消息和审批订阅。
                GatewayLog.protocolEvidence("question.control", mapOf("code" to "QUESTION_CONTROL_UNAVAILABLE"))
            }
        }
    }

    override fun sessionFollows(scope: CoroutineScope): RemoteSessionFollows {
        val controls = HarnessControlSubscriptions(scope, ::questionControlFrames)
        val events = sessionFollow.eventSubscriptions(scope)
        return RemoteSessionFollows(
            open = { sessionId -> sessionFollow.open(sessionId, controls.subscribe(), events) },
            restoreSharedSubscriptions = {
                events.restore()
                controls.restore()
            },
        )
    }

    override fun followWithApprovalSource(sessionId: String, questionControls: Flow<JsonValue>?): Flow<RemoteFollowFrame> =
        sessionFollow.open(sessionId, questionControls?.map { RemoteFollowFrame(it) })

    override suspend fun prompt(sessionId: String, requestId: String, content: List<JsonValue>, model: RemoteModelSelection?): JsonValue =
        sendPrompt(sessionId, requestId, content)

    override suspend fun dispatchPrompt(
        sessionId: String, requestId: String, content: List<JsonValue>, model: RemoteModelSelection?,
        beforeDispatch: suspend () -> Unit,
    ): JsonValue = sendPrompt(sessionId, requestId, content, beforeDispatch)

    private suspend fun sendPrompt(
        sessionId: String, requestId: String, content: List<JsonValue>, beforeDispatch: (suspend () -> Unit)? = null,
    ): JsonValue {
        // 原生 DSH 的消息使用 Host 已安装的会话模型，发送不会改写会话选择。
        awaitModelWrite(sessionId)
        val hasImage = content.any { it.text("type") == "image" }
        val envelope = obj("endpoint" to "session/prompt", "payload" to obj("args" to obj("request" to obj(
            "sessionId" to sessionId, "requestId" to requestId, "mode" to "queue", "content" to content))))
        return wire.call(envelope, transfer = hasImage, beforeDispatch = beforeDispatch).unwrapResult().unwrapResult()
    }

    override suspend fun commands(sessionId: String?): AgentCommandCatalog {
        if (sessionId == null || "harness.remote.v3" !in channel.capabilities) return RemoteCommandCatalog.empty
        return coroutineScope {
            val commands = async {
                RemoteCommandCatalog.optional {
                    RemoteCommandCatalog.decode(invoke("commands/list", obj("agentId" to sessionId)))
                }
            }
            // 两个入口参数不同，旧宿主可能只支持其中一个。
            val skills = RemoteCommandCatalog.optional {
                RemoteCommandCatalog.decodeSkills(invoke("skills/list", obj("request" to obj("sessionId" to sessionId))))
            }
            RemoteCommandCatalog.merge(commands.await(), skills)
        }
    }

    override suspend fun steer(sessionId: String, generationId: String, requestId: String, text: String): JsonValue {
        awaitModelWrite(sessionId)
        return invoke("session/prompt", obj("request" to obj("sessionId" to sessionId, "requestId" to requestId,
            "mode" to "steer", "content" to listOf(obj("type" to "text", "text" to text)))))
    }

    override suspend fun interrupt(sessionId: String, generationId: String): JsonValue {
        val receipt = invoke("session/cancel", obj("request" to obj("sessionId" to sessionId)))
        // 固定上游用布尔真确认收到停止请求，终态由会话事件确认。
        if (receipt.flag("accepted") != true) {
            throw RemoteSessionException("REMOTE_INVALID_RESPONSE", deliveryOutcome = RemoteDeliveryOutcome.UNKNOWN)
        }
        return receipt
    }

    override suspend fun respond(sessionId: String, handle: String, allow: Boolean): JsonValue =
        throw RemoteSessionException("REMOTE_APPROVAL_SOURCE_REQUIRED")

    override suspend fun models(sessionId: String): RemoteModelCatalog {
        val directory = invoke("session/modelCatalog")
        val defaultSelection = directory.at("default").harnessSelectionOrNull()
            ?: throw RemoteSessionException("REMOTE_INVALID_RESPONSE")
        val catalog = parseModelCatalog(directory)
        modelWrites[sessionId]?.join()
        val projection = requestProjections(sessionId)
        val selection = projection.takeUnless { it == JsonValue.JNull }?.let {
            val values = it.at("values")?.objectValue() ?: throw RemoteSessionException("REMOTE_INVALID_RESPONSE")
            values.at("modelSelection")
        }
        val current = selection?.at("next").harnessSelectionOrNull()
            ?: selection?.at("lastUsed").harnessSelectionOrNull()
            ?: selection.harnessSelectionOrNull()
            ?: defaultSelection
        val repeatedNames = catalog.models.groupingBy { it.displayName }.eachCount()
        val options = catalog.models.map { option ->
            if (repeatedNames.getValue(option.displayName) == 1) option else {
                val key = option.key
                option.copy(displayName = "${option.displayName} (${key.providerId}/${key.modelId})")
            }
        }
        return catalog.copy(models = options, selected = current)
    }

    override suspend fun selectModel(sessionId: String, selection: RemoteModelSelection): RemoteModelSelection {
        val provider = selection.key.providerId?.takeIf { it.isNotBlank() }
            ?: throw RemoteSessionException("REMOTE_INVALID_MODEL_SELECTION")
        val request = mutableListOf("sessionId" to sessionId, "provider" to provider, "model" to selection.key.modelId)
        selection.effortId?.let { request.add("reasoningEffort" to it) }
        val completion = CompletableDeferred<Exception?>()
        val previous = modelWrites.put(sessionId, completion)
        var failure: Exception? = null
        try {
            return runCatching {
                previous?.join()
                val result = invoke("session/selectModel", obj("request" to obj(*request.toTypedArray())))
                result.at("selected").harnessSelectionOrNull() ?: throw RemoteSessionException("REMOTE_MODEL_NOT_CONFIRMED")
            }.onFailure { failure = it as? Exception }.getOrThrow()
        } finally {
            fun finish() {
                // 已等待的请求保留原回执；处理回执后重新提交的消息读取最新登记。
                modelWrites.remove(sessionId, completion)
                completion.complete(failure)
            }
            // 排队中的切换取消后，也要等前一次切换结束，才可释放后续请求。
            if (previous == null) finish() else previous.invokeOnCompletion { finish() }
        }
    }

    private suspend fun awaitModelWrite(sessionId: String) {
        val failure = modelWrites[sessionId]?.await() ?: return
        // 等待期间切换未获确认，消息尚未提交给 Host。
        throw RemoteSessionException("REMOTE_MODEL_NOT_CONFIRMED", failure.conversationFailure(), RemoteDeliveryOutcome.NOT_SENT)
    }

    override suspend fun rename(sessionId: String, title: String) {
        invoke("session/rename", obj("request" to obj("sessionId" to sessionId, "title" to title)))
    }
}

// 与上游 sessionSelectPermission 一致，只接受单个合法参数。
private val harnessPresetId = Regex("[a-z0-9]+(?:-[a-z0-9]+)*")
private val unavailableHarnessEndpoints = setOf(
    "METHOD_NOT_FOUND", "METHOD_NOT_ALLOWED",
    "gateway/invocation-unavailable", "gateway/method-unavailable", "gateway/definition-unavailable",
)

internal fun sessionHistoryPage(result: JsonValue): RemoteHistoryPage {
    val records = result.requiredArray("records")
    val cursor = result.number("cursor") ?: throw RemoteSessionException("REMOTE_INVALID_HISTORY")
    val before = records.mapNotNull { it.at("event")?.number("seq") }.minOrNull()
    val next = if (result.flag("hasMore") == true) {
        if (before == null || before <= 0) throw RemoteSessionException("REMOTE_INVALID_HISTORY_CURSOR")
        Json.canonical(obj("throughSeq" to cursor, "beforeSeq" to before))
    } else null
    val activeTurnId = result.text("activeTurnId")?.takeIf { it.isNotBlank() }
    return RemoteHistoryPage(records, next, cursor, activeTurnId, activityKnown = true)
}

internal fun parseSelection(value: JsonValue): RemoteModelSelection = RemoteModelSelection(
    ModelKey(value.requiredText("model"), value.text("provider")), value.text("reasoningEffort"))

private fun JsonValue?.harnessSelectionOrNull(): RemoteModelSelection? {
    val provider = this?.text("provider")?.takeIf { it.isNotBlank() } ?: return null
    val model = text("model")?.takeIf { it.isNotBlank() } ?: return null
    return RemoteModelSelection(ModelKey(model, provider), text("reasoningEffort"))
}

internal fun parseModelCatalog(value: JsonValue): RemoteModelCatalog {
    val efforts = linkedMapOf<ModelKey, List<ReasoningEffortOption>>()
    val models = value.requiredArray("groups").flatMap { group ->
        group.requiredArray("models").map { model ->
            val key = ModelKey(model.requiredText("id"), group.requiredText("id"))
            efforts[key] = model.at("reasoning")?.array("efforts")?.map { effort ->
                ReasoningEffortOption(effort.requiredText("id"), effort.text("name") ?: effort.requiredText("id"))
            }.orEmpty()
            SessionModelOption(key, model.text("name") ?: key.modelId, group.nonBlankText("name"))
        }
    }
    return RemoteModelCatalog(models, efforts, (value.at("current") ?: value.at("default"))?.let(::parseSelection))
}

/** 直传与大帧使用相同的封套。显式空值也占用 value 字段，不能与分片同时出现。 */
private fun harnessFrameDecoder(negotiated: Boolean) = RemoteStreamFrameDecoder { data, streamId, read, discard ->
    val transfer = data.at("transfer")
    if (transfer == null) {
        data.harnessStreamValue(streamId)
    } else {
        val id = transfer.text("transferId")?.takeIf(String::isNotBlank)
        if (!negotiated || id == null) throw RemoteSessionException("REMOTE_INVALID_STREAM_FRAME")
        if (data.flag("hasValue") != true || data.at("value") != null) {
            discard(id)
            throw RemoteSessionException("REMOTE_INVALID_STREAM_FRAME")
        }
        read(transfer).harnessStreamValue(streamId)
    }
}

private fun JsonValue.harnessStreamValue(streamId: String): JsonValue {
    if (text("streamId") != streamId || flag("hasValue") != true || at("transfer") != null) {
        throw RemoteSessionException("REMOTE_INVALID_STREAM_FRAME")
    }
    return at("value") ?: JsonValue.JNull
}
