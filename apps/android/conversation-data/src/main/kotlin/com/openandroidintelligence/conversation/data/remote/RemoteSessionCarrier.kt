package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.gateway.remote.question.RemoteQuestionUpdate
import com.openandroidintelligence.gateway.remote.rpc.RemoteDeliveryOutcome
import com.openandroidintelligence.conversation.model.ConfirmedUnsentFailure
import com.openandroidintelligence.conversation.model.ConversationFailure
import com.openandroidintelligence.conversation.ports.AgentCommandCatalog
import com.openandroidintelligence.conversation.ports.PageRequest
import com.openandroidintelligence.conversation.remote.AgentEndpoint
import com.openandroidintelligence.conversation.remote.AgentTeamSnapshot
import com.openandroidintelligence.conversation.remote.BackgroundJobItem
import com.openandroidintelligence.conversation.remote.ModelKey
import com.openandroidintelligence.conversation.remote.PermissionPresetOption
import com.openandroidintelligence.conversation.remote.ReasoningEffortOption
import com.openandroidintelligence.conversation.remote.SessionCapability
import com.openandroidintelligence.conversation.remote.SessionModelOption
import com.openandroidintelligence.conversation.remote.SessionPermissionState
import com.openandroidintelligence.conversation.remote.SessionQuickControlSnapshot
import com.openandroidintelligence.conversation.remote.SessionTaskItem
import com.openandroidintelligence.conversation.remote.SubagentSummary
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcChannel
import com.openandroidintelligence.gateway.schema.Json
import com.openandroidintelligence.gateway.schema.JsonValue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.shareIn

/** 原生后端保留独立的网络方法，只有进入聊天领域后才共享展示模型。 */
interface RemoteSessionCarrier {
    val channel: RemoteRpcChannel
    val backend: String
    val capabilities: Set<SessionCapability>
    /** 只读查询无法给出新会话选项时才允许在点新建后申请会话。 */
    val requiresSessionForDraftOptions: Boolean get() = false
    /** 只有已接通结构化提问的载体才进入问答状态流。 */
    val supportsAgentQuestions: Boolean get() = SessionCapability.AGENT_QUESTIONS in capabilities
    fun questionRemovals(onReady: () -> Unit): Flow<RemoteQuestionUpdate.Ended>? = null
    /** 全连接的控制帧由仓储共享。打开单个会话时单独请求其历史快照。 */
    fun questionControlFrames(): Flow<JsonValue>? = null
    /** 为一个仓储建立共用的连接订阅，返回按会话打开跟随流的入口。 */
    fun sessionFollows(scope: CoroutineScope): RemoteSessionFollows {
        val controls = questionControlFrames()?.shareIn(scope, SharingStarted.Lazily)
        return RemoteSessionFollows(open = { sessionId -> followWithApprovalSource(sessionId, controls) })
    }
    suspend fun workspaces(): List<RemoteWorkspace>
    suspend fun sessions(workspace: RemoteWorkspace, page: PageRequest): RemoteSessionPage
    suspend fun create(workspace: RemoteWorkspace): RemoteSessionRow
    suspend fun history(sessionId: String, page: PageRequest): RemoteHistoryPage
    fun follow(sessionId: String): Flow<JsonValue>
    fun followWithApprovalSource(sessionId: String, questionControls: Flow<JsonValue>? = null): Flow<RemoteFollowFrame> = flow {
        val source = RemoteApprovalSource { handle, allow -> respond(sessionId, handle, allow) }
        try {
            follow(sessionId).collect { emit(RemoteFollowFrame(it, source)) }
        } finally {
            source.close()
        }
    }
    /** 有预加载阶段的载体提供此动作，仓储先登记能够取消的本地轮次。 */
    val promptPreparation: (suspend (sessionId: String) -> Unit)? get() = null
    suspend fun prompt(sessionId: String, requestId: String, content: List<JsonValue>, model: RemoteModelSelection? = null): JsonValue
    /** 分块载体在最终提交前调用此动作，由仓储确认本轮仍可派发。 */
    suspend fun dispatchPrompt(
        sessionId: String, requestId: String, content: List<JsonValue>, model: RemoteModelSelection?,
        beforeDispatch: suspend () -> Unit,
    ): JsonValue {
        beforeDispatch()
        return prompt(sessionId, requestId, content, model)
    }
    suspend fun interrupt(sessionId: String, generationId: String): JsonValue
    suspend fun steer(sessionId: String, generationId: String, requestId: String, text: String): JsonValue =
        throw RemoteSessionException("STEERING_UNSUPPORTED")
    suspend fun respond(sessionId: String, handle: String, allow: Boolean): JsonValue
    suspend fun models(sessionId: String): RemoteModelCatalog
    suspend fun commands(sessionId: String?): AgentCommandCatalog? = null
    fun commandAnnouncements(workspace: RemoteWorkspace): Flow<RemoteCommandAnnouncement>? = null
    suspend fun selectModel(sessionId: String, selection: RemoteModelSelection): RemoteModelSelection
    suspend fun rename(sessionId: String, title: String): Unit = throw RemoteSessionException("RENAME_UNSUPPORTED")
    suspend fun archive(sessionId: String, archived: Boolean): Unit = throw RemoteSessionException("ARCHIVE_UNSUPPORTED")

