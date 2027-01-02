package com.openandroidintelligence.gateway.remote.question

import com.openandroidintelligence.conversation.model.AgentQuestionAction
import com.openandroidintelligence.conversation.model.AgentQuestionAnswer
import com.openandroidintelligence.conversation.model.AgentQuestionForm
import com.openandroidintelligence.conversation.model.AgentQuestionItem
import com.openandroidintelligence.conversation.model.AgentQuestionOption
import com.openandroidintelligence.conversation.model.NativeExecutionStep
import com.openandroidintelligence.gateway.remote.protocol.RemoteWireJson
import com.openandroidintelligence.gateway.remote.rpc.RemoteDeliveryOutcome
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcException
import com.openandroidintelligence.gateway.remote.rpc.recordRemoteFailure
import com.openandroidintelligence.gateway.remote.rpc.remoteOperation
import com.openandroidintelligence.gateway.remote.runtime.obj
import com.openandroidintelligence.gateway.schema.Json
import com.openandroidintelligence.gateway.schema.JsonFields
import com.openandroidintelligence.gateway.schema.JsonValue

internal fun JsonValue?.field(name: String) = JsonFields.field(this as? JsonValue.JObject, name)
internal fun JsonValue?.text(name: String) = JsonFields.string(this as? JsonValue.JObject, name)?.takeIf(String::isNotBlank)
internal fun JsonValue?.flag(name: String) = JsonFields.bool(this as? JsonValue.JObject, name)
internal fun JsonValue?.number(name: String) = JsonFields.long(this as? JsonValue.JObject, name)
internal fun JsonValue?.rows(name: String) = (field(name) as? JsonValue.JArray)?.items

internal const val CODEX_USER_INPUT = "item/tool/requestUserInput"

fun isStructuredQuestionMethod(method: String?): Boolean = when (method) {
    "cursor/ask_question", "session/ask_question", "ask_question", "user-questions/request", CODEX_USER_INPUT -> true
    else -> false
}

/** 工具参数仅供展开记录时查阅。截断或非结构化参数保留原详情，不能生成可提交的请求。 */
fun readQuestionToolRecord(method: String, arguments: String): AgentQuestionForm? {
    if (!isStructuredQuestionMethod(method) && method != "request_user_input" && method != "ask_user_question") return null
    val body = RemoteWireJson.parseObjectCandidate(arguments) ?: return null
    return decodeQuestionForm(body, QuestionDialect.ACP)
}

// 全敏感问卷经逐题校验后只存确认状态，不将空答案列表视为确认。
private val redactedConfirmation = Json.canonical(obj("answered" to true, "redacted" to true))

/** 只接受已由原生调用编号配对的完整问答记录，待答和失败记录不能用作答案。 */
fun readConfirmedQuestionRecord(arguments: String, output: String): Pair<AgentQuestionForm, List<AgentQuestionAnswer>>? {
    val form = decodeQuestionForm(RemoteWireJson.parseObjectCandidate(arguments)) ?: return null
    if (output == redactedConfirmation && form.questions.all { it.isSecret }) return form to emptyList()
    val result = RemoteWireJson.parseObjectCandidate(output) ?: return null
    if (result.isPendingOrFailed()) return null
    val answers = decodeHarnessAnswers(result)
    if (answers.size != result.rows("answers")?.size) return null
    // 镜像会先移除敏感答案，仍须逐项核对其余问题，不能把缺失的普通答案认作已确认。
    val visible = form.copy(questions = form.questions.filterNot { it.isSecret })
    if (!form.accepts(answers) && !visible.accepts(answers)) return null
    return form to form.displayAnswers(answers)
}

private fun JsonValue.isPendingOrFailed() =
    flag("pending") == true || field("error") != null || flag("isError") == true

private fun AgentQuestionForm.confirmedOutput(answers: List<AgentQuestionAnswer>): String? {
    val visible = questions.filterNot { it.isSecret }
    if (visible.isEmpty()) return redactedConfirmation
    return copy(questions = visible).encodeAnswers(answers)?.let(Json::canonical)
}

/** 已确认的敏感答案也不能进入工具详情和本机记录。只重新编码能核对的普通题目。 */
fun NativeExecutionStep.withoutSecretQuestionOutput(): NativeExecutionStep {
    if (toolName != "ask_user_question") return this
    val raw = output ?: return this
    val body = RemoteWireJson.parseObjectCandidate(arguments)
    if (body.rows("questions")?.none { it.flag("isSecret") == true } == true) return this
    // 仅保留可供迟答核验的等待凭据，拒绝夹带任何原始回答。
    if (awaitsLateQuestion()) return copy(output = Json.canonical(obj("pending" to true, "callId" to stepId)))
    val (form, answers) = readConfirmedQuestionRecord(arguments, raw) ?: return copy(output = null)
    return copy(output = form.confirmedOutput(answers))
}

