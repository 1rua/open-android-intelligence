package com.openandroidintelligence.mobile.phone.transport

import com.openandroidintelligence.gateway.remote.protocol.RemoteWireJson
import com.openandroidintelligence.gateway.schema.Json
import com.openandroidintelligence.gateway.schema.JsonFields
import com.openandroidintelligence.gateway.schema.JsonValue
import com.openandroidintelligence.mobile.phone.PhoneResult
import java.security.MessageDigest
import java.util.Base64
import java.util.UUID
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

internal class PhoneRequest(
    val id: String,
    val operation: String,
    val args: JsonValue.JObject,
    val expires: Long,
) {
    /** 查询和取消即使被拒绝，也必须将已校验的目标编号回给原请求方。 */
    val targetRequestId = when (operation) {
        "request.status", "request.cancel" -> args.uuid("targetRequestId")
        else -> null
    }
}

internal class PhoneReply(
    val state: String,
    val result: PhoneResult? = null,
    val error: String? = null,
    val target: String? = null,
) {
    fun forTarget(id: String) = PhoneReply(state, result, error, id)

    /** 查询与缓存分别持有图片，过期清零时不会破坏已经开始交付的分片。 */
    fun forDelivery(): PhoneReply {
        val image = result?.image ?: return this
        val body = PhoneResult(result.data, image.copyOf(), result.outcomeUnknown, result.requireContentAccess, result.failed)
        return PhoneReply(state, body, error, target)
    }

    fun bytes(id: String): ByteArray {
        val body = linkedMapOf<String, Any>("requestId" to id, "state" to state)
        target?.let { body["targetRequestId"] = it }
        result?.data?.let { body["result"] = it }
        result?.image?.let { body["imageBase64"] = Base64.getEncoder().encodeToString(it) }
        error?.let { body["error"] = it }
        return Json.canonical(Json.of(body)).encodeToByteArray()
    }
}

/** 首次只允许在已认证电脑上绑定状态查询。已绑定端点的每个任务都必须通过双向挑战。 */
internal class PhoneProtocol(
    private val http: PhoneLoopback,
    private val deviceId: String,
    private val clock: () -> Long,
    private val savedKey: () -> ByteArray?,
    private val saveKey: suspend (ByteArray) -> Unit,
    private val deviceName: suspend () -> String,
    private val canDiscover: () -> Boolean = { true },
) {
    suspend fun receive(handle: suspend (PhoneRequest) -> PhoneReply): Boolean {
        val nonce = UUID.randomUUID().toString()
        val prior = savedKey()
        try {
            val missing = if (prior == null) arrayOf("bindingMissing" to true) else emptyArray()
            val hello = fields("deviceId" to deviceId, "nonce" to nonce, "discovery" to true, *missing)
            val response = http.claim(hello) ?: return false
            val challenge = response.uuid("challenge")
            if (JsonFields.bool(response, "discovery") == true) {
                require(response.fields.size == 2)
                respondToDiscovery(nonce, challenge, prior)
                return false
            }
            return receiveJob(response, nonce, challenge, prior, handle)
        } finally {
            prior?.fill(0)
        }
    }

    /** 设备发现只回答本次挑战，不绑定、不执行任务，也不缩短手机的探测间隔。 */
    private suspend fun respondToDiscovery(nonce: String, challenge: String, prior: ByteArray?) {
        if (!canDiscover()) return
        val name = deviceName()
        val proof = if (prior == null) emptyArray() else arrayOf("proof" to mac(prior, "discovery:$deviceId:$nonce:$challenge:$name"))
        val response = fields("discovery" to true, "deviceId" to deviceId, "deviceName" to name,
            "nonce" to nonce, "challenge" to challenge, *proof)
        check(http.claim(response) { check(canDiscover()) { "PHONE_BACKGROUND_DISABLED" } } == null)
    }

    private suspend fun receiveJob(
        response: JsonValue.JObject, nonce: String, challenge: String, prior: ByteArray?,
        handle: suspend (PhoneRequest) -> PhoneReply,
    ): Boolean {
        val key = bindingKey(response, prior)
        try {
            val proof = mac(key, "claim:$deviceId:$nonce:$challenge")
            val job = http.claim(fields("deviceId" to deviceId, "nonce" to nonce, "challenge" to challenge, "proof" to proof))
                ?: return false
            val request = verify(key, "job:$nonce:$challenge:", job)
            if (prior == null) {
                require(request.operation == "phone.status" && request.args.fields.isEmpty())
                saveKey(key)
            }
            val reply = handle(request)
            send(key, request.id, reply)
            return true
        } finally {
            if (prior == null) key.fill(0)
        }
    }

    private fun bindingKey(response: JsonValue.JObject, prior: ByteArray?): ByteArray {
        if (prior != null) {
            require(JsonFields.field(response, "bindingKey") == null)
            return prior
        }
        return Base64.getDecoder().decode(response.text("bindingKey")).also { require(it.size == 32) }
    }

    private fun verify(key: ByteArray, prefix: String, job: JsonValue.JObject): PhoneRequest {
        val payload = job.text("payload")
        val expected = mac(key, prefix + payload).encodeToByteArray()
        require(MessageDigest.isEqual(expected, job.text("proof").encodeToByteArray()))
        val body = requireNotNull(JsonFields.obj(RemoteWireJson.decode(Base64.getDecoder().decode(payload))))
        val expires = requireNotNull(JsonFields.long(body, "expiresAtMs"))
        require(clock() < expires)
        return PhoneRequest(body.uuid("requestId"), body.text("op"), requireNotNull(JsonFields.obj(JsonFields.field(body, "args"))), expires)
    }

    private suspend fun send(key: ByteArray, requestId: String, reply: PhoneReply) {
        val data = reply.bytes(requestId)
        val total = (data.size + CHUNK_BYTES - 1) / CHUNK_BYTES
        for (index in 0 until total) {
            val start = index * CHUNK_BYTES
            val bytes = data.copyOfRange(start, minOf(data.size, start + CHUNK_BYTES))
            val chunk = Base64.getEncoder().encodeToString(bytes)
            val proof = mac(key, "result:$requestId:$index:$total:$chunk")
            http.result(fields("requestId" to requestId, "index" to index, "total" to total, "chunk" to chunk, "proof" to proof)) {
                reply.result?.requireContentAccess?.invoke()
            }
        }
    }

    private fun mac(key: ByteArray, input: String): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        return mac.doFinal(input.encodeToByteArray()).joinToString("") { "%02x".format(it) }
    }

    private companion object {
        const val CHUNK_BYTES = 96 * 1024
    }
}
