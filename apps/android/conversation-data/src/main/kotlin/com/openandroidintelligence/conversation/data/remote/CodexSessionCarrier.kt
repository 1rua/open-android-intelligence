package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.conversation.ports.AgentCommandCatalog
import com.openandroidintelligence.conversation.ports.PageRequest
import com.openandroidintelligence.conversation.remote.*
import com.openandroidintelligence.gateway.remote.question.CodexQuestionAdapter
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcChannel
import com.openandroidintelligence.gateway.remote.rpc.RemoteDeliveryOutcome
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcException
import com.openandroidintelligence.gateway.schema.JsonValue
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

private const val ACTIVE_THREAD_CURSOR = "active:"
private const val ARCHIVED_THREAD_CURSOR = "archive:"

/** Codex App Server 原生 Thread/Turn 通路，不向 Host 请求第二份 Harness。 */
class CodexSessionCarrier(override val channel: RemoteRpcChannel) : RemoteSessionCarrier {
    override val backend = "codex"
    private val wire = RemoteCarrierWire(channel, "codex.app")
    private val permissionPresets = RemotePermissionPresetCache()
    private val workingDirectories = ConcurrentHashMap<String, String>()
    override val capabilities: Set<SessionCapability> = if ("codex.appserver.v1" in channel.capabilities)
        setOf(SessionCapability.LIST, SessionCapability.HISTORY, SessionCapability.CREATE, SessionCapability.SEND,
            SessionCapability.STREAM, SessionCapability.CANCEL, SessionCapability.STEER, SessionCapability.APPROVAL,
            SessionCapability.MODEL_SELECTION, SessionCapability.EFFORT_SELECTION, SessionCapability.RENAME,
            SessionCapability.ARCHIVE, SessionCapability.UNARCHIVE, SessionCapability.SESSION_TASKS,
            SessionCapability.AGENT_TEAMS, SessionCapability.AGENT_QUESTIONS,
            SessionCapability.COMMANDS, SessionCapability.SKILL_COMMANDS) else emptySet()
    private suspend fun call(
        method: String, params: JsonValue.JObject, transfer: Boolean = false,
        beforeDispatch: (suspend () -> Unit)? = null,
    ): JsonValue = wire.call(obj("method" to method, "params" to params), transfer, beforeDispatch = beforeDispatch)

    private suspend fun all(method: String, extra: List<Pair<String, Any?>> = emptyList()): List<JsonValue> {
        val rows = mutableListOf<JsonValue>()
        val seen = mutableSetOf<String>()
        var cursor: String? = null
        do {
            val args = listOf("limit" to 100) + extra + listOfNotNull(cursor?.let { "cursor" to it })
            val page = call(method, obj(*args.toTypedArray()))
            rows += page.requiredArray("data")
            cursor = page.text("nextCursor")?.takeIf { it.isNotEmpty() }
            if (cursor != null && !seen.add(cursor)) throw RemoteSessionException("REMOTE_CURSOR_CYCLE")
        } while (cursor != null)
        return rows
    }

    override suspend fun workspaces(): List<RemoteWorkspace> {
        val projects = try { all("project/list") } catch (failure: RemoteRpcException) {
            if (failure.code !in setOf("METHOD_NOT_ALLOWED", "METHOD_NOT_FOUND", "method-not-found")) throw failure
            emptyList()
        }
        val discovered = projects.map { project ->
            val path = project.requiredArray("roots").firstOrNull()?.requiredText("path")
                ?: throw RemoteSessionException("REMOTE_INVALID_WORKSPACE")
            workspace(project.requiredText("id"), project.text("name") ?: path, path)
        }
        if (discovered.isNotEmpty()) return discovered
        // 无项目目录的宿主仍可从归档线程发现已经没有活跃会话的工作区。
        val threads = listOf(false, true).flatMap { archived -> all("thread/list", listOf("archived" to archived)) }
        return threads.map { thread ->
            val path = thread.requiredText("cwd")
            thread.nonBlankText("id")?.let { workingDirectories[it] = path }
            path
        }.distinct()
            .map { path -> workspace(path, path.substringAfterLast('/').ifEmpty { path }, path) }
    }

    private fun workspace(id: String, name: String, path: String) = RemoteWorkspace(AgentEndpoint(EndpointKey(
        RemoteServiceOrigin.fromCanonicalOrigin(channel.scope.origin), channel.scope.accountId,
        channel.scope.hostDeviceId, BackendId(backend), id), name, EndpointAvailability.AVAILABLE), path)

