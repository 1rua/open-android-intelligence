package com.openandroidintelligence.gateway.remote.runtime

import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcChannel
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcException
import com.openandroidintelligence.gateway.schema.JsonValue

/** 工作台、待命与历史预取对 Host 自报能力使用同一解析入口。 */
internal suspend fun RemoteRpcChannel.withRemoteCapabilities(): RemoteRpcChannel {
    val describe = invoke("harness.transport.describe", obj()).objectValue()
    val values = describe.arrayValue("capabilities")
    if (values.size > 128) throw RemoteRpcException("INVALID_MESSAGE")
    val advertised = values.map {
        (it as? JsonValue.JString)?.value?.takeIf(String::isNotBlank) ?: throw RemoteRpcException("INVALID_MESSAGE")
    }.toSet()
    if (advertised.size != values.size || "harness.remote.v1" in advertised && "harness.remote.v3" in advertised) {
        throw RemoteRpcException("INVALID_MESSAGE")
    }
    val types = workspaceTypes(describe)
    return object : RemoteRpcChannel by this {
        override val capabilities = advertised
        override val workspaceTypes = types
    }
}

private fun workspaceTypes(describe: JsonValue.JObject): List<JsonValue.JObject> {
    val value = describe.fields.firstOrNull { it.first == "workspaceTypes" }?.second ?: return emptyList()
    val rows = (value as? JsonValue.JArray)?.items ?: throw RemoteRpcException("INVALID_MESSAGE")
    if (rows.size > 32) throw RemoteRpcException("INVALID_MESSAGE")
    return rows.map { it.objectValue().also { row ->
        row.requiredText("id")
        row.requiredText("name")
        row.requiredText("capability")
        row.booleanValue("available")
    } }
}
