package com.openandroidintelligence.conversation.ports

import com.openandroidintelligence.conversation.model.ClientMessageId
import java.io.IOException

/** 查询失败必须抛出，只有实际查无原请求才允许返回 NotFound。 */
interface MessageOutcomeQuery {
    suspend fun queryReceipt(conversationId: String, clientMessageId: ClientMessageId): MessageReceipt
}

/** 隐藏的是已查到的正文，不能据此重复派发。 */
sealed interface MessageReceipt {
    data class Found(val message: TimelineMessage) : MessageReceipt
    data object Hidden : MessageReceipt
    data object NotFound : MessageReceipt
}

/** 普通读取只提供可见内容。 */
suspend fun MessageOutcomeQuery.queryMessage(conversationId: String, clientMessageId: ClientMessageId): TimelineMessage? =
    when (val receipt = queryReceipt(conversationId, clientMessageId)) {
        is MessageReceipt.Found -> receipt.message
        MessageReceipt.Hidden, MessageReceipt.NotFound -> null
    }

/** 重发入口只把当前连接明确查无记录转为空。 */
suspend fun MessageOutcomeQuery.queryForRetry(conversationId: String, clientMessageId: ClientMessageId): TimelineMessage? =
    when (val receipt = queryReceipt(conversationId, clientMessageId)) {
        is MessageReceipt.Found -> receipt.message
        MessageReceipt.NotFound -> null
        MessageReceipt.Hidden -> throw IOException("MESSAGE_QUERY_UNAVAILABLE")
    }
