package com.openandroidintelligence.mobile.plugins

import com.openandroidintelligence.capability.SMS_SEND_PRIMITIVE_ID
import com.openandroidintelligence.gateway.schema.Json
import com.openandroidintelligence.gateway.schema.JsonValue
import com.openandroidintelligence.kernel.CapabilityDenied
import com.openandroidintelligence.kernel.KernelPrimitiveRegistry
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/** 按本次请求及原始参数保存短信订阅快照和一次性派发权。 */
internal class SmsSendConfirmationStore {
    private class Confirmation(val subscriptionBinding: String, val policyRevision: Long) {
        val effectConsumed = AtomicBoolean(false)
    }

    private val confirmations = ConcurrentHashMap<String, Confirmation>()

    fun capture(requestId: String, entry: VerifiedCapability, parameters: JsonValue, policyRevision: Long) {
        if (entry.id != "$SMS_PLUGIN_ID.send") return
        val key = key(requestId, entry, parameters)
        confirmations[key]?.requireRevision(policyRevision)
        val binding = currentBinding(parameters) ?: throw CapabilityDenied("SMS_SUBSCRIPTION_UNAVAILABLE")
        if (confirmations.size >= 512) throw CapabilityDenied("SMS_CONFIRMATION_CAPACITY_EXCEEDED")
        val old = confirmations.putIfAbsent(key, Confirmation(binding, policyRevision))
        old?.requireRevision(policyRevision)
        if (old != null && old.subscriptionBinding != binding) throw CapabilityDenied("SMS_SUBSCRIPTION_CHANGED")
    }

    fun requireCurrent(requestId: String, entry: VerifiedCapability, parameters: JsonValue, policyRevision: Long): String? {
        if (entry.id != "$SMS_PLUGIN_ID.send") return null
        val saved = requireConfirmation(requestId, entry, parameters)
        saved.requireRevision(policyRevision)
        val expected = saved.subscriptionBinding
        if (expected != currentBinding(parameters)) throw CapabilityDenied("SMS_SUBSCRIPTION_CHANGED")
        return expected
    }

    private fun Confirmation.requireRevision(current: Long) {
        if (policyRevision != current) throw CapabilityDenied("LOCAL_AUTHORIZATION_CHANGED")
    }

    /** 窗口只读可信快照的订阅号，卡槽和卡片校验字段留在执行层。 */
    fun boundSubscriptionId(requestId: String, entry: VerifiedCapability, parameters: JsonValue): Int =
        requireConfirmation(requestId, entry, parameters).subscriptionBinding.substringBefore(':').toIntOrNull()
            ?: throw CapabilityDenied("SMS_SUBSCRIPTION_UNAVAILABLE")

    /** 系统结果未知也不返还本次派发权。 */
    fun consume(requestId: String, entry: VerifiedCapability, parameters: JsonValue, persistFence: (() -> Unit)?) {
        val confirmation = requireConfirmation(requestId, entry, parameters)
        val fence = persistFence ?: throw CapabilityDenied("SMS_EXECUTION_FENCE_REQUIRED")
        if (!confirmation.effectConsumed.compareAndSet(false, true)) throw CapabilityDenied("SMS_EFFECT_ALREADY_CONSUMED")
        fence()
    }

    fun finish(requestId: String) {
        val prefix = digestName(requestId) + ":"
        confirmations.keys.removeAll { it.startsWith(prefix) }
    }

    private fun currentBinding(parameters: JsonValue): String? = KernelPrimitiveRegistry.provider(SMS_SEND_PRIMITIVE_ID)
        ?.confirmationBinding(Json.canonical(parameters).encodeToByteArray())

    private fun requireConfirmation(requestId: String, entry: VerifiedCapability, parameters: JsonValue): Confirmation =
        confirmations[key(requestId, entry, parameters)] ?: throw CapabilityDenied("SMS_CONFIRMATION_REQUIRED")

    private fun key(requestId: String, entry: VerifiedCapability, parameters: JsonValue): String =
        digestName(requestId) + ":" + digestName(entry.key + "\u0000" + Json.sha256(parameters))
}
