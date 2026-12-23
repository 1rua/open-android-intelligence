package com.openandroidintelligence.assistant

import androidx.compose.runtime.Immutable
import android.content.Context
import androidx.annotation.StringRes
import com.openandroidintelligence.conversation.assistant.AssistantAttachmentDto
import com.openandroidintelligence.conversation.assistant.AssistantReadingState
import com.openandroidintelligence.conversation.assistant.AssistantReadingTarget
import com.openandroidintelligence.conversation.assistant.AssistantStateDto
import com.openandroidintelligence.conversation.assistant.AssistantAccountDto
import com.openandroidintelligence.conversation.assistant.TEXT_TRUNCATION_MARKER
import com.openandroidintelligence.ui.resources.R as UiR
import com.openandroidintelligence.conversation.assistant.AssistantHandoffDto
import com.openandroidintelligence.conversation.assistant.AssistantSendReceiptDto
import com.openandroidintelligence.conversation.assistant.decodeState
import com.openandroidintelligence.conversation.assistant.decodeTimeline
import com.openandroidintelligence.conversation.assistant.decodeTurnFileChanges
import com.openandroidintelligence.conversation.model.AgentQuestionCard
import com.openandroidintelligence.conversation.model.GenerationState
import com.openandroidintelligence.conversation.model.MAX_COMPOSER_ATTACHMENTS
import com.openandroidintelligence.conversation.model.TurnFileChangeSummary
import com.openandroidintelligence.conversation.state.TimelineEntry

/**
 * 助理进程可见的会话状态（桥接协议 v2）。
 *
 * 字段与主进程 `AssistantBridgeService.publish` 发布的 v2 状态一一对应；这里只读，
 * 不回写、不扩字段。线上 JSON 的解码与时间线还原交给 conversation-ui 的
 * `AssistantBridgeProtocol`：版本不符或坏帧返回 null，调用方保留上一帧。
 *
 * 以下状态由本进程维护：
 * - [bridgeAvailable]：`bindService` 是否成功、连接是否仍在；
 * - [draftReplayPending]：本地草稿仍需确认或同步；
 * - [advisory]：系统是否提供了截图、附件编码是否失败等一次性提示。
 *
 * 没有任何字段是"演示数据"：未连接时 [timeline] 就是空列表，界面必须如实渲染
 * 未连接引导，不能编造对话内容。
 */
