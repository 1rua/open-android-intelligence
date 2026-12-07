package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.conversation.ports.VerifiedConversationEvent
import com.openandroidintelligence.gateway.schema.JsonValue

/** Session V3 临时尝试只与同会话、同轮同一步且位于起始游标之后的归档关联。 */
internal class HarnessReplyAttempts(private val correlateArchive: Boolean) {
    private data class Step(val turn: Long, val step: Long)
    private data class Attempt(val step: Step, val startedAfterSeq: Long)
    private data class Replacement(val messageId: String, val attemptId: String)

    private val active = mutableMapOf<String, Attempt>()
    private val retired = linkedSetOf<String>()
    private val replacements = linkedMapOf<Long, Replacement>()

    fun acceptSnapshot(frame: JsonValue, allowsEnvelope: Boolean): Boolean = accept(
        frame, allowsEnvelope && RemoteBodyVisibility.allowsAssistantBody(frame) &&
            frame.at("message")?.let(RemoteBodyVisibility::allowsAssistantBody) != false,
    )

    fun acceptLive(frame: JsonValue, envelope: JsonValue): Boolean = accept(
        frame, frame.text("type") == "start" && RemoteBodyVisibility.allowsAssistantBody(envelope) &&
            RemoteBodyVisibility.allowsAssistantBody(frame),
    )

    private fun accept(frame: JsonValue, hasVisibleStart: Boolean): Boolean {
        if (!correlateArchive) return true
        val attemptId = frame.nonBlankText("attemptId") ?: return true
        if (attemptId in retired) return false
        if (hasVisibleStart) register(attemptId, frame)
        return true
    }

    private fun register(attemptId: String, frame: JsonValue) {
        val step = frame.replyStep() ?: return
        val start = frame.number("startedAfterSeq")?.takeIf { it >= 0L } ?: return
        active.putIfAbsent(attemptId, Attempt(step, start))
    }

    fun forget(attemptId: String) { active.remove(attemptId) }

    fun reconcile(
        event: JsonValue, projected: List<VerifiedConversationEvent>,
        retract: (String) -> VerifiedConversationEvent.TimelineTombstoned,
    ): List<VerifiedConversationEvent> {
        if (!correlateArchive || event.text("type") != "assistant/message") return projected
        val sequence = event.number("seq") ?: return projected
        val data = event.at("data") ?: return projected
        val messageId = (data.at("message") ?: data).nonBlankText("id") ?: return projected
        val attemptId = linkedAttempt(sequence, messageId, data, projected) ?: return projected
        val retraction = retract(attemptId)
        // 归档工具结果也可能更新旧行，同批投影只发布撤回和持久行。
        return listOf(retraction) + projected.filterNot {
            it is VerifiedConversationEvent.TimelineUpsert && it.message.id == retraction.messageId
        }
    }

    private fun linkedAttempt(
        sequence: Long, messageId: String, data: JsonValue, projected: List<VerifiedConversationEvent>,
    ): String? {
        replacements[sequence]?.let { return it.takeIf { previous -> previous.messageId == messageId }?.attemptId }
        val row = projected.filterIsInstance<VerifiedConversationEvent.TimelineUpsert>()
            .firstOrNull { it.message.id == messageId }?.message ?: return null
        if (row.sender != "assistant" || row.state != "CONFIRMED" || row.localPlaceholder) return null
        return confirm(sequence, messageId, data)
    }

    private fun confirm(sequence: Long, messageId: String, record: JsonValue): String? {
        val step = record.replyStep() ?: return null
        // 若同一步有多次尝试，等待宿主用 end 帧明确撤下各自的临时行。
        val attemptId = active.entries.singleOrNull { (_, attempt) ->
            attempt.step == step && attempt.startedAfterSeq < sequence
        }?.key ?: return null
        active.remove(attemptId)
        retired += attemptId
        replacements[sequence] = Replacement(messageId, attemptId)
        if (retired.size > 4096) retired.remove(retired.first())
        if (replacements.size > 4096) replacements.remove(replacements.keys.first())
        return attemptId
    }

    private fun JsonValue.replyStep(): Step? {
        val turn = number("turn")?.takeIf { it > 0L } ?: return null
        val step = number("step")?.takeIf { it > 0L } ?: return null
        return Step(turn, step)
    }
}
