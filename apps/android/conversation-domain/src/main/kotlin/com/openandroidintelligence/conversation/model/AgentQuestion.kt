package com.openandroidintelligence.conversation.model

@JvmInline
value class AgentQuestionId(val value: String)

data class AgentQuestionForm(
    val title: String? = null,
    val questions: List<AgentQuestionItem>,
) {
    /** 每题的选项身份独立校验，文本和单选项只保留一种作答方式。 */
    fun accepts(answers: List<AgentQuestionAnswer>): Boolean {
        if (questions.isEmpty() || answers.size != questions.size) return false
        val byId = answers.associateBy { it.questionId }
        if (byId.size != questions.size) return false
        return questions.all { question -> byId[question.id]?.let(question::accepts) == true }
    }
}

data class AgentQuestionItem(
    val id: String,
    val prompt: String,
    val title: String? = null,
    val detail: String? = null,
    val options: List<AgentQuestionOption> = emptyList(),
    val multiple: Boolean = false,
    val allowsCustom: Boolean = true,
) {
    internal fun accepts(answer: AgentQuestionAnswer): Boolean {
        val selected = answer.selectedOptionIds
        val custom = answer.customText
        if (custom != null && (!allowsCustom || custom.isBlank())) return false
        if (selected.isEmpty()) return custom != null
        if (!multiple && (selected.size != 1 || custom != null)) return false
        val optionIds = options.mapTo(hashSetOf()) { it.id }
        return selected.size == selected.toSet().size && selected.all { it in optionIds }
    }
}

data class AgentQuestionOption(val id: String, val title: String, val description: String? = null)

data class AgentQuestionAnswer(
    val questionId: String,
    val selectedOptionIds: List<String> = emptyList(),
    val customText: String? = null,
)

sealed interface AgentQuestionAction {
    data class Answer(val answers: List<AgentQuestionAnswer>) : AgentQuestionAction
    data object Cancel : AgentQuestionAction
}

enum class AgentQuestionState { PENDING, SUBMITTING, RECEIVED, CONFIRMING, QUEUED, ANSWERED, CANCELLED, CLOSED }

data class AgentQuestionCard(
    val id: AgentQuestionId,
    val conversationId: String,
    val form: AgentQuestionForm,
    val requestedAt: Long,
    val state: AgentQuestionState = AgentQuestionState.PENDING,
    val canSubmit: Boolean = false,
    val canCancel: Boolean = false,
    val answers: List<AgentQuestionAnswer> = emptyList(),
    val nextTurn: Boolean = false,
    val retryableError: Boolean = false,
    val deadlineAtMillis: Long? = null,
    val replyUnsupported: Boolean = false,
    /** 实时提问到达时已呈现的末行，供同秒及跨时钟调用分段。 */
    val anchorMessageId: String? = null,
) {
    val canEditAnswers: Boolean get() = canSubmit &&
        (state == AgentQuestionState.PENDING || state == AgentQuestionState.QUEUED && nextTurn)
}
