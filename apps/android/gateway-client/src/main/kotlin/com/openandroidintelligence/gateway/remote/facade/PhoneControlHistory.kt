package com.openandroidintelligence.gateway.remote.facade

import com.openandroidintelligence.control.remote.*
import com.openandroidintelligence.gateway.schema.Json
import com.openandroidintelligence.gateway.schema.JsonFields
import com.openandroidintelligence.gateway.schema.JsonValue
import kotlinx.coroutines.*
import com.openandroidintelligence.gateway.remote.facade.PhoneControlBus.ContentDelivery
import com.openandroidintelligence.gateway.remote.facade.PhoneControlBus.Task

/** Session V3 单条历史记录的 UTF-16 JSON 预算；回执正文不能占据整页预算。 */
internal const val HISTORY_RECORD_BUDGET = 16_000
/** 补齐断线请求的最小终态记录；已有正文和终态绝不因连接关闭被重写或重复发布。 */
internal fun PhoneControlBus.closeRequestForConnection(access: ControlAccessBinding, task: Task, requestId: String): Boolean {
    var alreadySucceeded = false
    val row = ledger.transaction { rows ->
        val key = "${access.principal.storageKey}:$requestId"
        val old = rows[key] ?: return@transaction null
        if (old.taskSessionId != task.scope.taskSessionId) fail("CONTROL_REQUEST_NOT_FOUND")
        // 断线前已结算的成功无需再取消。由断线结算为成功时，仍须停止等待观察的工作。
        alreadySucceeded = old.state == ControlRequestState.COMPLETED && old.execution == ControlExecutionStatus.SUCCEEDED
        task.withScreenEffectConfirmation(old).settleInterrupted("REMOTE_CONNECTION_CLOSED").also { rows[key] = it }
    } ?: return false
    if (task.records.any { requestEventId(it) == requestId && requestEventType(it) == "assistant/message" }) return alreadySucceeded
    // 成功已落账但正文交付前连接失权时，同一拥有者仍能读到成功回执，正文沿原交付边界丢弃。
    task.results.remove(requestId)
    task.contentChecks.remove(requestId)
    task.artifacts.entries.filter { it.value.first == requestId }.forEach { (artifactId, artifact) ->
        artifact.second.bytes.fill(0); task.artifacts.remove(artifactId)
    }
    publishClosedTurn(task, row)
    return alreadySucceeded
}

private fun PhoneControlBus.publishClosedTurn(task: Task, row: ControlRequestMetadata) {
    val id = row.requestId
    val related = task.records.filter { requestEventId(it) == id }
    val start = related.lastOrNull { requestEventType(it) == "turn/start" }
    val turn = start?.let(::requestEventTurn) ?: run {
        val next = ++task.turn
        event(task, "turn/start", mapOf("turn" to next, "request_id" to id))
        next
    }
    if (related.none { requestEventType(it) == "assistant/message" }) {
        val receipt = Json.canonical(Json.of(minimal(row, false)))
        publish(task, assistantMessage(task, id, turn, receipt))
    }
    if (related.none { requestEventType(it) == "turn/end" }) {
        event(task, "turn/end", mapOf("turn" to turn, "request_id" to id))
    }
    if (task.activeRequestId == id) task.activeRequestId = null
}

private fun PhoneControlBus.requestEvent(record: JsonValue): JsonValue.JObject? =
    JsonFields.obj(JsonFields.field(record as? JsonValue.JObject, "event"))
private fun PhoneControlBus.requestEventType(record: JsonValue): String? = JsonFields.string(requestEvent(record), "type")
private fun PhoneControlBus.requestEventId(record: JsonValue): String? =
    JsonFields.string(JsonFields.obj(JsonFields.field(requestEvent(record), "data")), "request_id")
private fun PhoneControlBus.requestEventTurn(record: JsonValue): Int? =
    JsonFields.int(JsonFields.obj(JsonFields.field(requestEvent(record), "data")), "turn")

internal fun PhoneControlBus.resultAvailable(access: ControlAccessBinding, task: Task?, id: String): Boolean =
    deliveryResult(access, task, id) != null

internal fun PhoneControlBus.deliveryResult(access: ControlAccessBinding, task: Task?, id: String): JsonValue? {
    if (stopped || task == null || !task.scope.permits(access, processEpoch)) return null
    if (contentCurrent(access, task, id)) return task.results[id]
    val delivery = task.contentChecks[id] ?: return null
    val fallback = delivery.unavailable ?: return null
    val verify = delivery.verifyUnavailable ?: return fallback
    val allowed = runCatching { verify(access) }.isSuccess
    requireCurrentAccess(access)
    return fallback.takeIf { allowed }
}

internal fun PhoneControlBus.contentDelivery(operation: ControlOperation, result: PhoneControlResult): ContentDelivery? {
    val verify = result.requireContentAccess ?: return null
    if (operation is ControlOperation.Screen) return ContentDelivery(verify, screenContentUnavailable(result))
    val verifyUnavailable = result.requireContentUnavailableAccess
    val fallback = result.contentUnavailableResult
    if (verifyUnavailable == null || fallback == null) return ContentDelivery(verify, null)
    return ContentDelivery(verify, Json.of(mapOf("result" to controlJson(fallback), "artifacts" to emptyList<Any>())), verifyUnavailable)
}