@Immutable
internal data class AssistantState(
    val bridgeAvailable: Boolean = true,
    val connected: Boolean = false,
    val sessionReady: Boolean = connected,
    val acceptedSendRequestId: String? = null,
    val sendReceipt: AssistantSendReceiptDto? = null,
    /** 当前账号投影；未连接或账号不匹配时为 null。不含凭据。 */
    val account: AssistantAccount? = null,
    /** 当前会话身份；服务端在每次 `session.new` 时更换。 */
    val sessionId: String? = null,
    /** 状态帧序号：接收方据此丢弃乱序帧。 */
    val revision: Long = 0L,
    val generation: String = AssistantGeneration.IDLE,
    val generationId: String? = null,
    val draft: String = "",
    val draftReplayPending: Boolean = false,
    /** 当前活动对话的身份；时间线缓存与执行耗时按它隔离。 */
    val activeThread: String? = null,
    /** 当前活动会话的时间线投影（旧 → 新）。 */
    val timeline: List<TimelineEntry> = emptyList(),
    /** 时间线条目是否被线上预算整体丢弃过；单条正文截断见各条自身标记。 */
    val timelineTruncated: Boolean = false,
    val questionNavigationEpoch: Long? = null,
    val agentQuestions: List<AgentQuestionCard> = emptyList(),
    val agentQuestionsTruncated: Boolean = false,
    val bridgeContentOmitted: Boolean = false,
    val bridgeComposerOmitted: Boolean = false,
    val canRetryTimeline: Boolean = false,
    /**
     * 当前草稿里已加入的附件元数据（旧 → 新）。
     *
     * 元数据与有界缩略图分开接收；缩略图按附件 ID 从本进程的
     * [AssistantLocalPreviews] 取回，取不到时界面按媒体类型显示图标。
     */
    val attachments: List<AssistantAttachmentDto> = emptyList(),
    val notice: String = "",
    /** 最近一次交接尝试的结果；从未请求过（或旧帧）时为 null。 */
    val handoff: AssistantHandoffDto? = null,
    val advisory: String? = null,
    /** 主进程下发的已保存外观；首帧到达前为 null，由调用方回落到本地偏好。 */
    val appearance: AssistantAppearance? = null,
    val turnFileChangesByGeneration: Map<String, TurnFileChangeSummary> = emptyMap(),
    val attachmentSlotAvailable: Boolean? = null,
    val reading: AssistantReadingState? = null,
    val readingIncompleteKeys: Set<String> = emptySet(),
    val readingIncompleteThoughtKeys: Set<String> = emptySet(),
) {
    /** 优先使用主进程的剩余名额，旧帧沿用可见附件数判断。 */
    val canAddAttachment: Boolean get() = attachmentSlotAvailable ?: (attachments.size < MAX_COMPOSER_ATTACHMENTS)

    /**
     * 当前生成状态的强类型投影。
     *
     * `generation` 是线上字面量；渲染层（执行段折叠、流式光标）需要枚举才能判断终态。
     * 未知字面量折成 null，宁可「不知道结论」也不猜成已完成或失败。
     */
    val generationState: GenerationState?
        get() = GenerationState.entries.firstOrNull { it.name == generation }

    /** 主进程只在「桥接可用且已连接当前账号」时才允许读写对话内容。 */
    val canInteract: Boolean get() = bridgeAvailable && connected && sessionReady

    /** 本地草稿仍需确认或同步时延后交接，主进程已有的草稿可通过精简帧交接。 */
    val canHandoff: Boolean get() = bridgeAvailable && !draftReplayPending

    val isGenerating: Boolean
        get() = generation == AssistantGeneration.QUEUED ||
            generation == AssistantGeneration.RUNNING ||
            generation == AssistantGeneration.CANCEL_REQUESTED

    val isStopping: Boolean get() = generation == AssistantGeneration.CANCEL_REQUESTED

    val hasUnknownOutcome: Boolean
        get() = generation == AssistantGeneration.OUTCOME_UNKNOWN
}

/** 当前账号投影；只含身份，不含凭据。 */
@Immutable
internal data class AssistantAccount(
    val profileId: String,
    val accountId: String,
    val agentName: String,
)

/** 主进程 JSON 里的生成状态名（与 `GenerationState` 枚举名一致）。 */
internal object AssistantGeneration {
    const val IDLE = "IDLE"
    const val QUEUED = "QUEUED"
    const val RUNNING = "RUNNING"
    const val CANCEL_REQUESTED = "CANCEL_REQUESTED"
    const val OUTCOME_UNKNOWN = "OUTCOME_UNKNOWN"
}

/**
 * 解析主进程发布的 v2 状态 JSON。
 *
 * 解析失败、根不是对象或版本不是 v2 时返回 null，而不是用默认值冒充一次成功的状态
 * 更新：调用方据此保留上一帧，不把坏数据渲染成"未连接"或"空对话"。
 */
internal fun parseAssistantState(payload: String): AssistantState? {
    // 解码只做一次：状态帧在流式输出期间很频繁，大帧重复解析会落在主线程上。
    val dto = decodeState(payload) ?: return null
    val timeline = decodeTimeline(dto)
    return AssistantState(
        connected = dto.connected,
        sessionReady = dto.sessionReady,
        sendReceipt = dto.sendReceipt,
        account = dto.account?.toAssistantAccount(),
        sessionId = dto.sessionId,
        revision = dto.revision,
        generation = dto.generation,
        generationId = dto.generationId,
        draft = dto.draft,
        activeThread = dto.activeThread,
        questionNavigationEpoch = dto.questionNavigationEpoch,
        agentQuestions = dto.agentQuestions,
        agentQuestionsTruncated = dto.agentQuestionsTruncated,
        bridgeContentOmitted = dto.bridgeContentOmitted,
        bridgeComposerOmitted = dto.bridgeComposerOmitted,
        canRetryTimeline = dto.canRetryTimeline,
        timeline = timeline,
        reading = dto.reading?.let { reading -> reading.copy(
            emptyConversation = reading.emptyConversation && !dto.timelineTruncated && !dto.bridgeContentOmitted,
        ) },
        readingIncompleteKeys = dto.incompleteReadingEntries(timeline),
        readingIncompleteThoughtKeys = dto.incompleteReadingThoughtEntries(),
        timelineTruncated = dto.timelineTruncated,
        turnFileChangesByGeneration = decodeTurnFileChanges(dto),
        attachments = dto.attachments,
        attachmentSlotAvailable = dto.attachmentSlotAvailable,
        notice = dto.notice?.message.orEmpty(),
        handoff = dto.handoff,
        // v2 服务端每帧都带 appearance；协议缺省值只在异常生产方下出现。
        appearance = AssistantAppearance(
            theme = dto.appearance.theme,
            dynamicColor = dto.appearance.dynamicColor,
            palette = dto.appearance.palette,
            reduceMotion = dto.appearance.reduceMotion,
            streamingHapticFeedback = dto.appearance.streamingHapticFeedback,
        ),
    )
}