    suspend fun readQuickControlSnapshot(sessionId: String): SessionQuickControlSnapshot = SessionQuickControlSnapshot()
    fun observeQuickControl(sessionId: String): Flow<RemoteQuickControlUpdate> = emptyFlow()
    /** 补读单独提供的权限目录，由调用方依据已确认的会话权限能力决定是否调用。 */
    suspend fun readPermissionOptions(sessionId: String): List<PermissionPresetOption> = emptyList()
    fun observeBackgroundJobs(sessionId: String): Flow<List<BackgroundJobItem>> = emptyFlow()
    fun followBackgroundJob(sessionId: String, jobId: String, fromOffset: Long? = null): Flow<RemoteBackgroundJobLogEvent> = emptyFlow()
    suspend fun killBackgroundJob(sessionId: String, jobId: String): Unit = throw RemoteSessionException("BACKGROUND_JOBS_UNSUPPORTED")
    suspend fun setAgentTeamsEnabled(sessionId: String, enabled: Boolean): Unit = throw RemoteSessionException("AGENT_TEAMS_UNSUPPORTED")
    suspend fun listSubagents(sessionId: String): List<SubagentSummary> = emptyList()
    suspend fun subagentHistory(parentSessionId: String, childSessionId: String, page: PageRequest = PageRequest()): RemoteHistoryPage =
        throw RemoteSessionException("AGENT_TEAMS_UNSUPPORTED")
    fun followSubagent(parentSessionId: String, childSessionId: String): Flow<JsonValue> = emptyFlow()
    suspend fun selectPermissionPreset(sessionId: String, preset: String): SessionPermissionState =
        throw RemoteSessionException("PERMISSION_PRESETS_UNSUPPORTED")
}

/** 快捷控制的完整快照或单个区域的更新。 */
sealed interface RemoteQuickControlUpdate {
    data class SnapshotUpdated(val snapshot: SessionQuickControlSnapshot) : RemoteQuickControlUpdate
    data class TasksUpdated(val tasks: List<SessionTaskItem>) : RemoteQuickControlUpdate
    data class AgentTeamUpdated(val team: AgentTeamSnapshot?) : RemoteQuickControlUpdate
    data class PermissionUpdated(val permission: SessionPermissionState?) : RemoteQuickControlUpdate
}

/** 后台任务日志的断点位置与新增内容。 */
data class RemoteBackgroundJobLogEvent(
    val openedFromOffset: Long? = null,
    val contentDelta: String = "",
    val truncatedBefore: Boolean = false,
    val lossy: Boolean = false,
    val nextOffset: Long? = null,
)

class RemoteSessionFollows(
    val open: (String) -> Flow<RemoteFollowFrame>,
    val restoreSharedSubscriptions: (() -> Unit)? = null,
)

data class RemoteWorkspace(val endpoint: AgentEndpoint, val path: String, val sessionIds: Set<String>? = null)
data class RemoteSessionRow(val id: String, val title: String, val createdAt: Long, val updatedAt: Long,
    val archived: Boolean = false, val model: RemoteModelSelection? = null)
data class RemoteCommandAnnouncement(val sessionId: String, val catalog: AgentCommandCatalog)
data class RemoteSessionPage(val items: List<RemoteSessionRow>, val nextCursor: String? = null)
/** 由 Android 载体按实际读取入口设置，不能由远端记录中的同名字段声明。 */
enum class RemoteHistoryOrigin { DEFAULT, ACP_SESSION_HISTORY, CODEX_SESSION_HISTORY }

