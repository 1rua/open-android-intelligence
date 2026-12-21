package com.openandroidintelligence.gateway.remote.question

import com.openandroidintelligence.conversation.model.AgentQuestionAction
import com.openandroidintelligence.conversation.model.AgentQuestionForm
import com.openandroidintelligence.conversation.model.AgentQuestionItem
import com.openandroidintelligence.conversation.model.AgentQuestionState
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcChannel
import com.openandroidintelligence.gateway.remote.runtime.obj
import com.openandroidintelligence.gateway.schema.JsonValue

private const val CURSOR_QUESTION_PREFIX = "acp:cursor:approval:"

class CursorQuestionAdapter(private val sessionId: String, private val channel: RemoteRpcChannel) {
    fun acceptLive(frame: JsonValue): RemoteQuestionUpdate.Present? {
        val request = frame.field("frame") ?: frame
        if (request.text("method") != "cursor/ask_question") return null
        val params = request.field("params")
        if (params.text("sessionId") != sessionId) return null
        val handle = params.text("requestHandle") ?: return null
        val items = params.field("questions")
        val textOnly = items == null || (items is JsonValue.JArray && items.items.isEmpty())
        val form = if (textOnly) {
            val prompt = params.text("question") ?: return null
            AgentQuestionForm(
                title = params.text("title"),
                questions = listOf(AgentQuestionItem(id = "q-1", prompt = prompt, detail = params.text("detail"))),
            )
        } else {
            decodeQuestionForm(params, cursor = true) ?: return null
        }
        return RemoteQuestionUpdate.Present(
            key = CURSOR_QUESTION_PREFIX + handle,
            form = form,
            canSubmit = true,
            canCancel = true,
            respond = { action -> respond(handle, form, textOnly, action) },
        )
    }

    private suspend fun respond(
        handle: String, form: AgentQuestionForm, textOnly: Boolean, action: AgentQuestionAction,
    ): RemoteQuestionResult {
        val args = when (action) {
            is AgentQuestionAction.Answer -> {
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
        return questionWrite {
            val result = channel.invoke("agent.acp.respond", args)
            if (result.flag("resolved") != true) RemoteQuestionResult.UNKNOWN
            else if (action is AgentQuestionAction.Answer) RemoteQuestionResult.ANSWERED
            else RemoteQuestionResult.CANCELLED
        }
    }
}

/** attention 的移除也可能来自容量淘汰，仍待答的原请求可由 Host 重发。 */
fun cursorQuestionRemoval(value: JsonValue): RemoteQuestionUpdate.Ended? {
    val change = when (value.text("event")) {
        null -> value
        "attention.follow.event" -> value.field("data")
        else -> return null
    }
    if (change.text("type") != "remove") return null
    val key = change.text("itemId") ?: return null
    if (!key.startsWith(CURSOR_QUESTION_PREFIX) || key.removePrefix(CURSOR_QUESTION_PREFIX).isBlank()) return null
    return RemoteQuestionUpdate.Ended(key, AgentQuestionState.CLOSED, recoverable = true)
}
