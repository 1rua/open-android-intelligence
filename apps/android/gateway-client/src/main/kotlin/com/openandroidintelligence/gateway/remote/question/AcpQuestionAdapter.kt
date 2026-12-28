package com.openandroidintelligence.gateway.remote.question

import com.openandroidintelligence.conversation.model.AgentQuestionAction
import com.openandroidintelligence.conversation.model.AgentQuestionForm
import com.openandroidintelligence.conversation.model.AgentQuestionItem
import com.openandroidintelligence.conversation.model.AgentQuestionState
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcChannel
import com.openandroidintelligence.gateway.remote.runtime.obj
import com.openandroidintelligence.gateway.schema.JsonValue

private fun questionPrefix(backend: String) = "acp:$backend:approval:"

/** 答案只能交给发布本次请求的连接，不能由历史消息生成可答句柄。 */
class AcpQuestionAdapter(
    private val backend: String,
    private val sessionId: String,
    private val channel: RemoteRpcChannel,
) {
    fun acceptLive(frame: JsonValue): RemoteQuestionUpdate.Present? {
        val request = frame.field("frame") ?: frame
        if (!isStructuredQuestionMethod(request.text("method"))) return null
        val params = request.questionParams(sessionId) ?: return null
        if (!params.validQuestionSource()) return null
        val handle = params.text("requestHandle") ?: return null
        val body = params.field("request") ?: params
        val textOnly = isTextQuestion(body.field("questions"))
        val form = decodeForm(body, textOnly) ?: return null
        return RemoteQuestionUpdate.Present(
            key = questionPrefix(backend) + handle,
            turnId = params.text("turnId"),
            form = form,
            canSubmit = true,
            canCancel = true,
            respond = { action -> respond(handle, form, textOnly, action) },
        )
    }

    // 显式轮次无效时不能降级绑定当前轮次，否则别轮终态可能关闭这张卡片。
    private fun JsonValue.validQuestionSource() =
        (field("backend") == null || text("backend") == backend) && (field("turnId") == null || text("turnId") != null)

    private fun isTextQuestion(items: JsonValue?) =
        items == null || (items is JsonValue.JArray && items.items.isEmpty())

    private fun decodeForm(body: JsonValue, textOnly: Boolean): AgentQuestionForm? {
        if (!textOnly) return decodeQuestionForm(body, QuestionDialect.ACP)
        val prompt = body.text("question") ?: body.text("prompt") ?: return null
        return AgentQuestionForm(title = body.text("title"),
            questions = listOf(AgentQuestionItem(id = "q-1", prompt = prompt, detail = body.text("detail"),
                isSecret = body.flag("isSecret") == true)))
    }

    private suspend fun respond(
        handle: String, form: AgentQuestionForm, textOnly: Boolean, action: AgentQuestionAction,
    ): RemoteQuestionResult {
        val args = when (action) {
            is AgentQuestionAction.Answer -> {
                // 顶层纯文本沿用 response，结构化问卷按题目顺序回填选项标签。
                val result = if (textOnly) {
                    if (!form.accepts(action.answers)) return RemoteQuestionResult.UNSUPPORTED_ANSWER
                    obj("response" to action.answers.single().customText)
                } else {
                    form.encodeAnswers(action.answers) ?: return RemoteQuestionResult.UNSUPPORTED_ANSWER
                }
                obj("requestHandle" to handle, "decision" to "allow-once", "result" to result)
            }
            AgentQuestionAction.Cancel -> obj("requestHandle" to handle, "decision" to "cancel")
        }
        return questionWrite { channel.invoke("agent.acp.respond", args).questionReceipt(action) }
    }
}

/** 移除也可能来自容量淘汰，仍待答的原请求可由 Host 重发。 */
fun acpQuestionRemoval(backend: String, value: JsonValue): RemoteQuestionUpdate.Ended? {
    val change = when (value.text("event")) {
        null -> value
        "attention.follow.event" -> value.field("data")
        else -> return null
    }
    if (change.text("type") != "remove") return null
    val key = change.text("itemId") ?: return null
    val prefix = questionPrefix(backend)
    if (!key.startsWith(prefix) || key.removePrefix(prefix).isBlank()) return null
    return RemoteQuestionUpdate.Ended(key, AgentQuestionState.CLOSED, recoverable = true)
}
