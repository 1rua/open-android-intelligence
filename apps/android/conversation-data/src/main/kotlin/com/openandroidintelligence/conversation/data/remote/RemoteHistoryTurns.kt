package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.gateway.schema.Json
import com.openandroidintelligence.gateway.schema.JsonValue

/** 使用原生消息和轮次边界建索引。只有选中的记录进入正文投影。 */
internal class RemoteHistoryTurns(records: List<JsonValue>) {
    internal class Turn(val start: Int, val native: String?) {
        var userId: String? = null
        var hasUser = false
        var hasAnswer = false
        var ended = false
        val hasQuestionAndAnswer get() = hasUser && hasAnswer

        fun acceptsUser(identity: String?, user: HistoryUser): Boolean {
            if (ended) return false
            return !hasUser || identity != null && native == identity ||
                (user.chunk && !hasAnswer && (userId == null || user.id == userId))
        }
    }

    internal data class HistoryUser(val id: String?, val chunk: Boolean = false)

    val turns = buildList<Turn> { records.forEachIndexed { index, row -> record(row, index) } }

    private fun MutableList<Turn>.record(row: JsonValue, index: Int) {
        if (RemoteBodyVisibility.isHidden(row)) return
        val event = row.historyEvent()
        if (RemoteBodyVisibility.isHidden(event)) return
        when (event.historyKind()) {
            "turn/start" -> add(Turn(index, event.historyTurnIdentity()))
            "user/message", "user_message_chunk" -> event.historyUser()?.let { appendUser(index, event.historyTurnIdentity(), it) }
            "turn/end" -> lastOrNull()?.ended = true
            "assistant/message", "agent_message_chunk", "agent_message" -> {
                if (event.hasVisibleAnswer()) lastOrNull()?.hasAnswer = true
            }
        }
    }

    private fun MutableList<Turn>.appendUser(index: Int, identity: String?, user: HistoryUser) {
        val turn = lastOrNull()?.takeIf { it.acceptsUser(identity, user) } ?: Turn(index, identity).also(::add)
        turn.hasUser = true
        if (turn.userId == null) turn.userId = user.id
    }

    fun required(includePrevious: Boolean): Turn? {
        val last = turns.lastOrNull()
        return turns.lastOrNull { it.hasQuestionAndAnswer && (!includePrevious || it != last) }
    }
}

internal fun JsonValue.historyEvent(): JsonValue = at("event") ?: at("frame") ?: this

private fun JsonValue.historyUpdate(): JsonValue? = at("params")?.let { params -> params.at("update") ?: params }

private fun JsonValue.historyKind(): String? = text("type")?.takeUnless { it == "event" }
    ?: historyUpdate()?.let(::acpTimelineUpdateKind)

private fun JsonValue.historyTurnIdentity(): String? = at("data")?.let { data ->
    data.nonBlankText("turnId") ?: data.number("turn")?.toString() ?: data.nonBlankText("nativeTurnId")
}

private fun JsonValue.historyMessage(): JsonValue? = at("data")?.let { it.at("message") ?: it }

private fun JsonValue.historyUser(): RemoteHistoryTurns.HistoryUser? {
    val message = historyMessage() ?: return acpHistoryUser()
    if (RemoteBodyVisibility.isHidden(message) || RemoteBodyVisibility.isHidden(at("data") ?: this)) return null
    val source = RemoteBodyVisibility.sourceKind(message) ?: at("data")?.let(RemoteBodyVisibility::sourceKind)
    val blocks = message.array("content").orEmpty()
    val user = source == "user" || source == null && blocks.any { RemoteBodyVisibility.allowsUserBlock(it, false) }
    if (!user || blocks.any { it.text("type") in toolResults }) return null
    return RemoteHistoryTurns.HistoryUser(message.nonBlankText("id"))
}

private fun JsonValue.hasVisibleAnswer(): Boolean {
    val message = historyMessage() ?: return historyUpdate()?.at("content")?.isAnswerBlock() == true
    if (!RemoteBodyVisibility.allowsAssistantBody(message)) return false
    return message.array("content")?.any { it.isAnswerBlock() } ?: (message.nonBlankText("text") != null)
}

private fun JsonValue.isAnswerBlock(): Boolean {
    if (!RemoteBodyVisibility.allowsAssistantBody(this)) return false
    return when (text("type")) {
        "text" -> nonBlankText("text") != null
        "image", "attachment", "resource_link" -> true
        else -> false
    }
}

private val toolResults = setOf("tool-result", "tool_result", "function_result", "function_call_output")

private fun JsonValue.acpHistoryUser(): RemoteHistoryTurns.HistoryUser? {
    val params = at("params") ?: return null
    val update = historyUpdate() ?: return null
    if (isHiddenAcpTimelineUpdate(params, update)) return null
    if (update.at("content")?.let { RemoteBodyVisibility.allowsUserBlock(it, false) } != true) return null
    val id = update.nonBlankText("messageId")?.let { "remote-acp-user:message:$it" }
    return RemoteHistoryTurns.HistoryUser(id, chunk = true)
}

/** 交叠时核验原生事件身份，避免把重排视为原边界。 */
internal fun JsonValue.historyAnchor(): String {
    val event = historyEvent()
    val data = event.at("data")
    val message = event.historyMessage()
    return Json.canonical(Json.of(listOf(
        event.historyKind(), event.historyTurnIdentity(), data?.nonBlankText("nativeTurnId"),
        data?.number("step"), message?.nonBlankText("id"), data?.nonBlankText("callId"),
        data?.nonBlankText("toolCallId"), data?.at("call")?.nonBlankText("id"), event.historyUpdate()?.nonBlankText("messageId"),
        event.historyUpdate()?.at("content"),
    )))
}

/** 折叠回放会把保留的事件重新从零编号，归档消息 ID 仍保存原始序号。 */
internal fun JsonValue.historyMessageSequence(order: AcpFoldedHistoryOrder): Pair<Long, Long>? {
    val counter = historyMessage()?.nonBlankText("id")?.let(order::messageCounter) ?: return null
    return counter to (number("seq") ?: return null)
}