/** 已核验的迟答，不保留原文和敏感题的答案。 */
class ConfirmedLateQuestion internal constructor(private val form: AgentQuestionForm, private val output: String) {
    fun outputFor(step: NativeExecutionStep): String? {
        if (!step.awaitsLateQuestion()) return null
        val original = decodeQuestionForm(RemoteWireJson.parseObjectCandidate(step.arguments))
        return output.takeIf { original == form }
    }
}

fun readConfirmedLateQuestion(callId: String, text: String): ConfirmedLateQuestion? {
    val reply = RemoteWireJson.parseObjectCandidate(text) ?: return null
    if (reply.text("kind") != "answer_to_pending_question" || reply.text("tool") != "ask_user_question" || reply.text("callId") != callId) return null
    val (form, answers) = readConfirmedQuestionRecord(text, text) ?: return null
    return ConfirmedLateQuestion(form, form.confirmedOutput(answers) ?: return null)
}

/** 上翻旧页只允许相同原生调用补齐等待中的答案，旧页不能重写已经确认的结果。 */
fun NativeExecutionStep.withConfirmedReplyFrom(record: NativeExecutionStep): NativeExecutionStep {
    if (!awaitsLateQuestion() || stepId != record.stepId || toolName != record.toolName ||
        record.status != com.openandroidintelligence.conversation.model.NativeExecutionStatus.COMPLETED) return this
    val answer = record.withoutSecretQuestionOutput().output ?: return this
    val (form, _) = readConfirmedQuestionRecord(record.arguments, answer) ?: return this
    if (form != decodeQuestionForm(RemoteWireJson.parseObjectCandidate(arguments))) return this
    return copy(output = answer, status = record.status, revision = maxOf(revision, record.revision))
}

private fun NativeExecutionStep.awaitsLateQuestion(): Boolean {
    if (toolName != "ask_user_question") return false
    val previous = RemoteWireJson.parseObjectCandidate(output ?: return false) ?: return false
    return previous.flag("pending") == true && previous.text("callId") == stepId
}

/** 至少有一个会话标识，且同时携带两个标识时必须一致。 */
internal fun JsonValue.questionParams(sessionId: String): JsonValue? {
    val params = field("params") ?: return null
    val ids = listOfNotNull(params.field("sessionId"), params.field("threadId"))
    return params.takeIf { ids.isNotEmpty() && ids.all { it == JsonValue.JString(sessionId) } }
}

internal enum class QuestionDialect { HARNESS, ACP, CODEX }

internal fun decodeQuestionForm(
    value: JsonValue?, dialect: QuestionDialect = QuestionDialect.HARNESS,
): AgentQuestionForm? {
    val rows = value.rows("questions")?.takeIf { it.isNotEmpty() } ?: return null
    val questions = rows.mapIndexed { index, row ->
        val id = row.text("id") ?: if (dialect == QuestionDialect.ACP && row.field("id") == null) "q-${index + 1}" else return null
        val prompt = if (dialect == QuestionDialect.HARNESS) row.text("question") else row.text("prompt") ?: row.text("question")
        val options = decodeOptions(row.field("options"), dialect) ?: return null
        questionItem(row, id, prompt ?: return null, options, dialect)
    }
    if (questions.distinctBy { it.id }.size != questions.size) return null
    return AgentQuestionForm(title = value.text("title"), questions = questions)
}

private fun decodeOptions(rawOptions: JsonValue?, dialect: QuestionDialect): List<AgentQuestionOption>? {
    if (rawOptions == null || rawOptions == JsonValue.JNull && dialect != QuestionDialect.HARNESS) return emptyList()
    if (rawOptions !is JsonValue.JArray) return null
    val options = rawOptions.items.map { decodeOption(it, dialect) ?: return null }
    if (options.distinctBy { it.id }.size != options.size || options.distinctBy { it.title }.size != options.size) return null
    return options
}

private fun decodeOption(option: JsonValue, dialect: QuestionDialect): AgentQuestionOption? {
    val wireId = option.text("id")?.takeIf { dialect == QuestionDialect.ACP }
    // 部分 ACP 工具直接给字符串数组，选项原文就是回传标签。
    val plain = (option as? JsonValue.JString)?.value?.takeIf { dialect == QuestionDialect.ACP && it.isNotBlank() }
    val label = plain ?: option.text("label") ?: wireId ?: return null
    return AgentQuestionOption(wireId ?: label, label, option.text("description"))
}

private fun acceptsMultiple(row: JsonValue, dialect: QuestionDialect): Boolean =
    row.flag("multiSelect") == true || row.flag("multi_select") == true || (dialect == QuestionDialect.ACP &&
        (row.flag("allowMultiple") == true || row.flag("is_multi_select") == true))

