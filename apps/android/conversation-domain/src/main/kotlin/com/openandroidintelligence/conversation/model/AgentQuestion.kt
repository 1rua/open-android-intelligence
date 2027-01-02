package com.openandroidintelligence.conversation.model

@JvmInline
value class AgentQuestionId(val value: String)

data class AgentQuestionForm(
    val title: String? = null,
    val questions: List<AgentQuestionItem>,
) {
    init {
        // 题号决定草稿归属。旧助理帧中同号的普通题和敏感题不能共享输入。
        require(questions.distinctBy { it.id }.size == questions.size) { "DUPLICATE_QUESTION_ID" }
    }

    /** 摘要只保留本问卷明确允许展示的题目，选项身份也可能包含敏感内容。 */
    fun displayAnswers(answers: List<AgentQuestionAnswer>): List<AgentQuestionAnswer> {
        if (answers.isEmpty()) return emptyList()
        val visible = questions.filterNot { it.isSecret }.mapTo(hashSetOf()) { it.id }
        return answers.filter { it.questionId in visible }
    }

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
    /** 只允许在回答请求中传递该题答案，禁止进入展示、持久化摘要和日志。 */
    val isSecret: Boolean = false,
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
) {
    // 独立的回答不知道题目是否敏感，调试文本始终省略答案。
    override fun toString() = "AgentQuestionAnswer(questionId=$questionId)"
}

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
    private val summary: AnswerSummary? = null,
    val nextTurn: Boolean = false,
    val retryableError: Boolean = false,
    val deadlineAtMillis: Long? = null,
    val replyUnsupported: Boolean = false,
    /** 实时提问到达时已呈现的末行，供同秒及跨时钟调用分段。 */
    val anchorMessageId: String? = null,
    /** 后端明确给出的工具调用编号，不能从题目内容推断。 */
    val nativeCallId: String? = null,
) {
    /** 作答命令携带原始答案，卡片只能保存已确认的非敏感摘要。 */
    @JvmInline
    value class AnswerSummary internal constructor(internal val items: List<AgentQuestionAnswer>)

    val answers: List<AgentQuestionAnswer> get() = summary?.items.orEmpty()

    init {
        // 复制卡片更换问卷或状态时，不得把旧答案转给敏感题或待确认的邀请。
        require(summary == null || state == AgentQuestionState.ANSWERED && form.displayAnswers(answers) == answers)
    }

    fun answered(confirmed: List<AgentQuestionAnswer>): AgentQuestionCard {
        val visible = form.displayAnswers(confirmed)
        return copy(state = AgentQuestionState.ANSWERED, canSubmit = false, canCancel = false,
            summary = visible.takeIf { it.isNotEmpty() }?.let { AnswerSummary(java.util.Collections.unmodifiableList(it)) })
    }

    val canEditAnswers: Boolean get() = canSubmit &&
        (state == AgentQuestionState.PENDING || state == AgentQuestionState.QUEUED && nextTurn)
}
