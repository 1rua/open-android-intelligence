package com.openandroidintelligence.conversation.state

import com.openandroidintelligence.conversation.model.ClientMessageId
import com.openandroidintelligence.conversation.ports.ConversationScope
import com.openandroidintelligence.conversation.ports.VerifiedConversationEvent

/** 一个待确认的创建命令，只允许在用户仍处于原会话时导航到新会话。 */
internal data class PendingCreation(
    val sourceThreadId: String,
    val clientMessageId: ClientMessageId,
    // 使用原会话里最新的服务端时间区分回复与历史回放。
    val replyBaselineTimestamp: Long = 0L,
    var sourceMessageId: String? = null,
    // 消息受理回执可能晚于事件，暂存事件以便核对实际来源。
    val parkedResults: MutableList<VerifiedConversationEvent.CommandResult> = mutableListOf(),
)

/** 只保留已结束创建命令的回执身份。 */
internal data class SettledCreation(val sourceThreadId: String, val sourceMessageId: String?)

/** 原会话保留打开新会话的入口。 */
internal data class CreationReceipt(val threadId: String, val createdAt: Long)

internal data class ConversationCreationAttempt(
    val scope: ConversationScope, val clientId: String, val folderId: String?, var mayHaveBeenSent: Boolean = false,
) {
    fun saved() = SavedConversationCreation(clientId, folderId, mayHaveBeenSent)
}

/** 供首发创建协程与失败原稿保存共享本次创建的真实请求号。 */
internal class CreationAttemptRef(@Volatile var attempt: ConversationCreationAttempt? = null)
