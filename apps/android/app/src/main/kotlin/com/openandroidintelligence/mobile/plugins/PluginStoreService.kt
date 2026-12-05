package com.openandroidintelligence.mobile.plugins

import com.openandroidintelligence.gateway.schema.JsonFields
import com.openandroidintelligence.gateway.schema.JsonValue
import com.openandroidintelligence.kernel.CapabilityDenied
import com.openandroidintelligence.kernel.KernelCallContext
import com.openandroidintelligence.kernel.PluginPrivateStore
import java.util.Base64

internal fun executePluginStoreService(
    primitive: String, args: JsonValue.JObject, call: KernelCallContext, store: PluginPrivateStore,
): Map<String, Any?> {
    val handle = store.open(call.identity, call.accountId, call.pairingId)
    fun key() = JsonFields.string(args, "key") ?: error("SCHEMA_INVALID")
    return when (primitive) {
        "kernel.store.read" -> mapOf("value" to store.read(handle, call.accountId, key())?.let(Base64.getEncoder()::encodeToString))
        "kernel.store.write" -> {
            val bytes = Base64.getDecoder().decode(JsonFields.string(args, "value") ?: error("SCHEMA_INVALID"))
            store.write(handle, call.accountId, key(), bytes)
            mapOf("stored" to true)
        }
        "kernel.store.delete" -> {
            store.delete(handle, call.accountId, key())
            mapOf("deleted" to true)
        }
        "kernel.store.keys" -> mapOf("keys" to store.keys(handle, call.accountId).sorted())
        else -> throw CapabilityDenied(primitive)
    }
}
