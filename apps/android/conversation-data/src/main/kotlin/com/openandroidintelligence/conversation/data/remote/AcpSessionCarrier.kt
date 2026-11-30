package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.conversation.ports.PageRequest
import com.openandroidintelligence.conversation.remote.*
import com.openandroidintelligence.conversation.sanitizer.ContextInjectionFilter
import com.openandroidintelligence.gateway.diagnostics.GatewayLog
import com.openandroidintelligence.gateway.remote.rpc.RemoteDeliveryOutcome
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcChannel
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcException
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcFailureOrigin
import com.openandroidintelligence.gateway.schema.JsonValue
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.mapNotNull

/** 各 ACP 后端直接走 agent.acp.*，后端标识不会因统一界面而丢失。 */
class AcpSessionCarrier(override val channel: RemoteRpcChannel, override val backend: String) : RemoteSessionCarrier {
    private val wire = RemoteCarrierWire(channel, "agent.acp")
    override val capabilities: Set<SessionCapability> = buildSet {
        if ("agent.acp.v1" in channel.capabilities && "agent.acp.$backend.v1" in channel.capabilities) {
            addAll(setOf(SessionCapability.LIST, SessionCapability.HISTORY, SessionCapability.CREATE,
                SessionCapability.SEND, SessionCapability.STREAM, SessionCapability.CANCEL, SessionCapability.APPROVAL,
                SessionCapability.MODEL_SELECTION, SessionCapability.EFFORT_SELECTION))
            if (backend == "opencode" && "agent.acp.opencode.archive.v1" in channel.capabilities) add(SessionCapability.ARCHIVE)
        }
    }
    private suspend fun call(method: String, params: JsonValue.JObject, transfer: Boolean = false): JsonValue =
        wire.call(obj("method" to method, "params" to params), transfer,
            if (method == "session/prompt") 10 * 60_000 else 30_000)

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
        return RemoteSessionRow(result.requiredText("sessionId"), "", 0, 0)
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
        return RemoteHistoryPage(if (backend == "pi") records.withPiHistorySources(sessionId) else records, activityKnown = false)
    }

    override fun follow(sessionId: String): Flow<JsonValue> = wire.stream(
        { id -> obj("streamId" to id, "sessionId" to sessionId) }, acceptsSessionId = sessionId)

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

    override suspend fun prompt(sessionId: String, requestId: String, content: List<JsonValue>, model: RemoteModelSelection?): JsonValue {
        val args = obj("sessionId" to sessionId, "backend" to backend, "prompt" to content)
        val withRequestId = JsonValue.JObject(args.fields + ("_meta" to obj("openandroidintelligence/clientRequestId" to requestId)))
        val transfer = content.any { it.text("type") == "image" }
        return try {
            call("session/prompt", withRequestId, transfer)
        } catch (failure: RemoteRpcException) {
            if (backend != "hermes" || !failure.isAcpParameterRejection()) throw failure
            // 旧 Host 在派发前拒绝扩展字段。只在收到这一明确回执后改用标准参数。
            call("session/prompt", args, transfer)
        }
    }

    private fun RemoteRpcException.isAcpParameterRejection(): Boolean {
        val remoteError = diagnostic ?: return false
        return origin == RemoteRpcFailureOrigin.REMOTE && deliveryOutcome == RemoteDeliveryOutcome.REJECTED &&
            code == "INVALID_MESSAGE" && remoteError.wireCode == "INVALID_MESSAGE" &&
            remoteError.fields.text("message") == "The ACP parameters are invalid."
    }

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
