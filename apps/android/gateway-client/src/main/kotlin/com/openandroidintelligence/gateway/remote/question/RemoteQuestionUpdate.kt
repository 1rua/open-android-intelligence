package com.openandroidintelligence.gateway.remote.question

import com.openandroidintelligence.conversation.model.AgentQuestionAction
import com.openandroidintelligence.conversation.model.AgentQuestionAnswer
import com.openandroidintelligence.conversation.model.AgentQuestionForm
import com.openandroidintelligence.conversation.model.AgentQuestionState

sealed interface RemoteQuestionUpdate {
    val key: String

    data class Present(
        override val key: String,
        val form: AgentQuestionForm,
        val canSubmit: Boolean,
        val canCancel: Boolean,
        val nextTurn: Boolean = false,
        val deadlineAtMillis: Long? = null,
        val respond: (suspend (AgentQuestionAction) -> RemoteQuestionResult)? = null,
        /** 生命周期由 Host 投影收敛，普通轮次结束不应关闭卡片。 */
        val managedByProjection: Boolean = false,
        /** 已核对会话归属的原生轮次。 */
        val turnId: String? = null,
        val nativeCallId: String? = null,
    ) : RemoteQuestionUpdate

    data class Ended(
        override val key: String,
        val state: AgentQuestionState,
        val answers: List<AgentQuestionAnswer> = emptyList(),
        /** 仅撤下答复入口，Host 再次发出待答请求时可恢复。 */
        val recoverable: Boolean = false,
    ) : RemoteQuestionUpdate
}

enum class RemoteQuestionResult { ANSWERED, CANCELLED, RECEIVED, CONFIRMING, QUEUED, RETRY, CLOSED, UNKNOWN, UNSUPPORTED_ANSWER }
