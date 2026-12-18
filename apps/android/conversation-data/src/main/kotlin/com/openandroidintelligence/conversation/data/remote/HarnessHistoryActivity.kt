package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.conversation.remote.*
import com.openandroidintelligence.gateway.schema.JsonValue

/** Harness session/page 允许省略可选 activeTurnId；缺失时必须结合流式基线与 turn 生命周期判定活跃态。 */
internal fun harnessHistoryPage(result: JsonValue): RemoteHistoryPage {
    val base = sessionHistoryPage(result)
    explicitActivity(result, base)?.let { return it }
    val turns = HistoryActivity()
    base.records.forEachIndexed(turns::accept)
    return turns.snapshot(result, base)
}

private fun explicitActivity(result: JsonValue, base: RemoteHistoryPage): RemoteHistoryPage? {
    val explicitField = result.at("activeTurnId")
    if (explicitField != null) {
        val activeTurnId = (explicitField as? JsonValue.JString)?.value?.takeIf { it.isNotBlank() }
        if (activeTurnId != null || explicitField is JsonValue.JNull) {
            return base.copy(activeGenerationId = activeTurnId, activityKnown = true, explicitActiveGenerationId = activeTurnId)
        }
    }
    return null
}

private class HistoryActivity {
    private var openTurn: String? = null
    private var openTurnNumber: String? = null
    private var sawTurnEnd = false
    private var activityAfterLastTurnEnd = false
    fun accept(index: Int, record: JsonValue) {
        val event = record.at("event") ?: record
        when (event.text("type")) {
            "turn/start" -> begin(event, index)
            "turn/end" -> end(event)
            "user/message", "assistant/message", "tool/call", "tool/result" ->
                if (sawTurnEnd) activityAfterLastTurnEnd = true
        }
    }

    private fun begin(event: JsonValue, index: Int) {
        val data = event.at("data")
        val turnId = data?.text("turnId")?.takeIf { it.isNotBlank() }
        val turnNumber = data?.number("turn")?.toString()
        openTurn = turnId ?: turnNumber ?: "event:${event.number("seq") ?: index}"
        openTurnNumber = turnNumber
        activityAfterLastTurnEnd = true
    }

    private fun end(event: JsonValue) {
        val data = event.at("data")
        val endedId = data?.text("turnId")?.takeIf { it.isNotBlank() }
        val endedNumber = data?.number("turn")?.toString()
        val matchesOpen = openTurn == null ||
            (endedId == null && endedNumber == null) ||
            endedId == openTurn ||
            endedNumber == openTurn ||
            (endedNumber != null && endedNumber == openTurnNumber)
        if (matchesOpen) {
            openTurn = null
            openTurnNumber = null
        }
        sawTurnEnd = true
        activityAfterLastTurnEnd = false
    }

    fun snapshot(result: JsonValue, base: RemoteHistoryPage): RemoteHistoryPage {
        val activeAttempt = result.at("assistantStream")?.at("activeAttempt") as? JsonValue.JObject
        if (activeAttempt != null) {
            val attemptTurn = openTurn
                ?: activeAttempt.number("turn")?.toString()
                ?: activeAttempt.text("attemptId")?.takeIf { it.isNotBlank() }
            if (attemptTurn != null) {
                return base.copy(activeGenerationId = attemptTurn, activityKnown = true)
            }
        }
        if (openTurn != null) {
            return base.copy(activeGenerationId = openTurn, activityKnown = true)
        }
        if (sawTurnEnd && !activityAfterLastTurnEnd) {
            return base.copy(activeGenerationId = null, activityKnown = true)
        }
        return base.copy(activeGenerationId = null, activityKnown = false)
    }
}
