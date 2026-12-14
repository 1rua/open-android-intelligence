package com.openandroidintelligence.mobile

import androidx.annotation.StringRes
import com.openandroidintelligence.ui.resources.R as UiR

/**
 * 对话界面协商能力位（契约 §4 的 `features.conversationUi`）在界面上的语义。
 *
 * 闭集与 [com.openandroidintelligence.gateway.negotiation.NegotiationClient]
 * 声明的客户端 offer 对齐：这些能力键是这份契约里的对话界面能力，
 * 不在这张表里的键不构成「第五个状态」，也不能在界面上凭空出现。
 */
object ConversationUiFeature {
    /** 契约定义的对话界面能力闭集，顺序即界面呈现顺序。 */
    val CLOSED_SET: List<String> = listOf(
        "agent-command-catalog-v1",
        "agent-command-new-v1",
        "agent-approval-cards-v1",
        "message-batches-v1",
        "newline-v1",
        "generation-cancel-v1",
        "conversation-mirror-v1",
        "attachment-status-v1",
        "conversation-management-v1",
    )
}

/** 已协商为启用，请求过但未达成为不支持，双方都未声明时保留未知状态。 */
fun negotiatedConversationUi(
    agreed: Set<String>,
    requested: Set<String>,
): Map<String, Boolean?> = ConversationUiFeature.CLOSED_SET.associateWith { key ->
    when {
        key in agreed -> true
        key in requested -> false
        else -> null
    }
}

/** [negotiatedConversationUi] 的三态在界面上的固定措辞。 */
@StringRes
fun conversationUiStatusLabel(agreed: Boolean?): Int = when (agreed) {
    true -> UiR.string.conn_cap_enabled
    false -> UiR.string.conn_cap_unsupported
    null -> UiR.string.conn_cap_undeclared
}

/** 一个能力条目的呈现结论：能不能用，以及为什么。 */
data class CapabilityPresentation(
    val enabled: Boolean,
    @param:StringRes val supporting: Int,
)

/** 推送需要宿主接入采集通道，并且协商通过会话镜像能力。 */
fun notificationPushPresentation(
    pushChannelWired: Boolean,
    mirrorAgreed: Boolean?,
): CapabilityPresentation = when {
    !pushChannelWired -> CapabilityPresentation(
        enabled = false,
        supporting = UiR.string.conn_push_channel_unavailable,
    )
    mirrorAgreed == null -> CapabilityPresentation(
        enabled = false,
        supporting = UiR.string.conn_push_mirror_undeclared,
    )
    !mirrorAgreed -> CapabilityPresentation(
        enabled = false,
        supporting = UiR.string.conn_push_mirror_unsupported,
    )
    else -> CapabilityPresentation(
        enabled = true,
        supporting = UiR.string.conn_push_ready,
    )
}
