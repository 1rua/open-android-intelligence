package com.openandroidintelligence.device.primitives

import com.openandroidintelligence.capability.MAX_SMS_SUBSCRIPTION_ID
import com.openandroidintelligence.capability.SMS_SEND_PRIMITIVE_ID
import com.openandroidintelligence.capability.SmsSendRequest
import com.openandroidintelligence.capability.SmsSendResult
import com.openandroidintelligence.capability.SmsSendSubscriptionBinding
import com.openandroidintelligence.gateway.schema.Json
import com.openandroidintelligence.gateway.schema.JsonError
import com.openandroidintelligence.gateway.schema.JsonFields
import com.openandroidintelligence.gateway.schema.JsonValue
import com.openandroidintelligence.kernel.CapabilityDenied
import com.openandroidintelligence.kernel.KernelPrimitiveProvider
import com.openandroidintelligence.kernel.LocalGrantContext
import com.openandroidintelligence.sms.AndroidSmsSendProvider
import kotlinx.coroutines.currentCoroutineContext

/** 将短信请求绑定到本机授权时选定的订阅，直至进入系统发送。 */
internal class SmsSendPrimitive(
    private val sender: AndroidSmsSendProvider,
    private val sendPermissionGranted: () -> Boolean,
    private val phoneStatePermissionGranted: () -> Boolean,
    private val defaultSubscriptionId: () -> Int?,
    private val subscriptionBinding: (Int) -> String?,
) : KernelPrimitiveProvider {
    override val primitiveId = SMS_SEND_PRIMITIVE_ID

    override fun availability(): String? = when {
        !sendPermissionGranted() -> "SEND_SMS_REQUIRED"
        !phoneStatePermissionGranted() -> "READ_PHONE_STATE_REQUIRED"
        else -> null
    }

    override fun confirmationBinding(input: ByteArray): String {
        checkPermissions()
        val requestedId = requestedSubscriptionId(readRequest(input))
        return resolveSubscription(requestedId)?.binding ?: throw CapabilityDenied("SMS_SUBSCRIPTION_UNAVAILABLE")
    }

    override suspend fun invoke(context: LocalGrantContext, input: ByteArray): ByteArray {
        checkPermissions()
        val request = readRequest(input)
        val requestedId = requestedSubscriptionId(request)
        val expected = currentCoroutineContext()[SmsSendSubscriptionBinding]?.binding
            ?: throw CapabilityDenied("SMS_CONFIRMATION_REQUIRED")
        val selected = requireCurrentSubscription(requestedId, expected)
        val sms = sendRequest(request, selected.id)
        val fence = context.beforeSystemEffect ?: throw CapabilityDenied("SYSTEM_EFFECT_FENCE_UNAVAILABLE")
        val result = sender.send(sms) {
            requireCurrentSubscription(requestedId, expected)
            // 栅栏校验的是原请求字节，缺省卡仅在本地解析。
            fence(input)
            // 持久化栅栏期间系统权限和默认卡都可能变化。
            requireCurrentSubscription(requestedId, expected)
        }
        return encodeResult(result)
    }

    private fun checkPermissions() {
        availability()?.let { throw CapabilityDenied(it) }
    }

    private fun requireCurrentSubscription(requestedId: Int?, expected: String): Subscription {
        checkPermissions()
        return resolveSubscription(requestedId)?.takeIf { it.binding == expected }
            ?: throw CapabilityDenied("SMS_SUBSCRIPTION_CHANGED")
    }

    private fun resolveSubscription(requestedId: Int?): Subscription? {
        val id = requestedId ?: defaultSubscriptionId() ?: return null
        if (id !in 0..MAX_SMS_SUBSCRIPTION_ID) return null
        return subscriptionBinding(id)?.let { Subscription(id, "$id:$it") }
    }

    private fun readRequest(input: ByteArray): JsonValue.JObject = try {
        JsonFields.obj(Json.parse(input.decodeToString())) ?: throw CapabilityDenied("SCHEMA_INVALID")
    } catch (failure: JsonError) {
        throw invalidSmsRequest(failure)
    }

    private fun requestedSubscriptionId(request: JsonValue.JObject): Int? {
        if (JsonFields.field(request, "subscriptionId") == null) return null
        return JsonFields.int(request, "subscriptionId")?.takeIf { it in 0..MAX_SMS_SUBSCRIPTION_ID }
            ?: throw CapabilityDenied("SCHEMA_INVALID")
    }

    private fun sendRequest(request: JsonValue.JObject, selectedId: Int): SmsSendRequest = try {
        SmsSendRequest(selectedId, JsonFields.string(request, "recipient").orEmpty(), JsonFields.string(request, "text").orEmpty())
    } catch (failure: IllegalArgumentException) {
        throw invalidSmsRequest(failure)
    }

    // 保留失败位置和固定错误码，异常链不携带原始输入片段。
    private fun invalidSmsRequest(failure: IllegalArgumentException): CapabilityDenied =
        CapabilityDenied("SCHEMA_INVALID").apply { stackTrace = failure.stackTrace }

    private fun encodeResult(result: SmsSendResult): ByteArray = Json.canonical(Json.of(mapOf(
        "status" to result.status.name.lowercase(),
        "segmentCount" to result.segmentCount,
        "sentSegments" to result.sentSegments,
        "failedSegments" to result.failedSegments,
        "failureCode" to result.failureCode,
        "deliveryConfirmed" to false,
        "automaticRetryAllowed" to false,
    ))).encodeToByteArray()

    private data class Subscription(val id: Int, val binding: String)
}
