package com.openandroidintelligence.conversation.state

import com.openandroidintelligence.conversation.model.AgentQuestionAction
import com.openandroidintelligence.conversation.model.AgentQuestionAnswer
import com.openandroidintelligence.conversation.model.AgentQuestionForm
import com.openandroidintelligence.conversation.model.AgentQuestionId
import com.openandroidintelligence.conversation.workbench.REPLY_QUESTION_PREFIX
import com.openandroidintelligence.conversation.workbench.withReplyQuestions

/** 正文没有原生提交句柄。只认当前工作台仍在展示的同一个问题，动作中不能指定待发送的正文。 */
internal fun WorkbenchSession.submitReplyQuestion(
    thread: String, id: AgentQuestionId, action: AgentQuestionAction,
) {
    val current = state.value
    if (action !is AgentQuestionAction.Answer || !current.canSendReplyAnswer || pendingSubmission != null) return
    if (creationBlocksActiveThread()) return
    val rows = (current.displayedTimeline as? Loadable.Ready)?.value ?: return
    val card = rows.withReplyQuestions(thread, current.generation, current.agentQuestions).flatMap { it.replyQuestions }
        .singleOrNull { it.card.id == id }?.card ?: return
    if (!card.canSubmit || !card.form.accepts(action.answers)) return
    val client = "cm_" + id.value.removePrefix(REPLY_QUESTION_PREFIX).removePrefix("sha256:")
    if (atomsFor(thread)[client] != null) return
    // 独立的提交修订不消费输入栏中的文字、指令和附件，原会话始终随本次提交传递。
    val text = card.form.replyText(action.answers)
    val submission = DraftSubmission(text, emptyList(), -1L, thread, client, replyQuestion = true)
    beginLegacyTurn(thread)
    generationFactRevision++
    beginLocalSubmission(client, thread)
    submitVerifiedSubmission(submission, emptyMap())
}

private fun AgentQuestionForm.replyText(answers: List<AgentQuestionAnswer>): String {
    val byId = answers.associateBy { it.questionId }
    return questions.joinToString("\n\n") { item ->
        val answer = byId.getValue(item.id)
        val selected = item.options.filter { it.id in answer.selectedOptionIds }.map { it.title }
        val labels = selected + listOfNotNull(answer.customText)
        item.prompt + "\n" + labels.joinToString("\n")
    }
}