private fun AssistantAccountDto.toAssistantAccount(): AssistantAccount? =
    takeIf { profileId.isNotBlank() || accountId.isNotBlank() || agentName.isNotBlank() }
        ?.let { AssistantAccount(it.profileId, it.accountId, it.agentName) }

private fun AssistantStateDto.incompleteReadingEntries(entries: List<TimelineEntry>): Set<String> {
    val byKey = entries.associateBy { it.key }
    return timeline.filter { row -> row.textTruncated || row.text != byKey[row.id]?.text }
        .mapTo(mutableSetOf()) { it.id }
}

/** 思考单独裁剪时，禁止回传该行的思考进度，完整正文仍可正常记录。 */
private fun AssistantStateDto.incompleteReadingThoughtEntries(): Set<String> = timeline.filter { row ->
    row.reasoning.any { TEXT_TRUNCATION_MARKER in it.text } ||
        row.timelineSteps.any { it.kind == "thinking" && TEXT_TRUNCATION_MARKER in it.text }
}.mapTo(mutableSetOf()) { it.id }

internal fun AssistantState.readingTarget(): AssistantReadingTarget? {
    if (!bridgeAvailable || !sessionReady) return null
    return AssistantReadingTarget(
        sessionId?.takeIf(String::isNotBlank) ?: return null,
        activeThread?.takeIf(String::isNotBlank) ?: return null,
        reading?.navigationEpoch ?: return null,
    )
}

/**
 * 副标题：Gateway 状态。
 *
 * 每个分支都有明确的文字结论，不靠颜色或图形暗示连接状态（规格 §7）。
 */
@StringRes
internal fun AssistantState.gatewayStatusResId(): Int = when {
    !bridgeAvailable -> UiR.string.assistant_gateway_status_disconnected_service
    !connected -> UiR.string.assistant_gateway_status_disconnected_gateway
    !sessionReady -> UiR.string.assistant_handoff_target_session_not_ready
    isStopping -> UiR.string.assistant_gateway_status_stopping
    isGenerating -> UiR.string.assistant_gateway_status_generating
    else -> UiR.string.assistant_gateway_status_connected
}

internal fun AssistantState.gatewayStatusLabel(context: Context): String =
    context.getString(gatewayStatusResId())

/** 输入坞禁用原因；null 表示当前可以发送。 */
@StringRes
internal fun AssistantState.composerBlockReasonResId(): Int? = when {
    !bridgeAvailable -> UiR.string.assistant_composer_block_service_unavailable
    !connected -> UiR.string.assistant_composer_block_gateway_disconnected
    !sessionReady -> UiR.string.assistant_handoff_target_session_not_ready
    hasUnknownOutcome -> UiR.string.assistant_composer_block_outcome_unknown
    else -> null
}

internal fun AssistantState.composerBlockReason(context: Context): String? =
    composerBlockReasonResId()?.let(context::getString)

/** 只接收与本帧可见图片相符的缩略图。 */
internal fun AssistantState.imagePreviewIds(): Set<String> = buildSet {
    attachments.filter { it.isImage }.mapTo(this) { it.draftId }
    timeline.forEach { row -> row.attachments.filter { it.isImage }.mapTo(this) { it.draftId } }
}
