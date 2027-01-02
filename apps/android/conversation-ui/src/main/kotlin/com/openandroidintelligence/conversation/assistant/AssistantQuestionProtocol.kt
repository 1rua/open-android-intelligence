package com.openandroidintelligence.conversation.assistant

import com.openandroidintelligence.conversation.model.AgentQuestionAction
import com.openandroidintelligence.conversation.model.AgentQuestionAnswer
import com.openandroidintelligence.conversation.model.AgentQuestionCard
import com.openandroidintelligence.conversation.model.AgentQuestionForm
import com.openandroidintelligence.conversation.model.AgentQuestionId
import com.openandroidintelligence.conversation.model.AgentQuestionItem
import com.openandroidintelligence.conversation.model.AgentQuestionOption
import com.openandroidintelligence.conversation.model.AgentQuestionState
import com.openandroidintelligence.conversation.workbench.SECRET_ANSWER_MASK
import org.json.JSONArray
import org.json.JSONObject

const val ASSISTANT_QUESTION_COMMAND = "question.action"
const val ASSISTANT_QUESTION_PAYLOAD_KEY = "questionAction"

/** 控制命令必须指向绘制该卡片的助理会话和导航代次。 */
data class AssistantQuestionCommand(
    val sessionId: String,
    val conversationId: String,
    val navigationEpoch: Long,
    val questionId: AgentQuestionId,
    val action: AgentQuestionAction,
) {
    fun matches(sessionId: String?, conversationId: String?, navigationEpoch: Long): Boolean =
        this.sessionId == sessionId && this.conversationId == conversationId && this.navigationEpoch == navigationEpoch
}

fun encodeQuestionCommand(command: AssistantQuestionCommand): String? = JSONObject().apply {
    put("sessionId", command.sessionId)
    put("conversationId", command.conversationId)
    put("navigationEpoch", command.navigationEpoch)
    put("questionId", command.questionId.value)
    when (val action = command.action) {
        is AgentQuestionAction.Answer -> {
            put("action", "answer")
            put("answers", action.answers.toAnswerJson())
        }
        AgentQuestionAction.Cancel -> put("action", "cancel")
    }
}.toString().takeIf { it.fitsQuestionCommand() }

fun decodeQuestionCommand(payload: String): AssistantQuestionCommand? {
    if (!payload.fitsQuestionCommand()) return null
    return runCatching {
        val body = JSONObject(payload)
        val action = when (body.requiredString("action")) {
            "answer" -> AgentQuestionAction.Answer(body.getJSONArray("answers").readAnswers()).also {
                require(it.answers.isNotEmpty())
            }
            "cancel" -> AgentQuestionAction.Cancel.also { require(!body.has("answers")) }
            else -> error("QUESTION_ACTION_UNSUPPORTED")
        }
        val navigationEpoch = body.get("navigationEpoch") as Number
        require(navigationEpoch is Int || navigationEpoch is Long)
        require(navigationEpoch.toLong() >= 0L)
        AssistantQuestionCommand(
            sessionId = body.requiredString("sessionId"),
            conversationId = body.requiredString("conversationId"),
            navigationEpoch = navigationEpoch.toLong(),
            questionId = AgentQuestionId(body.requiredString("questionId")),
            action = action,
        )
    }.getOrNull()
}

/** 完整问卷与消息共用线上预算；不会为了省字节而丢掉单张问卷中的题目或选项。 */
class AssistantQuestionProjection internal constructor(
    val cards: List<AgentQuestionCard>,
    val encodedSize: Int,
    val truncated: Boolean,
)

fun budgetAssistantQuestions(cards: List<AgentQuestionCard>, maxBytes: Int): AssistantQuestionProjection =
    budgetWholeQuestions(cards, maxBytes) { it.toByteArray(Charsets.UTF_8).size }

internal fun budgetWholeQuestions(
    cards: List<AgentQuestionCard>,
    limit: Int,
    measure: (String) -> Int,
): AssistantQuestionProjection {
    var sizeUsed = 0
    val selected = mutableSetOf<Int>()
    // 先保留仍有交互或状态变化的请求，再保留最近的结论。
    val priority = cards.indices.reversed().sortedBy { index ->
        when (cards[index].state) {
            AgentQuestionState.PENDING -> 0
            AgentQuestionState.SUBMITTING, AgentQuestionState.RECEIVED, AgentQuestionState.CONFIRMING, AgentQuestionState.QUEUED -> 1
            else -> 2
        }
    }
    for (index in priority) {
        val overhead = if (selected.isEmpty()) "\"agentQuestions\":[],".length else 1
        val size = measure(cards[index].toQuestionJson().toString())
        if (size <= limit - sizeUsed - overhead) {
            selected += index
            sizeUsed += size + overhead
        }
    }
    return AssistantQuestionProjection(cards.filterIndexed { index, _ -> index in selected }, sizeUsed, selected.size < cards.size)
}