    override suspend fun sessions(workspace: RemoteWorkspace, page: PageRequest): RemoteSessionPage {
        // 活跃与归档目录有独立游标。活跃目录读完后从归档首屏继续。
        val cursor = page.cursor
        val archived = cursor?.startsWith(ARCHIVED_THREAD_CURSOR) == true
        val prefix = if (archived) ARCHIVED_THREAD_CURSOR else ACTIVE_THREAD_CURSOR
        if (cursor != null && !cursor.startsWith(prefix)) throw RemoteSessionException("CURSOR_EXPIRED")
        val nativeCursor = cursor?.removePrefix(prefix)?.takeIf { it.isNotEmpty() }
        val params = listOf(
            "limit" to page.limit.coerceAtMost(100), "cwd" to workspace.path,
            "sortKey" to "updated_at", "sortDirection" to "desc", "archived" to archived,
        ) + listOfNotNull(nativeCursor?.let { "cursor" to it })
        val result = call("thread/list", obj(*params.toTypedArray()))
        val items = result.requiredArray("data").map { row(it, workspace.path).copy(archived = archived) }
        val next = result.text("nextCursor")?.takeIf { it.isNotEmpty() }?.let { prefix + it }
            ?: ARCHIVED_THREAD_CURSOR.takeUnless { archived }
        return RemoteSessionPage(items, next)
    }

    private fun row(value: JsonValue, path: String) = RemoteSessionRow(value.requiredText("id"),
        with(com.openandroidintelligence.conversation.sanitizer.ContextInjectionFilter) {
            value.text("name")?.let(::sanitizeTitleText) ?: sanitizeSummaryText(value.text("preview"))
        },
        secondsMillis(value, "createdAt"), secondsMillis(value, "updatedAt"), value.flag("archived") == true,
        value.text("model")?.let { RemoteModelSelection(ModelKey(it, "codex"), value.text("reasoningEffort")) }
    ).also { workingDirectories[it.id] = value.text("cwd")?.takeIf(String::isNotBlank) ?: path }

    override suspend fun create(workspace: RemoteWorkspace): RemoteSessionRow {
        val readOrder = permissionPresets.beginRead()
        val result = call("thread/start", obj("cwd" to workspace.path))
        val thread = result.at("thread") ?: throw RemoteSessionException("REMOTE_INVALID_SESSION")
        val created = row(thread, workspace.path)
        permissionPresets.recordRead(created.id, codexPermissionPreset(result), readOrder)
        // 原生 thread/start 的模型和推理强度可以和 thread 并列返回。
        val model = result.nonBlankText("model")?.let { RemoteModelSelection(
            ModelKey(it, backend), result.nonBlankText("reasoningEffort") ?: created.model?.effortId,
        ) } ?: created.model
        return created.copy(model = model)
    }

    override suspend fun history(sessionId: String, page: PageRequest): RemoteHistoryPage {
        val params = mutableListOf<Pair<String, Any?>>("threadId" to nativeThread(sessionId), "maxMessages" to page.limit.coerceIn(1, 200))
        page.cursor?.let { cursor ->
            val parsed = com.openandroidintelligence.gateway.remote.protocol.RemoteWireJson.parse(cursor)
            params += "throughSeq" to (parsed.number("throughSeq") ?: throw RemoteSessionException("CURSOR_EXPIRED"))
            params += "beforeSeq" to (parsed.number("beforeSeq") ?: throw RemoteSessionException("CURSOR_EXPIRED"))
        }
        val readOrder = permissionPresets.beginRead()
        val result = call("dsh/sessionHistory", obj(*params.toTypedArray()), transfer = true)
        val history = codexHistoryPage(result, isLatestPage = page.cursor == null).withCodexArchiveBodies(result, sessionId)
        permissionPresets.recordRead(sessionId, codexPermissionPreset(result), readOrder)
        return history
    }

    override fun follow(sessionId: String): Flow<JsonValue> {
        val thread = nativeThread(sessionId)
        val decoder = permissionFrameDecoder { frame ->
            // 只接收当前订阅的实时设置。早先发出的历史读取不能覆盖此处更新。
            codexLivePermission(frame, thread)?.let { permissionPresets.recordSelection(thread, it) }
        }
        return wire.stream({ id -> obj("streamId" to id, "threadId" to thread) }, decoder = decoder)
    }

