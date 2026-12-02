package com.openandroidintelligence.gateway.remote.question

import com.openandroidintelligence.conversation.model.AgentQuestionAction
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
        val form = decodeQuestionForm(params, cursor = true) ?: return null
        return RemoteQuestionUpdate.Present(
            key = CURSOR_QUESTION_PREFIX + handle,
            form = form,
            canSubmit = true,
            canCancel = true,
            respond = respond@{ action ->
                val args = when (action) {
                    is AgentQuestionAction.Answer -> obj(
                        "requestHandle" to handle,
                        "decision" to "allow-once",
                        "result" to (form.encodeAnswers(action.answers) ?: return@respond RemoteQuestionResult.UNSUPPORTED_ANSWER),
                    )
                    AgentQuestionAction.Cancel -> obj("requestHandle" to handle, "decision" to "cancel")
                }
                questionWrite {
                    val result = channel.invoke("agent.acp.respond", args)
                    if (result.flag("resolved") != true) RemoteQuestionResult.UNKNOWN
                    else if (action is AgentQuestionAction.Answer) RemoteQuestionResult.ANSWERED
                    else RemoteQuestionResult.CANCELLED
                }
            },
        )
    }
}

/** attention 只报告待处理项离开列表，无法从 remove 推断回答或取消。 */
fun cursorQuestionRemoval(value: JsonValue): RemoteQuestionUpdate.Ended? {
    val change = when (value.text("event")) {
        null -> value
        "attention.follow.event" -> value.field("data")
        else -> return null
    }
    if (change.text("type") != "remove") return null
    val key = change.text("itemId") ?: return null
    if (!key.startsWith(CURSOR_QUESTION_PREFIX) || key.removePrefix(CURSOR_QUESTION_PREFIX).isBlank()) return null
    return RemoteQuestionUpdate.Ended(key, AgentQuestionState.CLOSED)
}