internal fun AgentQuestionCard.toQuestionJson(): JSONObject = JSONObject().apply {
    put("id", id.value)
    put("conversationId", conversationId)
    put("requestedAt", requestedAt)
    put("state", state.name)
    putOpt("anchorMessageId", anchorMessageId)
    putOpt("nativeCallId", nativeCallId)
    put("canSubmit", canSubmit)
    put("canCancel", canCancel)
    val secretIds = form.questions.filter { it.isSecret }.mapTo(hashSetOf()) { it.id }
    // 已答同步帧对敏感题目仅保留脱敏掩码，绝不向助理浮层回传明文。
    put("answers", answers.toAnswerJson(secretIds))
    put("nextTurn", nextTurn)
    put("retryableError", retryableError)
    deadlineAtMillis?.let { put("deadlineAtMillis", it) }
    put("replyUnsupported", replyUnsupported)
    put("form", JSONObject().apply {
        form.title?.let { put("title", it) }
        put("questions", form.questions.toJson { item ->
            JSONObject().apply {
                put("id", item.id)
                put("prompt", item.prompt)
                item.title?.let { put("title", it) }
                item.detail?.let { put("detail", it) }
                put("multiple", item.multiple)
                put("allowsCustom", item.allowsCustom)
                put("isSecret", item.isSecret)
                put("options", item.options.toJson { option ->
                    JSONObject().apply {
                        put("id", option.id)
                        put("title", option.title)
                        option.description?.let { put("description", it) }
                    }
                })
            }
        })
    })
}

internal fun JSONObject.toQuestionCard(): AgentQuestionCard {
    val form = getJSONObject("form")
    // 未识别的状态只可作为结果待确认显示。
    val state = AgentQuestionState.entries.firstOrNull { it.name == opt("state") } ?: AgentQuestionState.CONFIRMING
    val nextTurn = optBoolean("nextTurn")
    return AgentQuestionCard(
        id = AgentQuestionId(requiredString("id")),
        conversationId = requiredString("conversationId"),
        form = AgentQuestionForm(
            title = form.opt("title") as? String,
            questions = form.getJSONArray("questions").read { item ->
                AgentQuestionItem(
                    id = item.requiredString("id"),
                    prompt = item.requiredString("prompt"),
                    title = item.opt("title") as? String,
                    detail = item.opt("detail") as? String,
                    multiple = item.optBoolean("multiple"),
                    allowsCustom = item.optBoolean("allowsCustom"),
                    isSecret = item.optBoolean("isSecret"),
                    options = item.getJSONArray("options").read { option ->
                        AgentQuestionOption(option.requiredString("id"), option.requiredString("title"), option.opt("description") as? String)
                    },
                )
            },
        ),
        requestedAt = getLong("requestedAt"),
        state = state,
        canSubmit = (state == AgentQuestionState.PENDING || state == AgentQuestionState.QUEUED && nextTurn) && optBoolean("canSubmit"),
        canCancel = state == AgentQuestionState.PENDING && optBoolean("canCancel"),
        answers = optJSONArray("answers")?.readAnswers().orEmpty(),
        nextTurn = nextTurn,
        retryableError = optBoolean("retryableError"),
        deadlineAtMillis = (opt("deadlineAtMillis") as? Number)?.toLong(),
        replyUnsupported = optBoolean("replyUnsupported"),
        anchorMessageId = opt("anchorMessageId") as? String,
        nativeCallId = opt("nativeCallId") as? String,
    )
}

private fun String.fitsQuestionCommand(): Boolean =
    length <= AssistantStateFrames.MAX_JSON_CHARS && toByteArray(Charsets.UTF_8).size <= AssistantWireBudget.MAX_PAYLOAD_BYTES

private fun JSONObject.requiredString(key: String): String = (get(key) as String).also { require(it.isNotBlank()) }

private fun List<AgentQuestionAnswer>.toAnswerJson(secretQuestionIds: Set<String> = emptySet()) = toJson { answer ->
    JSONObject().apply {
        put("questionId", answer.questionId)
        put("selectedOptionIds", JSONArray(answer.selectedOptionIds))
        val text = answer.customText?.let { value ->
            if (answer.questionId in secretQuestionIds && value.isNotBlank()) SECRET_ANSWER_MASK else value
        }
        text?.let { put("customText", it) }
    }
}

private fun JSONArray.readAnswers(): List<AgentQuestionAnswer> = read { answer ->
    val selected = answer.getJSONArray("selectedOptionIds")
    AgentQuestionAnswer(
        questionId = answer.requiredString("questionId"),
        selectedOptionIds = List(selected.length()) { selected.get(it) as String },
        customText = if (answer.has("customText")) answer.get("customText") as String else null,
    )
}

private fun <T> JSONArray.read(decode: (JSONObject) -> T): List<T> = List(length()) { decode(getJSONObject(it)) }

private fun <T> List<T>.toJson(encode: (T) -> JSONObject): JSONArray = JSONArray().also { array ->
    forEach { array.put(encode(it)) }
}
