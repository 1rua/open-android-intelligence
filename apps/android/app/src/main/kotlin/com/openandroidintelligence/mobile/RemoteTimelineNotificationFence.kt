package com.openandroidintelligence.mobile

import com.openandroidintelligence.conversation.data.remote.RemoteReconciliationSnapshot
import com.openandroidintelligence.conversation.ports.ConversationScope

/** 发起时间线远端快照读取前捕获通知围栏，防止旧在途快照晚于新事件或主动对账请求返回时误消费配额。 */
internal fun NativeConversationNotifications.prepareTimelineSnapshotReconciliation(
    local: ConversationScope,
    endpointId: String,
    conversationId: String,
): ((RemoteReconciliationSnapshot) -> Unit)? {
    val target = ReplyNotificationTarget(local.profileId, local.accountId, conversationId, endpointId)
    val fence = captureTimelineReconciliationFence(target) ?: return null
    return { snapshot ->
        reconcileWithFence(
            fence,
            snapshot.activeGenerationId?.let { it to "running" },
            snapshot.messages,
            activityKnown = snapshot.activityKnown,
        )
    }
}
