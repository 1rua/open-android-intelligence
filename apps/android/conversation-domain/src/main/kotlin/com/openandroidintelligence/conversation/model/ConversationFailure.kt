package com.openandroidintelligence.conversation.model

/** 来源取自实际失败的边界，不能从远端文案或状态码推断。 */
enum class ConversationFailureOrigin { REMOTE, LOCAL_TRANSPORT, LOCAL, UNKNOWN }

/** 可交付给会话界面的错误详情。错误正文只用于展示和加密会话存储。 */
data class ConversationFailure(
    val origin: ConversationFailureOrigin,
    val code: String? = null,
    val message: String? = null,
    val reason: String? = null,
    val details: String? = null,
    val rawText: String? = null,
) {
    override fun toString(): String = "ConversationFailure(origin=$origin)"
}

class ConversationFailureException(val failure: ConversationFailure) : IllegalStateException("CONVERSATION_FAILED")

data class ConversationStreamFailure(
    val conversationId: String,
    val failure: ConversationFailure,
    val sessionNotice: Boolean = false,
    val canRetry: Boolean = false,
)
