package com.openandroidintelligence.gateway.remote.question

import com.openandroidintelligence.conversation.model.AgentQuestionAnswer
import com.openandroidintelligence.conversation.model.AgentQuestionForm
import com.openandroidintelligence.conversation.model.AgentQuestionItem
import com.openandroidintelligence.conversation.model.AgentQuestionOption
import com.openandroidintelligence.gateway.remote.rpc.RemoteDeliveryOutcome
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcException
import com.openandroidintelligence.gateway.remote.rpc.recordRemoteFailure
import com.openandroidintelligence.gateway.remote.rpc.remoteOperation
import com.openandroidintelligence.gateway.remote.runtime.obj
import com.openandroidintelligence.gateway.schema.JsonFields
import com.openandroidintelligence.gateway.schema.JsonValue

internal fun JsonValue?.field(name: String) = JsonFields.field(this as? JsonValue.JObject, name)
internal fun JsonValue?.text(name: String) = JsonFields.string(this as? JsonValue.JObject, name)?.takeIf(String::isNotBlank)
internal fun JsonValue?.flag(name: String) = JsonFields.bool(this as? JsonValue.JObject, name)
internal fun JsonValue?.number(name: String) = JsonFields.long(this as? JsonValue.JObject, name)
internal fun JsonValue?.rows(name: String) = (field(name) as? JsonValue.JArray)?.items

internal fun decodeQuestionForm(value: JsonValue?, cursor: Boolean = false): AgentQuestionForm? {
    val rows = value.rows("questions")?.takeIf { it.isNotEmpty() } ?: return null
    val questions = rows.mapIndexed { index, row ->
        val id = row.text("id") ?: if (cursor && row.field("id") == null) "q-${index + 1}" else return null
        val prompt = (if (cursor) row.text("prompt") ?: row.text("question") else row.text("question")) ?: return null
        val options = decodeOptions(row.field("options"), cursor) ?: return null
        questionItem(row, id, prompt, options, cursor)
    }
    if (questions.distinctBy { it.id }.size != questions.size) return null
    return AgentQuestionForm(title = value.text("title"), questions = questions)
}

private fun decodeOptions(rawOptions: JsonValue?, cursor: Boolean): List<AgentQuestionOption>? {
    if (rawOptions == null) return emptyList()
    if (rawOptions !is JsonValue.JArray) return null
    val options = rawOptions.items.map { option ->
        val wireId = option.text("id")
        val label = (option.text("label") ?: wireId?.takeIf { cursor }) ?: return null
        AgentQuestionOption(if (cursor) wireId ?: label else label, label, option.text("description"))
    }
    if (options.distinctBy { it.id }.size != options.size || options.distinctBy { it.title }.size != options.size) return null
    return options
}

private fun questionItem(
    row: JsonValue, id: String, prompt: String, options: List<AgentQuestionOption>, cursor: Boolean,
): AgentQuestionItem {
    // DSH 的权限问法只接受协议中给出的固定动作。
    val fixedChoices = !cursor && row.field("intent").text("kind") == "approval"
    return AgentQuestionItem(
        id = id,
        prompt = prompt,
        title = row.text("header") ?: row.text("title"),
        detail = row.text("detail"),
        options = options,
        multiple = row.flag("multiSelect") == true || (cursor && row.flag("allowMultiple") == true),
        allowsCustom = !fixedChoices && (row.flag("allowsCustom") ?: row.flag("allowCustom") ?: true),
    )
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
    "CURSOR_APPROVAL_NOT_FOUND", "ACP_CONNECTION_CLOSED", "CONNECTION_CLOSED", "RPC_CLOSED",
    "METHOD_NOT_ALLOWED", "METHOD_NOT_FOUND", "PERMISSION_NOT_PENDING", "ASK_CANCELLED", "ASK_TIMED_OUT",
    "gateway/invocation-unavailable", "gateway/method-unavailable", "gateway/interactions-forbidden" -> RemoteQuestionResult.CLOSED
    "BAD_ANSWER", "BAD_QUESTION_ANSWER", "INVALID_MESSAGE" -> RemoteQuestionResult.UNSUPPORTED_ANSWER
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