    override fun followWithApprovalSource(sessionId: String, questionControls: Flow<JsonValue>?): Flow<RemoteFollowFrame> =
        super.followWithApprovalSource(sessionId, questionControls)
            .withQuestions(supportsAgentQuestions, CodexQuestionAdapter(sessionId, channel)::acceptLive)

    private fun nativeThread(id: String): String =
        id.takeIf { it.isNotBlank() } ?: throw RemoteSessionException("REMOTE_INVALID_SESSION")

    override suspend fun prompt(sessionId: String, requestId: String, content: List<JsonValue>, model: RemoteModelSelection?): JsonValue =
        sendPrompt(sessionId, content, model)

    override suspend fun dispatchPrompt(
        sessionId: String, requestId: String, content: List<JsonValue>, model: RemoteModelSelection?,
        beforeDispatch: suspend () -> Unit,
    ): JsonValue = sendPrompt(sessionId, content, model, beforeDispatch)

    private suspend fun sendPrompt(
        sessionId: String, content: List<JsonValue>, model: RemoteModelSelection?,
        beforeDispatch: (suspend () -> Unit)? = null,
    ): JsonValue {
        val readOrder = permissionPresets.beginRead()
        val resumed = call("thread/resume", obj("threadId" to sessionId))
        permissionPresets.recordRead(sessionId, codexPermissionPreset(resumed), readOrder)
        return startResumedTurn(sessionId, content, model, beforeDispatch)
    }

    private suspend fun startResumedTurn(
        sessionId: String, content: List<JsonValue>, model: RemoteModelSelection?, beforeDispatch: (suspend () -> Unit)?,
    ): JsonValue {
        val params = listOf("threadId" to sessionId, "input" to content) + listOfNotNull(
            model?.key?.modelId?.let { "model" to it }, model?.effortId?.let { "effort" to it })
        return call("turn/start", obj(*params.toTypedArray()), transfer = content.any { it.text("type") == "image" },
            beforeDispatch = beforeDispatch)
    }

    override suspend fun readQuickControlSnapshot(sessionId: String): SessionQuickControlSnapshot =
        SessionQuickControlSnapshot(permission = codexPermissionState(permissionPresets[sessionId]))

    override fun observeQuickControl(sessionId: String): Flow<RemoteQuickControlUpdate> =
        permissionPresets.observe(sessionId).map { RemoteQuickControlUpdate.PermissionUpdated(codexPermissionState(it)) }

    // 旧草稿仍可能携带预选。固定 Host 没有权限选项目录，必须在派发前明确拒绝。
    override suspend fun selectPermissionPreset(sessionId: String, preset: String): SessionPermissionState =
        throw RemoteSessionException("REMOTE_INVALID_PERMISSION_PRESET", deliveryOutcome = RemoteDeliveryOutcome.NOT_SENT)

    override suspend fun steer(sessionId: String, generationId: String, requestId: String, text: String): JsonValue =
        call("turn/steer", obj("threadId" to sessionId, "expectedTurnId" to generationId,
            "input" to listOf(obj("type" to "text", "text" to text))))
    override suspend fun interrupt(sessionId: String, generationId: String): JsonValue =
        call("turn/interrupt", obj("threadId" to sessionId, "turnId" to generationId))
    override suspend fun respond(sessionId: String, handle: String, allow: Boolean): JsonValue =
        channel.invoke("codex.app.respond", obj("requestHandle" to handle, "decision" to if (allow) "accept" else "decline"))

    override suspend fun commands(sessionId: String?) = workspaceSkills(sessionId?.let(workingDirectories::get))

    internal suspend fun workspaceSkills(cwd: String?): AgentCommandCatalog {
        if (SessionCapability.SKILL_COMMANDS !in capabilities) return RemoteCommandCatalog.empty
        val params = if (cwd == null) obj() else obj("cwds" to listOf(cwd))
        return RemoteCommandCatalog.optional("skills/list") {
            RemoteCommandCatalog.decodeSkills(RemoteCommandCatalog.checkedReply(call("skills/list", params)))
        }
    }

