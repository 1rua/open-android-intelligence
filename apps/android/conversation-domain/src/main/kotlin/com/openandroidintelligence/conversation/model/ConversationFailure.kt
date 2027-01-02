package com.openandroidintelligence.conversation.model

import java.io.IOException

/** 明确标识一次发送在进入远端派发前已确认未发出，避免上层靠错误码字符串猜测。 */
interface ConfirmedUnsentFailure {
    val confirmedNotDelivered: Boolean
}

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

class ConversationFailureException(
    val failure: ConversationFailure,
    override val confirmedNotDelivered: Boolean = false,
) : IllegalStateException("CONVERSATION_FAILED"), ConfirmedUnsentFailure

/** 历史读取失败，保留用于界面和诊断的底层错误来源。 */
class ConversationHistoryFailureException(val failure: ConversationFailure) :
    IllegalStateException("CONVERSATION_HISTORY_FAILED")

/** 只有镜像读取时间线记录的入口会确认这类失败。 */
sealed class LocalTimelineFailure(val code: String, cause: Throwable) : IllegalStateException(code, cause)

class LocalTimelineCorruptionException(cause: Throwable) : LocalTimelineFailure("MIRROR_CORRUPTED", cause)

class LocalTimelineReadException(cause: IOException) : LocalTimelineFailure("LOCAL_TIMELINE_READ_FAILED", cause)

data class ConversationStreamFailure(
    val conversationId: String,
    val failure: ConversationFailure,
    val sessionNotice: Boolean = false,
    val canRetry: Boolean = false,
    /** 同一会话补读未完成时再次断流，新的缺口也必须通知每个窗口。 */
    val gapSequence: Long = 0L,
)
