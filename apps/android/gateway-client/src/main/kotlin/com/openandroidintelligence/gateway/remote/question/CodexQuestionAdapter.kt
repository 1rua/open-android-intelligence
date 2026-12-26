package com.openandroidintelligence.gateway.remote.question

import com.openandroidintelligence.conversation.model.AgentQuestionAction
import com.openandroidintelligence.conversation.model.AgentQuestionForm
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcChannel
import com.openandroidintelligence.gateway.remote.runtime.obj
import com.openandroidintelligence.gateway.schema.JsonValue

/** 使用 Host 分配的请求句柄答复，不将上游 JSON-RPC 编号当作答复权限。 */
class CodexQuestionAdapter(private val sessionId: String, private val channel: RemoteRpcChannel) {
    fun acceptLive(frame: JsonValue): RemoteQuestionUpdate.Present? {
        val request = frame.field("frame") ?: frame
        if (request.text("method") != CODEX_USER_INPUT) return null
        val params = request.questionParams(sessionId) ?: return null
        val turnId = params.text("turnId")
        if (params.field("turnId") != null && turnId == null) return null
        val handle = params.text("requestHandle") ?: return null
        val form = decodeQuestionForm(params, QuestionDialect.CODEX) ?: return null
        return RemoteQuestionUpdate.Present(
            key = "codex:approval:$handle",
            turnId = turnId,
            form = form,
            canSubmit = true,
            canCancel = true,
            respond = { respond(handle, form, it) },
        )
    }

    private suspend fun respond(
        handle: String, form: AgentQuestionForm, action: AgentQuestionAction,
    ): RemoteQuestionResult {
        val args = when (action) {
            is AgentQuestionAction.Answer -> {
                if (!form.accepts(action.answers)) return RemoteQuestionResult.UNSUPPORTED_ANSWER
                // Codex 使用选项标签作标识，每道题对应一个字符串数组，附加文本排在选择之后。
                val byId = action.answers.associateBy { it.questionId }
                val answers = form.questions.associate { question ->
                    val answer = byId.getValue(question.id)
                    question.id to obj("answers" to (answer.selectedOptionIds + listOfNotNull(answer.customText)))
                }
                obj("requestHandle" to handle, "decision" to "accept", "result" to obj("answers" to answers))
            }
            AgentQuestionAction.Cancel -> obj("requestHandle" to handle, "decision" to "decline")
        }
        // 老宿主可能拒收 result。丢弃答案后重试相当于误发一次批准。
        return questionWrite { channel.invoke("codex.app.respond", args).questionReceipt(action) }
    }
}
