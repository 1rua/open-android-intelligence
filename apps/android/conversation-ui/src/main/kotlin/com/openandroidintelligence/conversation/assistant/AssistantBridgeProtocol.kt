package com.openandroidintelligence.conversation.assistant

import com.openandroidintelligence.conversation.model.AgentQuestionCard
import com.openandroidintelligence.conversation.model.ApprovalChoice
import com.openandroidintelligence.conversation.model.ApprovalOptionStyle
import com.openandroidintelligence.conversation.model.AttachmentLocalState
import com.openandroidintelligence.conversation.model.ComposerState
import com.openandroidintelligence.conversation.model.GenerationState
import com.openandroidintelligence.conversation.model.NativeExecutionStatus

/**
 * 助理桥接协议 v2 的线上 DTO 与编解码。
 *
 * 与 v1 的 Messenger 状态相比，v2 的差异只有一处：状态里携带完整的
 * 时间线投影（执行步骤、审批卡、消息状态、附件元数据），而不是被裁成
 * `id/sender/text/streaming/attachments` 的摘要。协议仍然只传身份和投影，
 * 不传凭据、provider URI 或原始文件字节；文件变更投影可携带路径与差异文本，
 * 供接收方直接渲染变更摘要。
 *
 * 所有字段都是**可丢弃的投影**：解码失败或版本未知时返回 null，调用方保留
 * 上一帧，而不是把坏数据当成"未连接"或"空对话"。
 */
const val ASSISTANT_BRIDGE_VERSION = 2

/**
 * 助手桥接命令允许出现的 Bundle 键（协议字段封闭）。
 *
 * 两端（助理进程的 `AssistantBridgeClient`、主进程的 `AssistantBridgeService`）都必须
 * 引用这**同一份**集合：任何一侧新增字段而另一侧没同步，命令会被整条丢弃，表现为
 * 「点了没反应」，很难在真机上定位。测试也直接断言这份集合，避免手写白名单漂移。
 */
val ASSISTANT_BRIDGE_ALLOWED_KEYS: Set<String> = setOf(
    "version", "token", "command", "text", "content", "size",
    "durationMs", "mediaType", "draftId", "approvalId", "choice", "target", "visible",
    "uris", "count",
    // 交接请求代次：回执必须能对应到「这一次」请求，否则上一轮的终态会被当成这一轮的结果。
    "handoffId", "deadlineElapsedRealtimeMs", "sendRequestId",
    // 屏幕/拍照附件的展示文件名：主进程原先硬编码「assist-screen.png」，
    // 拍照来源需要区分，否则相册里会同时出现多张同名不同内容的图。
    "filename",
    ASSISTANT_QUESTION_PAYLOAD_KEY,
    ASSISTANT_READING_PROGRESS_PAYLOAD_KEY,
)

/**
 * 交接时等待未就绪附件（上传/校验中）完成的上限。
 *
 * 规格 §3.4：交接只接管已 `VERIFIED` 的附件；仍有附件在传时必须等它完成（有上限），
 * 超时按严格交接处理。3 秒足以覆盖正常大小的图片/文件，又不会让用户觉得上滑没反应。
 */
const val ASSISTANT_HANDOFF_ATTACHMENT_WAIT_MILLIS = 3_000L

/**
 * 浮层等待主进程交接回执的上限。
 *
 * 必须**大于**服务端的 [ASSISTANT_HANDOFF_ATTACHMENT_WAIT_MILLIS]，否则服务端还在等
 * 附件时浮层就先把结果判成超时，用户看到的就不是真实原因。
 */
const val ASSISTANT_HANDOFF_RESULT_TIMEOUT_MILLIS = 5_000L

/** 单条消息正文被预算截断时插入的固定标记；接收方据此显示"已截断"。 */
const val TEXT_TRUNCATION_MARKER = "\n\n…[内容已截断]…\n\n"

/** 用户消息的 sender 字面量（协议既有取值，不做改名）。 */
private const val SENDER_USER = "user"