private fun PhoneControlBus.screenContentUnavailable(result: PhoneControlResult): JsonValue? {
    val performed = result.result.values["performed"] as? ControlValue.Boolean ?: return null
    val ui = mutableMapOf<String, Any?>(
        "snapshotId" to null, "nodes" to emptyList<Any>(), "packageName" to null, "foregroundPackage" to null,
        "observationError" to "LOCAL_AUTHORIZATION_CHANGED",
    )
    (result.ui?.values?.get("settled") as? ControlValue.Boolean)?.let { ui["settled"] = it.value }
    (result.ui?.values?.get("reason") as? ControlValue.Text)?.value?.takeIf { it == "quiet" || it == "timeout" }
        ?.let { ui["reason"] = it }
    return Json.of(mapOf("result" to mapOf("performed" to performed.value), "ui" to ui, "artifacts" to emptyList<Any>()))
}

/** 正文失权后保留独立的降级检查，清除正文与产物的交付入口。 */
internal fun PhoneControlBus.contentCurrent(access: ControlAccessBinding,task: Task,id: String): Boolean {
    val delivery = task.contentChecks[id] ?: return true
    val verify = delivery.verify ?: return false
    if (runCatching { verify(access) }.isSuccess) return true
    // 旧连接在回读期间失效时，断开这次交付，同一拥有者重连后仍可重新复核本机许可。
    requireCurrentAccess(access)
    delivery.verify = null
    task.results.remove(id)
    task.artifacts.entries.filter { it.value.first == id }.forEach { (artifactId,artifact) ->
        artifact.second.bytes.fill(0);task.artifacts.remove(artifactId)
    }
    return false
}

internal fun PhoneControlBus.sanitizeRecord(access: ControlAccessBinding,task: Task,record: JsonValue): JsonValue {
    val root=record as? JsonValue.JObject ?: return record
    val event=JsonFields.obj(JsonFields.field(root,"event")) ?: return record
    if (JsonFields.string(event, "type") != "assistant/message") return record
    val data=JsonFields.obj(JsonFields.field(event,"data")) ?: return record
    val id=JsonFields.string(data,"request_id") ?: return record
    if (contentCurrent(access,task,id)) return record
    val text = Json.canonical(receipt(access, task.scope.taskSessionId, id))
    return assistantMessage(task, id, JsonFields.int(data, "turn") ?: 0, text,
        seq = JsonFields.int(event, "seq") ?: 0, time = JsonFields.long(event, "time") ?: currentTimeMillis())
}

internal fun PhoneControlBus.assistantMessage(task: Task, id: String, turn: Int, text: String,
                             seq: Int = task.records.size, time: Long = currentTimeMillis()): JsonValue.JObject {
    val stream = listOf(
        mapOf("type" to "block-start", "index" to 0, "blockType" to "text"),
        mapOf("type" to "text-delta", "index" to 0, "text" to text),
        mapOf("type" to "block-end", "index" to 0, "block" to mapOf("type" to "text", "text" to text)),
        mapOf("type" to "finish", "reason" to mapOf("kind" to "stop")),
    ).map { mapOf("type" to "chunk", "time" to time, "chunk" to it) }
    return Json.of(mapOf("type" to "event", "event" to mapOf(
        "seq" to seq, "time" to time, "type" to "assistant/message", "data" to mapOf(
            "turn" to turn, "step" to 1, "message" to message(id, text), "stream" to stream, "request_id" to id,
        ),
    ))) as JsonValue.JObject
}

internal fun PhoneControlBus.message(id: String, text: String): Map<String, Any?> = mapOf(
    "id" to id, "role" to "assistant", "content" to listOf(mapOf("type" to "text", "text" to text)),
    "source" to mapOf("kind" to "tool", "callId" to id),
)

internal fun PhoneControlBus.artifactSummary(access: ControlAccessBinding, task: Task, id: String, artifact: ControlArtifact): String =
    Json.canonical(Json.of(minimal(find(access, task.scope.taskSessionId, id), true) + mapOf("resultArtifact" to mapOf(
        "artifactId" to artifact.id, "path" to "artifacts/${artifact.id}", "mimeType" to artifact.mimeType,
        "bytes" to artifact.bytes.size, "version" to artifact.version,
    ))))

internal fun PhoneControlBus.resultArtifact(task: Task, id: String, text: String): ControlArtifact {
    val bytes = text.toByteArray(Charsets.UTF_8)
    val artifactId = "$RESULT_ARTIFACT_PREFIX$id"
    val version = "sha256:" + java.security.MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
    val artifact = ControlArtifact(artifactId, "application/json", version, bytes)
    task.artifacts[artifactId] = id to artifact
    return artifact
}