    internal suspend fun modelDirectory(): RemoteModelCatalog {
        val efforts = linkedMapOf<ModelKey, List<ReasoningEffortOption>>()
        val defaultEfforts = linkedMapOf<ModelKey, String>()
        val reportedDefaults = mutableListOf<RemoteModelSelection>()
        val models = all("model/list", listOf("includeHidden" to false)).filter { it.flag("hidden") != true }.map { value ->
            val key = ModelKey(value.text("model") ?: value.requiredText("id"), "codex")
            efforts[key] = value.requiredArray("supportedReasoningEfforts").map { effort ->
                val id = effort.requiredText("reasoningEffort")
                ReasoningEffortOption(id, id)
            }
            val effort = value.nonBlankText("defaultReasoningEffort")?.takeIf { id ->
                efforts.getValue(key).any { it.id == id }
            }
            if (effort != null) defaultEfforts[key] = effort
            // 多条互相矛盾的默认模型不替宿主裁决。
            if (value.flag("isDefault") == true) reportedDefaults += RemoteModelSelection(key, effort)
            SessionModelOption(key, value.text("displayName") ?: key.modelId)
        }
        return RemoteModelCatalog(models, efforts, reportedDefaults.distinct().singleOrNull(), defaultEfforts)
    }

    /** 新线程尚未轮转，创建回执优先于全局默认，避免 thread/read 对未落盘线程返回错误。 */
    internal suspend fun modelsForDraft(row: RemoteSessionRow): RemoteModelCatalog {
        val directory = modelDirectory()
        return directory.copy(selected = row.model ?: directory.selected)
    }

    override suspend fun models(sessionId: String): RemoteModelCatalog {
        val directory = modelDirectory()
        val thread = call("thread/read", obj("threadId" to sessionId, "includeTurns" to false)).at("thread")
            ?: throw RemoteSessionException("REMOTE_INVALID_SESSION")
        val selected = thread.text("model")?.let { RemoteModelSelection(ModelKey(it, "codex"), thread.text("reasoningEffort")) }
        return directory.copy(selected = selected)
    }

    override suspend fun selectModel(sessionId: String, selection: RemoteModelSelection): RemoteModelSelection {
        if (models(sessionId).availableCodexSelection(selection) != selection) {
            throw RemoteSessionException("REMOTE_MODEL_UNAVAILABLE")
        }
        // 点选只校验目录和线程。下一次 turn/start 才应用 model 与 effort。
        return selection
    }

    override suspend fun rename(sessionId: String, title: String) {
        val threadId = nativeThread(sessionId)
        val name = title.trim()
        // 原生改名回执为空对象，必须从同一线程读回已保存的名称。
        call("thread/name/set", obj("threadId" to threadId, "name" to name))
            .checkedThreadWrite("REMOTE_RENAME_NOT_CONFIRMED")
        val thread = call("thread/read", obj("threadId" to threadId)).at("thread")
        if (thread?.text("id") != threadId || thread.text("name") != name) {
            throw RemoteSessionException("REMOTE_RENAME_NOT_CONFIRMED")
        }
    }

    override suspend fun archive(sessionId: String, archived: Boolean) {
        val threadId = nativeThread(sessionId)
        val result = call(if (archived) "thread/archive" else "thread/unarchive", obj("threadId" to threadId))
            .checkedThreadWrite("REMOTE_ARCHIVE_NOT_CONFIRMED")
        if (!archived && result.at("thread")?.text("id") != threadId) {
            throw RemoteSessionException("REMOTE_ARCHIVE_NOT_CONFIRMED")
        }
    }

    /** 空对象是有效回执。明确拒绝时保留宿主原因，不能用后续读到的旧值覆盖失败。 */
    private fun JsonValue.checkedThreadWrite(fallback: String): JsonValue {
        val result = objectValue()
        val error = result.at("error")?.takeUnless { it == JsonValue.JNull }
        if (result.flag("ok") == false || error != null) {
            val failure = remoteConversationFailure(result, fallback)
            throw RemoteSessionException(failure.code ?: fallback, failure, RemoteDeliveryOutcome.REJECTED)
        }
        return result
    }
}

internal fun RemoteModelCatalog.availableCodexSelection(selection: RemoteModelSelection): RemoteModelSelection? {
    if (models.none { it.key == selection.key }) return null
    val effort = selection.effortId
    return if (effort == null || efforts[selection.key].orEmpty().any { it.id == effort }) selection
        else selection.copy(effortId = null)
}

internal fun codexHistoryPage(result: JsonValue, isLatestPage: Boolean): RemoteHistoryPage {
    val page = sessionHistoryPage(result)
    val lastRecordSeq = page.records.lastOrNull()?.at("event")?.number("seq")
    // Host 的 cursor 指向完整日志末尾，nextTurn 是末轮序号，两者在旧页仍是会话级字段。
    if (!isLatestPage || lastRecordSeq == null || lastRecordSeq != page.revision) return page
    return page.copy(latestTurnNumber = result.number("nextTurn")?.takeIf { it > 0L })
}
