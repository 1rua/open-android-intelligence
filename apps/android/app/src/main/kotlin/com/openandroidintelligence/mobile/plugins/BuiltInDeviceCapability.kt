package com.openandroidintelligence.mobile.plugins

import com.openandroidintelligence.kernel.CapabilityAuthorizationMode
import com.openandroidintelligence.kernel.CapabilityAuthorizationMode.AUTOMATIC
import com.openandroidintelligence.kernel.CapabilityAuthorizationMode.MANUAL
import com.openandroidintelligence.kernel.CapabilityAuthorizationMode.READ_ONLY
import com.openandroidintelligence.kernel.CapabilityPolicy
import com.openandroidintelligence.kernel.PairingGrantState
import com.openandroidintelligence.kernel.PairingGrantStateHolder

internal enum class BuiltInDeviceCapability(
    val routeKey: String,
    val reads: List<BuiltInDeviceOperation>,
    val write: BuiltInDeviceOperation?,
) {
    SCREEN("screen", listOf(
        BuiltInDeviceOperation(SCREEN_READER_PLUGIN_ID, "read", "kernel.screen.read"),
        BuiltInDeviceOperation(SCREEN_CAPTURE_PLUGIN_ID, "capture", "kernel.screen.capture"),
    ), BuiltInDeviceOperation(SCREEN_CONTROL_PLUGIN_ID, "control", "kernel.screen.control")),
    SMS("sms", listOf(BuiltInDeviceOperation(SMS_PLUGIN_ID, "query", "kernel.sms.read")),
        BuiltInDeviceOperation(SMS_PLUGIN_ID, "send", "kernel.sms.send")),
    NOTIFICATION("notification", listOf(BuiltInDeviceOperation(NOTIFICATION_PLUGIN_ID, "query", "kernel.notifications.read")), null),
    CALL("call", listOf(BuiltInDeviceOperation(CALL_LOG_PLUGIN_ID, "query", "kernel.call-log.read")), null),
    ;

    val policyKey get() = "built-in-device:$routeKey"
    val operations get() = reads + listOfNotNull(write)
    val modes get() = if (write == null) listOf(READ_ONLY) else listOf(READ_ONLY, MANUAL, AUTOMATIC)

    fun normalize(policy: CapabilityPolicy): CapabilityPolicy = CapabilityPolicy(
        enabled = policy.enabled,
        mode = if (write == null) READ_ONLY else policy.mode,
    )

    fun requiredOperations(mode: CapabilityAuthorizationMode): List<BuiltInDeviceOperation> =
        if (mode == READ_ONLY) reads else operations

    fun project(operation: BuiltInDeviceOperation, policy: CapabilityPolicy): CapabilityPolicy =
        if (operation == write) policy.copy(enabled = policy.enabled && policy.mode != READ_ONLY)
        else policy.copy(mode = READ_ONLY)
}

internal data class BuiltInDeviceOperation(val pluginId: String, val suffix: String, val primitive: String) {
    val id get() = "$pluginId.$suffix"
    fun matches(entry: VerifiedCapability): Boolean =
        entry.identity.pluginId == pluginId && entry.id == id && primitive in entry.primitives
}

internal fun ProductionPluginHost.verifiedDeviceEntry(operation: BuiltInDeviceOperation): VerifiedCapability? =
    entries(operation.pluginId).singleOrNull { operation.matches(it) && deviceOperation(it) != null }

/** 调用方串行化本机提供者选择。写盘成功后，才更新安装级选择。 */
internal fun ProductionPluginHost.saveDeviceCapabilityPolicy(
    grants: PairingGrantStateHolder,
    group: BuiltInDeviceCapability,
    policy: CapabilityPolicy,
    expectedPolicy: CapabilityPolicy?,
    selectOnEnable: Boolean,
) {
    val snapshot = grants.state.value ?: error("LOCAL_POLICY_UNAVAILABLE")
    val current = group.normalize(snapshot.capabilityPolicy(group.policyKey))
    check(expectedPolicy == null || expectedPolicy == current) { "LOCAL_CAPABILITY_POLICY_CHANGED" }
    val next = group.normalize(policy)
    val chooseProvider = selectOnEnable && next.enabled && !current.enabled
    // 与派发一致，先取安装授权锁，再取宿主锁。宿主锁同时保护验签目录、选择和就绪快照。
    grants.withCurrentGrantSnapshot(snapshot) {
        synchronized(this) {
            val saved = grants.updateCapabilityPolicy(group.policyKey, next)
            if (chooseProvider) selectVerifiedDeviceProviders(group, next.mode, saved.pairingId)
        }
    } ?: error("LOCAL_CAPABILITY_POLICY_CHANGED")
}

private fun ProductionPluginHost.selectVerifiedDeviceProviders(
    group: BuiltInDeviceCapability,
    mode: CapabilityAuthorizationMode,
    pairingId: String,
) {
    for (operation in group.requiredOperations(mode)) {
        val entry = verifiedDeviceEntry(operation)?.takeIf { isEnabled(it.identity.pluginId) } ?: continue
        selector.setOverride(entry.key, pairingId, entry.identity)
    }
}

/** 原生目录和安装授权使用同一份快照，缺少已验证且启用的屏幕能力时拒绝。 */
internal fun ProductionPluginHost.nativePhonePolicy(primitive: String, snapshot: PairingGrantState): CapabilityPolicy {
    val operation = BuiltInDeviceCapability.SCREEN.operations.firstOrNull { it.primitive == primitive }
        ?: return CapabilityPolicy(enabled = false)
    if (!isEnabled(operation.pluginId)) return CapabilityPolicy(enabled = false)
    val entry = verifiedDeviceEntry(operation)
        ?: return CapabilityPolicy(enabled = false)
    return capabilityPolicy(entry, snapshot)
}
