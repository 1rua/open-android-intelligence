package com.openandroidintelligence.mobile.plugins

import com.openandroidintelligence.gateway.schema.Json
import com.openandroidintelligence.gateway.schema.JsonValue
import com.openandroidintelligence.plugin.pkg.PluginIdentity

data class VerifiedCapability(val identity: PluginIdentity, val id: String, val version: String, val schema: JsonValue,
    val risk: String, val primitives: Set<String>) {
    val key get() = "$id@$version"
    fun binding(): Map<String,Any?> = mapOf("pluginId" to identity.pluginId,"authorKeyId" to "sha256:${identity.authorKeyFingerprint}",
        "capabilityId" to id,"capabilityVersion" to version,"schemaSha256" to Json.sha256(schema),"schema" to schema,"risk" to risk)
}

data class CapabilitySnapshot(val bindings: List<Map<String,Any?>>, val inventory: List<Map<String,Any?>>,
    val inventoryComplete: Boolean = true)