internal const val THEME_SYSTEM = "SYSTEM"

internal const val DEFAULT_PALETTE = "EMBER"

internal const val APPROVAL_WAITING = "WAITING"

internal const val APPROVAL_TEXT_ONLY = "TEXT_ONLY"

internal const val APPROVAL_SUBMITTING_PREFIX = "SUBMITTING:"

internal const val APPROVAL_RESOLVED_PREFIX = "RESOLVED:"

/** 一条时间线的线上投影；只包含渲染所需的字段。 */
data class AssistantTimelineEntryDto(
    val id: String = "",
    val sender: String = "",
    val text: String = "",
    val streaming: Boolean = false,
    val textTruncated: Boolean = false,
    val attachments: List<AssistantAttachmentDto> = emptyList(),
    val executionSteps: List<AssistantExecutionStepDto> = emptyList(),
    val approval: AssistantApprovalDto? = null,
    /** `AgentMessageStatus.wireValue`；未知值解码为 null。 */
    val messageStatus: String? = null,
    val submissionFailureCode: String? = null,
    val clientMessageId: String? = null,
    val localPlaceholder: Boolean = false,
    /**
     * 该条消息所属的生成任务身份。
     *
     * 不能省略：渲染层的执行段入口以 `generationId` 非空为门槛
     * （`TimelineDisplay.build()`），缺它时工具卡与思考过程整体退化，
     * 最终只剩下一条空气泡。
     */
    val generationId: String? = null,
    /** 该行是「宿主工具调用事实」而不是一条消息；与 `conversation-domain` 的同名字段对应。 */
    val executionFact: Boolean = false,
    /** 该执行段所属任务的明确状态名；未知值解码为 null，不伪造终态。 */
    val executionGenerationState: String? = null,
    /** 仅用于当前页面呈现，不进入消息持久化。 */
    val presentationOrigin: String? = null,
    val presentationRevision: Long = 0L,
    val reasoning: List<AssistantReasoningDto> = emptyList(),
    val timelineSteps: List<AssistantTimelineStepDto> = emptyList(),
    val orderSequence: Long? = null,
    val toolPresentationOrigins: Map<String, String> = emptyMap(),
    val snapshotTextLength: Int = 0,
    val historySequence: Long? = null,
    val replyPhase: String? = null,
    val failureDiagnostic: Boolean = false,
)

data class AssistantReasoningDto(val id: String, val text: String, val bodyOffset: Int, val complete: Boolean)

data class AssistantTimelineStepDto(
    val kind: String,
    val stepId: String,
    val bodyOffset: Int = 0,
    val orderIndex: Int = 0,
    val text: String = "",
    val complete: Boolean = true,
    val tool: AssistantExecutionStepDto? = null,
)

/**
 * 附件元数据。
 *
 * [localKey] 是**本进程**定位本地字节的键（当前取附件草稿 ID）；线上不传
 * 缩略图、原图或文件路径。字节由各进程自己的媒体端口读取。
 */
data class AssistantAttachmentDto(
    val draftId: String = "",
    val filename: String = "",
    val mediaType: String = "",
    val isImage: Boolean = false,
    val localKey: String = "",
    /** `AttachmentLocalState` 名；未知值解码为 `PENDING`。 */
    val localState: String = AttachmentLocalState.PENDING.name,
)

/** 一次工具调用；[status] 是 `NativeExecutionStatus` 名。 */
data class AssistantExecutionStepDto(
    val stepId: String = "",
    val toolName: String = "",
    val status: String = NativeExecutionStatus.UNKNOWN.name,
    val arguments: String = "",
    val output: String? = null,
    /**
     * 步骤自身的修订号。
     *
     * 宿主会为同一步骤推送多次快照；接收方靠它判断「这一帧更新」，缺它就只能按到达
     * 顺序接受，迟到的 RUNNING 快照会覆盖已完成的结论。
     */
    val revision: Long = 0L,
    /** 步骤调用所在的源消息身份；用于把步骤放回真实位置，而不是凭时间猜。 */
    val sourceMessageId: String? = null,
    /** 原调用事件时间（毫秒）；结果更新不得改写调用位置。 */
    val occurredAt: Long? = null,
    /** 同一会话/回合内的单调到达顺序号。 */
    val orderSequence: Long? = null,
    /** 当前步骤关联的文件变更；旧报文缺失时为空列表。 */
    val fileChanges: List<AssistantFileChangeDto> = emptyList(),
)

