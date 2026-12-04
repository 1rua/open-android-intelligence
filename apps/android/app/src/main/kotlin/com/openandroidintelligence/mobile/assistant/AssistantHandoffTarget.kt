package com.openandroidintelligence.mobile.assistant

import android.content.Context
import com.openandroidintelligence.conversation.assistant.AssistantHandoffKey
import com.openandroidintelligence.ui.resources.R as UiR

/**
 * 一次交接尝试的主进程侧结果。
 *
 * [Prepared] 允许浮层打开目标工作台，[Accepted] 表示工作台已确认接管。
 * [Rejected] 把拒绝原因带回浮层。
 */
internal enum class AssistantHandoffRejectKind { REJECTED, TIMEOUT, CONFLICT }

internal sealed interface AssistantHandoffResult {
    data class Prepared(val target: AssistantHandoffTarget) : AssistantHandoffResult

    data class Accepted(
        val target: AssistantHandoffTarget,
        /** 未能随草稿迁移的附件数（仍在上传/校验或超出上限）；浮层据此如实提示。 */
        val skippedAttachments: Int = 0,
    ) : AssistantHandoffResult

    data class Rejected(val reason: String, val kind: AssistantHandoffRejectKind = AssistantHandoffRejectKind.REJECTED) : AssistantHandoffResult
}

/** 一次成功交接的目标（主进程侧）。 */
internal data class AssistantHandoffTarget(
    val profileId: String,
    val accountId: String,
    val agentId: String?,
    /** 被接管的会话；尚未产生会话时为 null（只并入输入栏，不新建会话）。 */
    val conversationId: String?,
)

/** 交接被拒绝时给用户看的本地化原因；每一条都对应一个真实的前置条件。 */
internal object AssistantHandoffReasons {
    fun notConnected(context: Context): String = context.getString(UiR.string.assistant_handoff_target_main_not_connected)
    fun accountMismatch(context: Context): String = context.getString(UiR.string.assistant_handoff_target_account_mismatch)
    fun workbenchNotReady(context: Context): String = context.getString(UiR.string.assistant_handoff_target_session_not_ready)
    fun agentNotReady(context: Context): String = context.getString(UiR.string.assistant_handoff_target_switching_agent)

    /**
     * 附件仍在暂存/上传/校验中，超过交接等待上限。
     *
     * 规格 §3.4：这种情况按严格交接处理——浮层回弹、草稿与附件保留，并说明原因。
     * 不能「先迁移已就绪的、再跳过其余的」：未迁移的附件会在浮层关闭时被回收。
     */
    fun attachmentsNotReady(context: Context): String = context.getString(UiR.string.assistant_handoff_target_attachment_busy)
}

/** 交接意图用一次性请求代次命中主进程准备的原会话。 */
internal fun android.content.Intent.handoffKey(): AssistantHandoffKey? {
    if (!isAssistantHandoffIntent()) return null
    val token = getStringExtra(AssistantHandoffKey.EXTRA_SESSION_TOKEN) ?: return null
    val id = getStringExtra(AssistantHandoffKey.EXTRA_HANDOFF_ID) ?: return null
    return AssistantHandoffKey(token, id).takeIf(AssistantHandoffKey::isValid)
}

/** 缺字段的交接意图也不能降级成权限语义不同的回复导航。 */
internal fun android.content.Intent.isAssistantHandoffIntent(): Boolean =
    action == HANDOFF_REPLY_ACTION &&
        (hasExtra(AssistantHandoffKey.EXTRA_SESSION_TOKEN) || hasExtra(AssistantHandoffKey.EXTRA_HANDOFF_ID))

/** 请求结束后移除已消费的启动数据，重建页面时不把它重放为回复通知。 */
internal fun android.content.Intent.clearAssistantHandoff(key: AssistantHandoffKey) {
    if (handoffKey() != key) return
    data = null
    removeExtra(AssistantHandoffKey.EXTRA_SESSION_TOKEN)
    removeExtra(AssistantHandoffKey.EXTRA_HANDOFF_ID)
}

private const val HANDOFF_REPLY_ACTION = "com.openandroidintelligence.mobile.OPEN_AGENT_REPLY"
