package com.openandroidintelligence.mobile.phone

import org.json.JSONObject

/** 旧版把每项操作的禁用决定与分组开关分开保存。这里只把这两层决定合并到现有的四组权限。 */
internal class PreviousPhonePermissions(
    stored: Map<String, *>,
    prefix: String,
    revision: Long,
) {
    private val disabled = (stored["$prefix.disabled"] as? Set<*>)?.mapTo(hashSetOf()) { it as String }
    private val complete = stored["$prefix.revision"] is Long && disabled != null &&
        stored["$prefix.local_primitives"] is Set<*>

    init {
        // 普通操作不要求加入 local_primitives，但旧版不接受缺失字段或越界的决策版本。
        val decisions = stored["$prefix.decision_revisions"]
        if (decisions != null) {
            require(decisions is String)
            val values = JSONObject(decisions)
            require(values.keys().asSequence().all { values.getLong(it) in 1..revision })
        }
    }

    fun restrict(group: BuiltInDeviceCapability, policy: CapabilityPolicy): CapabilityPolicy {
        if (!complete) return group.normalize(CapabilityPolicy())
        val denied = operations.filter { it.group == group && blocked(it) }
        if (denied.isEmpty()) return policy
        // 新设置不能分别关闭读取和截图。任何必需读取被禁用时关闭整组，仅写入被禁用时保留只读。
        return CapabilityPolicy(policy.enabled && denied.all { it.write }, CapabilityAuthorizationMode.READ_ONLY)
    }

    private fun blocked(operation: Operation): Boolean {
        val keys = requireNotNull(disabled)
        val plugin = "org.openandroidintelligence.${operation.name}"
        if ("kernel.${operation.primitive}" in keys || "$plugin.${operation.action}@1.0.0" in keys) return true
        return keys.any { deniesAuthor(it, plugin) }
    }

    /** 旧版打包时才写入作者指纹，设置没有记录最后加载的作者。对同一内建包保留各作者的历史关闭决定。 */
    private fun deniesAuthor(key: String, plugin: String): Boolean {
        if (!key.startsWith("plugin:$plugin:") || key.endsWith(":kernel.background.run")) return false
        val parts = key.split(':', limit = 4)
        return parts.size == 4 && parts[2].isNotBlank() && parts[3].isNotBlank()
    }

    private data class Operation(
        val group: BuiltInDeviceCapability,
        val name: String,
        val action: String,
        val primitive: String,
        val write: Boolean = false,
    )

    private companion object {
        val operations = listOf(
            Operation(BuiltInDeviceCapability.SCREEN, "screen-reader", "read", "screen.read"),
            Operation(BuiltInDeviceCapability.SCREEN, "screen-capture", "capture", "screen.capture"),
            Operation(BuiltInDeviceCapability.SCREEN, "screen-control", "control", "screen.control", write = true),
            Operation(BuiltInDeviceCapability.SMS, "sms", "query", "sms.read"),
            Operation(BuiltInDeviceCapability.SMS, "sms", "send", "sms.send", write = true),
            Operation(BuiltInDeviceCapability.NOTIFICATION, "notifications", "query", "notifications.read"),
            Operation(BuiltInDeviceCapability.CALL, "call-log", "query", "call-log.read"),
        )
    }
}