/** 一个审批选项；意图（[choice]）与样式分开，样式只是展示提示。 */
data class AssistantApprovalOptionDto(
    val choice: String = ApprovalChoice.UNKNOWN.wireValue,
    val label: String? = null,
    val style: String = ApprovalOptionStyle.NEUTRAL.wireValue,
)

/**
 * 一张审批卡。
 *
 * [state] 是封闭的生命周期 token：
 * - `WAITING`
 * - `SUBMITTING:<choice wire>`（保留用户按下的档位）
 * - `RESOLVED:<outcome wire>`（Gateway 已裁决）
 * - `TEXT_ONLY`
 *
 * 未知 token 按 `WAITING` 处理：卡片仍可显示，但不会伪造一个已裁决结果。
 */
data class AssistantApprovalDto(
    val approvalId: String = "",
    val state: String = APPROVAL_WAITING,
    val command: String = "",
    val reason: String = "",
    val expiresAt: Long = 0L,
    val options: List<AssistantApprovalOptionDto> = emptyList(),
)

internal fun AssistantApprovalDto.isActionable(): Boolean =
    state == APPROVAL_WAITING || state.startsWith(APPROVAL_SUBMITTING_PREFIX)

/** 当前账号投影；不含凭据。 */
data class AssistantAccountDto(
    val profileId: String = "",
    val accountId: String = "",
    val agentName: String = "",
)

/** 一次性提示；[code] 是稳定诊断码，[message] 是已本地化文案。 */
data class AssistantNoticeDto(
    val code: String = "",
    val message: String = "",
)

/** 外观偏好；与主进程保存的设置一一对应。 */
data class AssistantAppearanceDto(
    val theme: String = THEME_SYSTEM,
    val dynamicColor: Boolean = true,
    val palette: String = DEFAULT_PALETTE,
    val reduceMotion: Boolean = false,
    val streamingHapticFeedback: Boolean = true,
)

/** 主进程按同一个会话令牌和请求代次暂存、消费和回执。 */
data class AssistantHandoffKey(val sessionToken: String, val handoffId: String) {
    fun isValid(): Boolean = listOf(sessionToken, handoffId).all { value ->
        value.isNotBlank() && value.length <= 128 && value.none { it == '/' || it.isWhitespace() }
    }

    companion object {
        const val EXTRA_SESSION_TOKEN = "com.openandroidintelligence.assistant.SESSION_TOKEN"
        const val EXTRA_HANDOFF_ID = "com.openandroidintelligence.assistant.HANDOFF_ID"
    }
}

/** 交接状态，与 [AssistantHandoffDto.state] 的线上字面量一一对应。 */
enum class AssistantHandoffState(val wireValue: String) {
    /** 主进程正在接管；客户端应继续等待回执。 */
    PENDING("PENDING"),

    /** 草稿与附件仍由助手持有，主工作台可在期限内确认接管。 */
    PREPARED("PREPARED"),

    /** 主工作台已经确认接管，可以关闭浮层。 */
    ACCEPTED("ACCEPTED"),

    /** 主进程拒绝（未连接、账号/Agent 不一致等）；[AssistantHandoffDto.reason] 是原因原文。 */
    REJECTED("REJECTED"),
    ;

    companion object {
        fun of(value: String?): AssistantHandoffState? = entries.firstOrNull { it.wireValue == value }
    }
}