data class RemoteHistoryPage(
    val records: List<JsonValue>,
    val nextCursor: String? = null,
    val revision: Long? = null,
    val activeGenerationId: String? = null,
    val activityKnown: Boolean = true,
    /** Codex Host 提供的末轮数字序号，仅在响应覆盖最新日志尾端时携带。 */
    val latestTurnNumber: Long? = null,
    val origin: RemoteHistoryOrigin = RemoteHistoryOrigin.DEFAULT,
    /** 宿主响应缺少历史时，时间线不能把空结果写成完整快照。 */
    val historyAvailable: Boolean = true,
    /** 依赖归档补全的记录位置，以及其中可独立核验的原始正文。 */
    internal val codexArchiveFallbackRecords: Map<Int, JsonValue?> = emptyMap(),
    /** 仅 Harness 首屏明确声明的活动轮次可接管中断身份。 */
    internal val explicitActiveGenerationId: String? = null,
    internal val windowActivity: Boolean? = null,
    internal val windowStartReached: Boolean? = null,
    internal val windowRecentTurnStartId: String? = null,
    internal val windowEarlierTurnStartIds: List<String> = emptyList(),
    /** 前台首屏裁掉的终态和归档候选，仅用于核对已有轮次或流式回复。 */
    internal val windowHarnessEvidence: List<JsonValue> = emptyList(),
)
data class RemoteModelSelection(val key: ModelKey, val effortId: String? = null)
data class RemoteModelCatalog(
    val models: List<SessionModelOption>,
    val efforts: Map<ModelKey, List<ReasoningEffortOption>>,
    val selected: RemoteModelSelection? = null,
    /** 仅保留宿主按模型明确发布且存在于选项中的默认强度。 */
    val defaultEfforts: Map<ModelKey, String> = emptyMap(),
)

open class RemoteSessionException(
    val code: String,
    val failure: ConversationFailure? = null,
    val deliveryOutcome: RemoteDeliveryOutcome? = null,
) : IllegalStateException(code), ConfirmedUnsentFailure {
    override val confirmedNotDelivered: Boolean get() = deliveryOutcome == RemoteDeliveryOutcome.NOT_SENT
}

/** 选中值未确认时仍需交付本次回读的目录，不能用旧选项填回已撤销的权限。 */
class RemotePermissionNotConfirmed(val readback: SessionPermissionState) :
    RemoteSessionException("REMOTE_PERMISSION_NOT_CONFIRMED")

internal fun obj(vararg pairs: Pair<String, Any?>): JsonValue.JObject = Json.of(linkedMapOf(*pairs)) as JsonValue.JObject
internal fun JsonValue.objectValue(): JsonValue.JObject = this as? JsonValue.JObject
    ?: throw RemoteSessionException("REMOTE_INVALID_RESPONSE")
internal fun JsonValue.at(key: String): JsonValue? = (this as? JsonValue.JObject)?.fields?.firstOrNull { it.first == key }?.second
internal fun JsonValue.text(key: String): String? = (at(key) as? JsonValue.JString)?.value
/** 读取并去除首尾空白的非空字符串；避免 JSON 空串 `""` 短路 `?:` 回退链。 */
internal fun JsonValue.nonBlankText(key: String): String? = text(key)?.trim()?.takeIf { it.isNotEmpty() }
internal fun JsonValue.requiredText(key: String): String = text(key)?.takeIf { it.isNotEmpty() }
    ?: throw RemoteSessionException("REMOTE_INVALID_RESPONSE")
internal fun JsonValue.number(key: String): Long? = (at(key) as? JsonValue.JNumber)?.raw?.toBigDecimalOrNull()?.longValueExact()
internal fun JsonValue.flag(key: String): Boolean? = (at(key) as? JsonValue.JBool)?.value
internal fun JsonValue.array(key: String): List<JsonValue>? = (at(key) as? JsonValue.JArray)?.items
internal fun JsonValue.requiredArray(key: String): List<JsonValue> = array(key)
    ?: throw RemoteSessionException("REMOTE_INVALID_RESPONSE")
internal fun JsonValue.listValue(): List<JsonValue> = (this as? JsonValue.JArray)?.items
    ?: throw RemoteSessionException("REMOTE_INVALID_RESPONSE")
internal fun JsonValue.stringValue(): String? = (this as? JsonValue.JString)?.value
internal fun millis(value: JsonValue, key: String): Long = value.number(key)
    ?: value.text(key)?.let { runCatching { java.time.Instant.parse(it).toEpochMilli() }.getOrNull() } ?: 0
internal fun secondsMillis(value: JsonValue, key: String): Long = value.number(key)?.let { Math.multiplyExact(it, 1_000) }
    ?: value.text(key)?.let { runCatching { java.time.Instant.parse(it).toEpochMilli() }.getOrNull() } ?: 0

/** 业务失败不能伪装成成功的空历史或空模型目录。 */
internal fun JsonValue.unwrapResult(): JsonValue {
    return when (flag("ok")) {
        true -> at("value") ?: JsonValue.JNull
        false -> {
            val errorCode = at("error")?.text("code") ?: "REMOTE_REQUEST_REJECTED"
            throw RemoteSessionException(errorCode, remoteConversationFailure(this), RemoteDeliveryOutcome.REJECTED)
        }
        null -> this
    }
}
