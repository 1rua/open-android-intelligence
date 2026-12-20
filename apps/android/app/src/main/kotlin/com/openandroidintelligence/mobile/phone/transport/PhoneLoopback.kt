package com.openandroidintelligence.mobile.phone.transport

import android.util.Log
import com.openandroidintelligence.gateway.remote.protocol.RemoteWireJson
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcChannel
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcException
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcSendGuard
import com.openandroidintelligence.gateway.schema.Json
import com.openandroidintelligence.gateway.schema.JsonFields
import com.openandroidintelligence.gateway.schema.JsonValue
import java.io.ByteArrayOutputStream
import java.util.Base64
import java.util.UUID
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

internal const val PHONE_LOG = "OAI-Remote-Phone"
internal fun fields(vararg values: Pair<String, Any?>) = Json.of(linkedMapOf(*values)) as JsonValue.JObject
internal fun JsonValue.JObject.text(name: String) = requireNotNull(JsonFields.string(this, name))
internal fun JsonValue.JObject.uuid(name: String) = text(name).also { require(UUID.fromString(it).toString() == it) }

/** 仅走现有加密 Client 通道。路径和端口由手机固定，任务内容不能提供转发目标。 */
internal class PhoneLoopback(
    private val channel: RemoteRpcChannel,
    private val requireCurrent: () -> Unit,
) {
    suspend fun claim(body: JsonValue.JObject, authorize: () -> Unit = requireCurrent) = post("/oai/claim", body, authorize)

    suspend fun result(body: JsonValue.JObject, authorize: () -> Unit) {
        check(post("/oai/result", body, authorize) != null) { "PHONE_RESULT_UNACKNOWLEDGED" }
    }

    private suspend fun post(path: String, body: JsonValue.JObject, authorize: () -> Unit): JsonValue.JObject? {
        val id = UUID.randomUUID().toString()
        val encoded = Base64.getEncoder().encodeToString(Json.canonical(body).encodeToByteArray())
        val params = fields("op" to "http.open", "id" to id, "port" to 41783, "path" to path, "method" to "POST",
            "headers" to listOf(listOf("Content-Type", "application/json")), "body" to encoded)
        val head = call(params, authorize)
        var finished = false
        try {
            val status = JsonFields.int(head, "status")
            check(status == 200 || status == 204) { "PHONE_ENDPOINT_REJECTED" }
            val bytes = withTimeoutOrNull(CALL_TIMEOUT_MS) { readResponse(id) }
                ?: error("PHONE_CONTROL_TIMEOUT")
            finished = true
            if (status == 204) return null
            return requireNotNull(JsonFields.obj(RemoteWireJson.decode(bytes)))
        } finally {
            // 原版 Host 读到 done 后自动回收。提前退出只释放本次 HTTP 句柄，不能关闭聊天。
            if (!finished) release(id)
        }
    }

    private suspend fun readResponse(id: String): ByteArray {
        val bytes = ByteArrayOutputStream()
        val params = fields("op" to "http.read", "id" to id)
        repeat(MAX_RESPONSE_READS) {
            val response = call(params, requireCurrent)
            val done = requireNotNull(JsonFields.bool(response, "done"))
            val remaining = MAX_RESPONSE_BYTES - bytes.size()
            val encoded = response.text("data")
            check(encoded.length <= (remaining + 2) / 3 * 4) { "PHONE_CONTROL_TOO_LARGE" }
            val data = Base64.getDecoder().decode(encoded)
            check(data.size <= remaining) { "PHONE_CONTROL_TOO_LARGE" }
            // 原版 Host 可以用空尾片标记完成，非尾片必须推进读取位置。
            check(done || data.isNotEmpty()) { "PHONE_CONTROL_NO_PROGRESS" }
            bytes.write(data)
            if (done) return bytes.toByteArray()
        }
        error("PHONE_CONTROL_TOO_MANY_CHUNKS")
    }

    private suspend fun call(params: JsonValue.JObject, authorize: () -> Unit): JsonValue.JObject {
        val caller = currentCoroutineContext()
        fun validate() {
            caller.ensureActive()
            requireCurrent()
            authorize()
        }
        validate()
        val result = withContext(RemoteRpcSendGuard(this) { validate(); true }) {
            channel.invoke("loopback.call", params, timeoutMs = CALL_TIMEOUT_MS)
        }
        requireCurrent()
        return requireNotNull(JsonFields.obj(result))
    }

    private suspend fun release(id: String) = withContext(NonCancellable) {
        try {
            withTimeoutOrNull(2_000) { channel.invoke("loopback.call", fields("op" to "close", "id" to id)) }
        } catch (failure: RemoteRpcException) {
            Log.d(PHONE_LOG, "LOOPBACK_HANDLE_CLOSED " + failure.javaClass.simpleName)
        }
    }

    private companion object {
        const val CALL_TIMEOUT_MS = 25_000L
        const val MAX_RESPONSE_BYTES = 1024 * 1024
        const val MAX_RESPONSE_READS = 1024
    }
}