/**
 * 一次交接尝试的结果。
 *
 * 属于**状态**投影而不是命令字段：交接是主进程发起的动作，客户端只读结果。
 * 没有这个字段的旧帧解码为 null（= 尚未请求过），不能用默认值伪造一次成功的交接。
 */
data class AssistantHandoffDto(
    /**
     * 本次回执对应的请求代次。
     *
     * 客户端每次上滑都会带一个新的 `handoffId`，回执原样带回。**没有代次就不能比较**：
     * 上一轮的 REJECTED 会留在状态帧里，下一轮请求的 `collect` 会立刻重放它并把本轮
     * 判成失败，随后真正的 ACCEPTED 被忽略——主进程已经接管草稿，浮层却停在失败状态。
     * 空字符串表示旧主进程不认识这个字段，此时调用方退回「只看终态」的宽容策略。
     */
    val handoffId: String = "",
    val state: String = AssistantHandoffState.PENDING.wireValue,
    /** 已本地化的原因；ACCEPTED/PENDING 时为空。 */
    val reason: String = "",
    /** 准备交接的远端会话，尚未产生会话时为 null。 */
    val conversationId: String? = null,
    /** 交接目标身份：助手据此构造打开主 App 的深链，不需要额外的命令字段。 */
    val profileId: String = "",
    val accountId: String = "",
    val agentId: String? = null,
    /** 未能随草稿迁移的附件数（仍在上传/校验或超出上限）；0 表示全部带过去了。 */
    val skippedAttachments: Int = 0,
)

/**
 * 助理进程可见的完整状态。
 *
 * [revision] 单调递增，供接收方丢弃乱序帧；[timelineTruncated] 表示
 * **时间线条目被整个丢弃过**（单条正文截断由每条自己的 `textTruncated` 标记）。
 */
data class AssistantStateDto(
    val version: Int = ASSISTANT_BRIDGE_VERSION,
    val revision: Long = 0L,
    val connected: Boolean = false,
    val account: AssistantAccountDto? = null,
    val sessionId: String? = null,
    val generation: String = GenerationState.IDLE.name,
    val composer: String = ComposerState.EDITING.name,
    val creatingThread: Boolean = false,
    val draft: String = "",
    val activeThread: String? = null,
    val timeline: List<AssistantTimelineEntryDto> = emptyList(),
    val timelineTruncated: Boolean = false,
    val attachments: List<AssistantAttachmentDto> = emptyList(),
    val notice: AssistantNoticeDto? = null,
    val appearance: AssistantAppearanceDto = AssistantAppearanceDto(),
    /** 最近一次交接尝试的结果；从未请求过时为 null（旧帧同样为 null）。 */
    val handoff: AssistantHandoffDto? = null,
    val generationId: String? = null,
    val sessionReady: Boolean = connected,
    val sendReceipt: AssistantSendReceiptDto? = null,
    val turnFileChangesByGeneration: Map<String, AssistantTurnFileChangeSummaryDto> = emptyMap(),
    val questionNavigationEpoch: Long? = null,
    val agentQuestions: List<AgentQuestionCard> = emptyList(),
    val agentQuestionsTruncated: Boolean = false,
    /** 线上预算省略了无法安全展示的正文或其他状态。 */
    val bridgeContentOmitted: Boolean = false,
    /** 草稿或附件未完整投影，不能使用当前浮层编辑或发送。 */
    val bridgeComposerOmitted: Boolean = false,
    /** 当前会话的事件订阅失败，可请求重新加载时间线。 */
    val canRetryTimeline: Boolean = false,
    /** 仅供发送端分配正文，不写入助手帧。 */
    val recentLiveTurnFileChangeGenerationIds: List<String> = emptyList(),
    /** 当前共享会话是否还有附件名额，旧帧缺省为 null。 */
    val attachmentSlotAvailable: Boolean? = null,
    /** 当前活动会话的本机显示位置。旧桥接帧不包含此字段。 */
    val reading: AssistantReadingState? = null,
)
