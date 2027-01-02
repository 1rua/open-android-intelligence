package com.openandroidintelligence.conversation.workbench

import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import com.openandroidintelligence.conversation.model.AgentQuestionCard
import com.openandroidintelligence.conversation.model.AgentQuestionId
import com.openandroidintelligence.conversation.model.AgentQuestionState
import com.openandroidintelligence.conversation.model.GenerationState
import com.openandroidintelligence.conversation.state.TimelineEntry
import com.openandroidintelligence.gateway.remote.question.readQuestionToolRecord
import com.openandroidintelligence.gateway.schema.Json

/** 原文偏移只供展示使用，复制、已读位置和归档始终以原消息为准。 */
data class ReplyQuestion(val range: IntRange, val card: AgentQuestionCard, val representedByTool: Boolean = false)

private const val OPEN = "<ask_user_question>"
private const val CLOSE = "</ask_user_question>"
internal const val REPLY_QUESTION_PREFIX = "reply-question:"
internal val LocalReplyAction = compositionLocalOf<AgentQuestionActionHandler?> { null }

internal fun List<TimelineEntry>.withReplyQuestions(
    threadId: String?, generation: GenerationState?, native: List<AgentQuestionCard>,
): List<TimelineEntry> {
    if (threadId == null || none { OPEN in it.text }) return this
    val invitations = native.filter { it.conversationId == threadId }
    return mapIndexed { index, entry ->
        if (!entry.isAnswerEligible() || entry.sender != "assistant" || entry.isMeta || OPEN !in entry.text) entry
        else {
            val latest = index == lastIndex && entry.canAnswerReply(generation)
            val questions = entry.questionsInReply(threadId, latest).map { question ->
                question.respectNativeRequests(invitations)
            }
            entry.copy(replyQuestions = questions)
        }
    }
}

private val completedReplies = setOf(null, GenerationState.IDLE, GenerationState.COMPLETED)

private fun TimelineEntry.canAnswerReply(generation: GenerationState?) =
    generation in completedReplies && executionGenerationState in completedReplies && failure == null &&
        messageStatus != com.openandroidintelligence.conversation.ports.AgentMessageStatus.FAILED

/** 重连恢复的邀请可能没有消息位置。只撤下对应的正文表单，其他问题在原生请求处理期间保持只读。 */
private fun ReplyQuestion.respectNativeRequests(native: List<AgentQuestionCard>): ReplyQuestion {
    val pending = native.filter { it.state in activeQuestionStates }
    val matching = native.any { other ->
        (other.anchorMessageId == card.anchorMessageId || card.canSubmit && other in pending) &&
            other.form.questions.map { it.id to it.prompt } == card.form.questions.map { it.id to it.prompt }
    }
    if (!matching && pending.isEmpty()) return this
    return copy(card = card.copy(canSubmit = false), representedByTool = matching)
}

private val activeQuestionStates = setOf(
    AgentQuestionState.PENDING, AgentQuestionState.SUBMITTING, AgentQuestionState.RECEIVED,
    AgentQuestionState.CONFIRMING, AgentQuestionState.QUEUED,
)

/** 跳过代码围栏、折叠示例和行内代码，避免把示例当作下一轮输入。 */
private fun String.questionStart(from: Int, protected: List<DetailsTextSpan>): Int {
    var index = from
    while (index < length) {
        val range = protected.firstOrNull { index == it.start }
        if (range != null) index = range.end
        else if (this[index] == '`') index = skipClosedCodeSpan(this, index, length) ?: (index + 1)
        else if (startsWith(OPEN, index) && getOrNull(index - 1) != '\\') return index
        else index++
    }
    return -1
}

private fun TimelineEntry.questionsInReply(thread: String, latest: Boolean): List<ReplyQuestion> {
    val protected = findProtectedExecutionRanges(text)
    var cursor = StreamingReplySource().start(this)
    val found = mutableListOf<ReplyQuestion>()
    while (cursor < text.length) {
        val start = text.questionStart(cursor, protected)
        if (start < 0) break
        cursor = start + OPEN.length
        val end = text.indexOf(CLOSE, cursor)
        if (end < 0) break
        val body = text.substring(cursor, end)
        cursor = end + CLOSE.length
        val form = readQuestionToolRecord("ask_user_question", body) ?: continue
        val identity = Json.sha256(Json.of(listOf(thread, key, start, body)))
        val card = AgentQuestionCard(
            AgentQuestionId(REPLY_QUESTION_PREFIX + identity), thread, form, timestamp,
            canSubmit = latest && !isStreaming && form.questions.none { it.isSecret },
            anchorMessageId = key,
        )
        found += ReplyQuestion(start until cursor, card)
    }
    return found
}

@Composable
internal fun ReplyQuestionBody(
    entry: TimelineEntry, sourceStart: Int, displayed: String, modifier: Modifier,
) {
    val dispatch = LocalReplyAction.current
    Column(modifier) {
        var offset = 0
        for ((range, card, represented) in entry.replyQuestions) {
            val start = range.first - sourceStart
            if (start < offset || start >= displayed.length) continue
            ReplyParagraph(displayed.substring(offset, start))
            offset = range.last + 1 - sourceStart
            if (offset > displayed.length) break
            if (!represented) ReplyCard(card, dispatch)
        }
        if (offset < displayed.length) ReplyParagraph(displayed.substring(offset))
    }
}

@Composable
private fun ReplyCard(card: AgentQuestionCard, dispatch: AgentQuestionActionHandler?) {
    key(card.id) {
        val visible = if (dispatch == null) card.copy(canSubmit = false) else card
        AgentQuestionCardView(visible, dispatch != null, dispatch?.let { send ->
            { action -> send(card.conversationId, card.id, action) }
        })
    }
}

@Composable
private fun ReplyParagraph(text: String) {
    if (text.isNotBlank()) MarkdownDocumentView(blocks = remember(text) { MarkdownParser.parse(text) }, isStreaming = false)
}
