package com.openandroidintelligence.mobile.assistant

import com.openandroidintelligence.conversation.assistant.ASSISTANT_BRIDGE_VERSION
import com.openandroidintelligence.conversation.assistant.AssistantAccountDto
import com.openandroidintelligence.conversation.assistant.AssistantHandoffDto
import com.openandroidintelligence.conversation.assistant.AssistantStateDto
import com.openandroidintelligence.conversation.model.ComposerState
import com.openandroidintelligence.conversation.model.GenerationState
import com.openandroidintelligence.conversation.model.StreamPresentationOrigin
import com.openandroidintelligence.conversation.state.Loadable
import com.openandroidintelligence.conversation.state.TimelineEntry
import com.openandroidintelligence.mobile.RemoteRuntime
import com.openandroidintelligence.mobile.AppearanceSettings
import com.openandroidintelligence.mobile.assistant.AssistantBridgeClientState as Client
import com.openandroidintelligence.conversation.assistant.AssistantAttachmentDto
import com.openandroidintelligence.conversation.assistant.AssistantNoticeDto
import com.openandroidintelligence.conversation.assistant.toAssistantDto
import com.openandroidintelligence.conversation.model.MAX_COMPOSER_ATTACHMENTS
import com.openandroidintelligence.conversation.state.WorkbenchUiState

internal fun WorkbenchUiState?.assistantComposerAttachments(): List<AssistantAttachmentDto> =
    this?.composerAttachments.orEmpty().map { it.toAssistantDto() }

/**
 * 文件附件批次的校验与去重（纯函数，便于直接单测）。
 *
 * 与屏幕/语音的字节管道不同，文件附件只传 URI：主进程按 URI 直接读文件
 * （同 UID + 持久化读授权）。`count` 必须等于去重后的实际条数 —— 不一致说明发送方
 * 与本端对批次的理解已经分裂，宁可整批拒绝，也不猜哪一半是对的。
 *
 * @return 去重后的 URI 列表；空列表、超过上限或计数不一致时返回 null。
 */
internal fun fileAttachmentUris(uris: Array<String>?, count: Int): List<String>? {
    val distinct = uris.orEmpty().mapNotNull { it.trim().takeIf(String::isNotEmpty) }.distinct()
    if (distinct.isEmpty() || distinct.size > MAX_COMPOSER_ATTACHMENTS) return null
    if (count != distinct.size) return null
    return distinct
}

/** 把运行时提示折成稳定诊断码 + 原文；非诊断码前缀统一为 `ASSISTANT_NOTICE`。 */
internal fun noticeFor(message: String): AssistantNoticeDto {
    val separator = message.indexOf(':')
    val candidate = if (separator in 1..64) message.substring(0, separator) else ""
    val stable = candidate.isNotEmpty() && candidate.all { it in 'A'..'Z' || it in '0'..'9' || it == '_' }
    return if (stable) AssistantNoticeDto(candidate, message) else AssistantNoticeDto("ASSISTANT_NOTICE", message)
}

internal fun visibleTimeline(client: Client, state: WorkbenchUiState?): List<TimelineEntry> {
    val entries = (state?.timeline as? Loadable.Ready)?.value.orEmpty()
    val visibleEntries = state?.openingSubmissionRows.orEmpty().ifEmpty { entries }
    if (client.protectedThreadId != state?.activeThreadId) {
        client.protectedThreadId = state?.activeThreadId
        client.protectedReplyId = null
    }
    visibleEntries.lastOrNull { !it.isUser && !it.executionFact &&
        (it.isStreaming || it.presentation?.origin == StreamPresentationOrigin.LIVE)
    }?.let { client.protectedReplyId = it.key }
    return visibleEntries
}

internal fun buildAssistantState(
    runtime: RemoteRuntime, appearance: AppearanceSettings,
    client: Client, state: WorkbenchUiState?, shared: Boolean, retired: Boolean, connected: Boolean, error: String?,
): AssistantStateDto {
    val profileId = runtime.connectedProfileId
    val accountId = runtime.connectedAccountId
    val notice = (error ?: state?.notice ?: client.sendNotice.takeUnless { retired })?.let(::noticeFor)
    return AssistantStateDto(
        version = ASSISTANT_BRIDGE_VERSION,
        revision = ++client.revision,
        connected = connected,
        sessionReady = shared,
        sendReceipt = client.sendReceipt.takeUnless { retired },
        account = assistantAccount(runtime, shared, profileId, accountId),
        sessionId = client.sessionToken.takeUnless { retired },
        generation = (state?.generation ?: GenerationState.IDLE).name,
        generationId = state?.generationId,
        composer = (state?.composer ?: ComposerState.EDITING).name,
        creatingThread = state?.creatingThread == true,
        draft = if (shared) state?.draft.orEmpty() else "",
        activeThread = if (shared) state?.activeThreadId else null,
        canRetryTimeline = state?.assistantTimelineRetryAvailable() == true,
        questionNavigationEpoch = state?.takeIf { it.isOnline && it.activeThreadId != null }?.timelineRequestEpoch,
        agentQuestions = state?.agentQuestions.orEmpty(),
        turnFileChangesByGeneration = state?.turnFileChangesByGeneration.orEmpty()
            .mapValues { (_, summary) -> summary.toAssistantDto() },
        recentLiveTurnFileChangeGenerationIds = state?.recentLiveTurnFileChangeGenerationIds.orEmpty(),
        notice = notice,
        appearance = appearance.toAssistantDto(),
        // 交接结果随状态帧下发：浮层据此决定打开主 App 还是保留自己。
        // 代次一并下发，客户端才能区分「这一轮的回执」与「上一轮残留的终态」。
        handoff = assistantHandoff(client, retired, accountId, profileId),
    )
}

private fun assistantHandoff(
    client: Client, retired: Boolean, accountId: String?, profileId: String?,
): AssistantHandoffDto? = client.handoff.takeIf { client.sessionToken != null && !retired }
    ?.toDto(accountId, profileId, client.handoffId.orEmpty())

private fun assistantAccount(runtime: RemoteRuntime, shared: Boolean, profileId: String?, accountId: String?): AssistantAccountDto? {
    if (!shared || profileId == null || accountId == null) return null
    return AssistantAccountDto(profileId, accountId, runtime.connectedAgentName.orEmpty())
}