private fun questionItem(
    row: JsonValue, id: String, prompt: String, options: List<AgentQuestionOption>, dialect: QuestionDialect,
): AgentQuestionItem {
    // DSH 的权限问法只接受协议中给出的固定动作。无选项的文本题不受 isOther 限制。
    val fixedChoices = dialect == QuestionDialect.HARNESS && row.field("intent").text("kind") == "approval"
    val other = row.flag("isOther")?.takeIf { dialect != QuestionDialect.HARNESS && options.isNotEmpty() }
    return AgentQuestionItem(
        id = id,
        prompt = prompt,
        title = row.text("header") ?: row.text("title"),
        detail = row.text("detail"),
        isSecret = row.flag("isSecret") == true,
        options = options,
        multiple = acceptsMultiple(row, dialect),
        allowsCustom = !fixedChoices && (row.flag("allowsCustom") ?: row.flag("allowCustom") ?: other ?: true),
    )
}

internal fun JsonValue.questionReceipt(action: AgentQuestionAction): RemoteQuestionResult {
    val error = field("error")?.takeUnless { it == JsonValue.JNull }
    if (error != null || flag("ok") == false) return rejectedQuestionWrite(error.text("code") ?: text("code"))
    if (flag("resolved") != true) return RemoteQuestionResult.UNKNOWN
    return if (action is AgentQuestionAction.Answer) RemoteQuestionResult.ANSWERED else RemoteQuestionResult.CANCELLED
}

/** 原客户端按题目顺序发送选项标签。通用表单使用选项身份，编码时恢复协议标签。 */
internal fun AgentQuestionForm.encodeAnswers(answers: List<AgentQuestionAnswer>): JsonValue.JObject? {
    if (!accepts(answers)) return null
    val byId = answers.associateBy { it.questionId }
    return obj("answers" to questions.map { question ->
        val answer = byId.getValue(question.id)
        val labels = question.options.associate { it.id to it.title }
        val fields = mutableListOf<Pair<String, Any?>>(
            "id" to answer.questionId,
            "selected" to answer.selectedOptionIds.map(labels::getValue),
        )
        answer.customText?.let { fields += "custom" to it }
        obj(*fields.toTypedArray())
    })
}

internal fun decodeHarnessAnswers(row: JsonValue): List<AgentQuestionAnswer> = row.rows("answers")?.mapNotNull { answer ->
    val id = answer.text("id") ?: return@mapNotNull null
    val selected = answer.rows("selected") ?: return@mapNotNull null
    val ids = selected.map { (it as? JsonValue.JString)?.value?.takeIf(String::isNotBlank) ?: return@mapNotNull null }
    AgentQuestionAnswer(id, ids, answer.text("custom"))
}.orEmpty()

internal fun rejectedQuestionWrite(code: String?): RemoteQuestionResult = when (code) {
    "APPROVAL_EXPIRED", "APPROVAL_WITHDRAWN", "APPROVAL_ALREADY_RESOLVED", "APPROVAL_NOT_FOUND",
    "ACP_REQUEST_NOT_FOUND", "REQUEST_NOT_FOUND", "-32601",
    "CODEX_APPROVAL_NOT_FOUND", "CODEX_CONNECTION_CLOSED", "ACP_APPROVAL_NOT_FOUND", "method-not-found",
    "CURSOR_APPROVAL_NOT_FOUND", "ACP_CONNECTION_CLOSED", "CONNECTION_CLOSED", "RPC_CLOSED",
    "METHOD_NOT_ALLOWED", "METHOD_NOT_FOUND", "PERMISSION_NOT_PENDING", "ASK_CANCELLED", "ASK_TIMED_OUT",
    "gateway/invocation-unavailable", "gateway/method-unavailable", "gateway/interactions-forbidden" -> RemoteQuestionResult.CLOSED
    "BAD_ANSWER", "BAD_QUESTION_ANSWER", "INVALID_MESSAGE", "APPROVAL_UNSUPPORTED", "NOT_IMPLEMENTED" ->
        RemoteQuestionResult.UNSUPPORTED_ANSWER
    "REPLY_QUEUED" -> RemoteQuestionResult.QUEUED
    "REQUEST_CONFLICT", "RATE_LIMITED" -> RemoteQuestionResult.RETRY
    else -> RemoteQuestionResult.UNKNOWN
}

internal suspend fun questionWrite(block: suspend () -> RemoteQuestionResult): RemoteQuestionResult =
    remoteOperation { block() }.getOrElse { failure ->
        if (failure !is RemoteRpcException) {
            // 无法确认发送进度时，保留未知结果，防止重复提交。
            recordRemoteFailure("QUESTION_WRITE_UNKNOWN", failure)
            return@getOrElse RemoteQuestionResult.UNKNOWN
        }
        when (failure.deliveryOutcome) {
            RemoteDeliveryOutcome.NOT_SENT -> RemoteQuestionResult.RETRY
            RemoteDeliveryOutcome.UNKNOWN -> RemoteQuestionResult.UNKNOWN
            RemoteDeliveryOutcome.REJECTED -> rejectedQuestionWrite(failure.diagnostic?.wireCode ?: failure.code)
        }
    }
