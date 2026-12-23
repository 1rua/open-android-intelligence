package com.openandroidintelligence.mobile.assistant

import android.os.DeadObjectException
import android.os.Message
import android.os.RemoteException
import android.os.TransactionTooLargeException
import android.util.Log
import com.openandroidintelligence.conversation.assistant.AssistantAppearanceDto
import com.openandroidintelligence.conversation.assistant.AssistantAttachmentDto
import com.openandroidintelligence.conversation.assistant.AssistantHandoffDto
import com.openandroidintelligence.conversation.assistant.AssistantHandoffState
import com.openandroidintelligence.conversation.assistant.AssistantStateDto
import com.openandroidintelligence.conversation.assistant.AssistantStateFrames
import com.openandroidintelligence.conversation.model.AttachmentDraft
import com.openandroidintelligence.conversation.model.AttachmentLocalState
import com.openandroidintelligence.conversation.model.AttachmentState
import com.openandroidintelligence.conversation.state.TimelineEntry
import com.openandroidintelligence.conversation.state.WorkbenchUiState
import com.openandroidintelligence.mobile.AppearanceSettings
import org.json.JSONException

private const val ASSISTANT_BRIDGE_LOG_TAG = "AssistantBridgeService"

/** 发送失败最多补发一次小帧，只有 Binder 已死亡时立即回收客户端。 */
internal fun sendAssistantStateFrame(
    token: String,
    dto: AssistantStateDto,
    entries: List<TimelineEntry>,
    protectedMessageId: String?,
    send: (Message) -> Unit,
    workbenchState: WorkbenchUiState? = null,
    attachmentSlotAvailable: Boolean? = null,
    includePreviews: Boolean = true,
    composerPreview: (String) -> ByteArray? = { null },
    onClientDied: () -> Unit,
) {
    val state = dto.isolateConversationContent(workbenchState, attachmentSlotAvailable)
    val visibleEntries = if (state.sessionReady) entries else emptyList()
    try {
        val frame = AssistantStateFrames.build(
            token, state, visibleEntries, protectedMessageId, includePreviews, composerPreview,
        ) ?: return
        try {
            send(frame)
        } catch (failure: TransactionTooLargeException) {
            Log.w(ASSISTANT_BRIDGE_LOG_TAG, "ASSISTANT_STATE_TRANSACTION_TOO_LARGE", failure)
            val fallback = AssistantStateFrames.fallback(token, state, visibleEntries.isNotEmpty()) ?: return
            send(fallback)
        }
    } catch (failure: DeadObjectException) {
        Log.w(ASSISTANT_BRIDGE_LOG_TAG, "ASSISTANT_STATE_CLIENT_DIED", failure)
        onClientDied()
    } catch (failure: RemoteException) {
        Log.w(ASSISTANT_BRIDGE_LOG_TAG, "ASSISTANT_STATE_SEND_FAILED", failure)
    } catch (failure: JSONException) {
        Log.w(ASSISTANT_BRIDGE_LOG_TAG, "ASSISTANT_STATE_ENCODE_FAILED", failure)
    }
}

/** 首帧与补发帧共用同一份会话投影，未共享时丢弃残留的会话内容。 */
private fun AssistantStateDto.isolateConversationContent(
    workbenchState: WorkbenchUiState?,
    attachmentSlotAvailable: Boolean?,
): AssistantStateDto {
    if (sessionReady) {
        return copy(
            attachments = workbenchState.assistantComposerAttachments(),
            attachmentSlotAvailable = attachmentSlotAvailable,
            agentQuestions = agentQuestions.filter { it.conversationId == activeThread },
        )
    }
    return copy(
        attachments = emptyList(),
        attachmentSlotAvailable = null,
        timeline = emptyList(),
        timelineTruncated = false,
        canRetryTimeline = false,
        questionNavigationEpoch = null,
        reading = null,
        agentQuestions = emptyList(),
        agentQuestionsTruncated = false,
        turnFileChangesByGeneration = emptyMap(),
        recentLiveTurnFileChangeGenerationIds = emptyList(),
    )
}

internal fun WorkbenchUiState.assistantTimelineRetryAvailable(): Boolean =
    streamFailureDetail?.let { it.conversationId == activeThreadId && it.canRetry } == true

/** 交接结果 → 状态帧投影；身份字段供浮层构造打开主 App 的深链。 */
internal fun AssistantHandoffResult.toDto(
    accountId: String?,
    profileId: String?,
    handoffId: String = "",
): AssistantHandoffDto = when (this) {
    is AssistantHandoffResult.Prepared -> AssistantHandoffDto(
        handoffId = handoffId,
        state = AssistantHandoffState.PREPARED.wireValue,
        conversationId = target.conversationId,
        profileId = target.profileId.ifBlank { profileId.orEmpty() },
        accountId = target.accountId.ifBlank { accountId.orEmpty() },
        agentId = target.agentId,
    )
    is AssistantHandoffResult.Accepted -> AssistantHandoffDto(
        handoffId = handoffId,
        state = AssistantHandoffState.ACCEPTED.wireValue,
        conversationId = target.conversationId,
        profileId = target.profileId.ifBlank { profileId.orEmpty() },
        accountId = target.accountId.ifBlank { accountId.orEmpty() },
        agentId = target.agentId,
        skippedAttachments = skippedAttachments,
    )
    is AssistantHandoffResult.Rejected -> AssistantHandoffDto(
        handoffId = handoffId,
        state = AssistantHandoffState.REJECTED.wireValue,
        reason = reason,
        profileId = profileId.orEmpty(),
        accountId = accountId.orEmpty(),
    )
}

/** 将应用外观偏好投影成助理帧字段。 */
internal fun AppearanceSettings.toAssistantDto(): AssistantAppearanceDto = AssistantAppearanceDto(
    theme = theme.name,
    dynamicColor = dynamicColor,
    palette = palette.name,
    reduceMotion = reduceMotion,
    streamingHapticFeedback = streamingHapticFeedback,
)

/** 草稿附件投影；线上只传元数据，不传字节或路径。 */
internal fun AttachmentDraft.toAssistantDto(): AssistantAttachmentDto =
    AssistantAttachmentDto(
        draftId = id.value,
        filename = filename,
        mediaType = mediaType,
        isImage = mediaType.startsWith("image/", ignoreCase = true),
        localKey = id.value,
        localState = when (state) {
            AttachmentState.RETRYABLE_FAILURE, AttachmentState.TERMINAL_FAILURE,
            AttachmentState.CANCELLED -> AttachmentLocalState.FAILED
            AttachmentState.OUTCOME_UNKNOWN -> AttachmentLocalState.UNAVAILABLE
            else -> AttachmentLocalState.PENDING
        }.name,
    )
