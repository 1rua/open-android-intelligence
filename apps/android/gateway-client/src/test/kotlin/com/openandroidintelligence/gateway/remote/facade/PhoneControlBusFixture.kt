package com.openandroidintelligence.gateway.remote.facade

import com.openandroidintelligence.control.remote.*
import com.openandroidintelligence.gateway.schema.Json
import com.openandroidintelligence.gateway.schema.JsonFields
import com.openandroidintelligence.gateway.schema.JsonValue
import org.junit.Assert.*

abstract class PhoneControlBusFixture {
    protected class Ledger : ControlMetadataLedger {
        val rows = linkedMapOf<String, ControlRequestMetadata>()
        @Synchronized override fun <T> transaction(change: (MutableMap<String, ControlRequestMetadata>) -> T): T {
            val next = rows.toMutableMap(); val value = change(next); rows.clear(); rows.putAll(next); return value
        }
    }
    protected fun access(device: String = "controller") = ControlAccessBinding(RemoteControlPrincipal(
        ControlOrigin.fromCanonical("https://remote.example"), "account", device, "phone", "sha256:" + "a".repeat(64), "sha256:" + "b".repeat(64)), 1, "connection", 1)
    protected fun request(id: String, text: String = "正文") = ControlRequestParser.parse(Json.canonical(Json.of(mapOf("request_id" to id,
        "op" to "plugin.invoke", "args" to mapOf("pluginId" to "sms", "capabilityId" to "query@1.0.0", "method" to "query", "params" to mapOf("text" to text))))))
    protected fun cancel(id: String, target: String) = ControlRequestParser.parse(Json.canonical(Json.of(mapOf("request_id" to id,
        "op" to "request.cancel", "args" to mapOf("targetRequestId" to target)))))
    protected fun screen(id: String) = ControlRequestParser.parse("""{
        "request_id":"$id", "op":"ui.global_action", "args":{"snapshotId":"snapshot", "globalAction":"home"}
    }""")
    protected open class Executor : PhoneControlExecutor {
        override fun requireCurrentAccess(access: ControlAccessBinding) = Unit
        val calls = mutableListOf<String>()
        override suspend fun execute(context: PhoneExecutionContext, operation: ControlOperation): PhoneControlResult {
            context.beforeDispatch(); calls += context.scope.requestId
            return PhoneControlResult(ControlValue.Object(mapOf("value" to ControlValue.Text("结果正文"))))
        }
        override fun cancel(scope: ControlRequestScope) {}
        override fun capabilities(access: ControlAccessBinding) = ControlValue.Object(emptyMap())
    }

    protected fun records(page: JsonValue) =
        JsonFields.objects(page as? JsonValue.JObject, "records")
    protected fun event(record: JsonValue.JObject) = JsonFields.obj(JsonFields.field(record, "event"))
    protected fun eventData(record: JsonValue.JObject) = JsonFields.obj(JsonFields.field(event(record), "data"))
    protected fun eventType(record: JsonValue.JObject) = JsonFields.string(event(record), "type")
    protected fun eventRequestId(record: JsonValue.JObject) = JsonFields.string(eventData(record), "request_id")
    protected fun streamTypes(record: JsonValue.JObject) = JsonFields.objects(eventData(record), "stream").mapNotNull {
        JsonFields.string(JsonFields.obj(JsonFields.field(it, "chunk")), "type")
    }

    protected fun assertCompletedWithoutObservation(receipt: JsonValue.JObject?) {
        assertEquals("completed", JsonFields.string(receipt, "state"))
        assertEquals("succeeded", JsonFields.string(JsonFields.obj(JsonFields.field(receipt, "execution")), "status"))
        assertEquals(false, JsonFields.bool(receipt, "resultAvailable"))
        assertEquals(JsonValue.JNull, JsonFields.field(receipt, "error"))
        for (field in listOf("result", "ui", "artifacts")) assertNull(JsonFields.field(receipt, field))
    }
}
