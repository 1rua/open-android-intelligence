package com.openandroidintelligence.mobile.plugins

import com.openandroidintelligence.gateway.schema.Json
import com.openandroidintelligence.gateway.schema.JsonFields
import com.openandroidintelligence.gateway.schema.JsonValue
import com.openandroidintelligence.kernel.CapabilityDenied
import com.openandroidintelligence.kernel.KernelPrimitiveProvider
import com.openandroidintelligence.kernel.KernelPrimitiveRegistry
import com.openandroidintelligence.kernel.PairingGrantStateHolder
import com.openandroidintelligence.kernel.RemoteCapabilityBinding
import com.openandroidintelligence.notification.control.NotificationControlRegistry
import com.openandroidintelligence.notification.control.NotificationEmptyReadScope
import java.util.concurrent.atomic.AtomicBoolean

private const val NOTIFICATION_READ = "kernel.notifications.read"
private val recordReadPrimitives = setOf(NOTIFICATION_READ, "kernel.call-log.read", "kernel.sms.read")
private val emptyRecords = Json.of(mapOf("records" to emptyList<Any>()))

internal fun VerifiedCapability.recordReadPrimitives(): Set<String> = primitives.intersect(recordReadPrimitives)

/** 用能力形状分配复核时机，官方身份仍由宿主在交付时确认。 */
internal fun VerifiedCapability.requiresNotificationResultCheck(): Boolean =
    BuiltInDeviceCapability.NOTIFICATION.reads.single().matches(this) && primitives == setOf(NOTIFICATION_READ)

/** 在插件派发前保存读取范围，交付时用已核实归属的当前连接复核。 */
internal class RemoteReadContentDelivery(
    private val host: ProductionPluginHost,
    private val grants: PairingGrantStateHolder,
    private val entry: VerifiedCapability,
    initialBinding: RemoteCapabilityBinding,
    private val isBackground: () -> Boolean,
) {
    private val pluginId = entry.identity.pluginId
    private val primitives = entry.recordReadPrimitives()
    private val revision = grants.currentKernelGrant(initialBinding.id)?.revision ?: throw CapabilityDenied("LOCAL_AUTHORIZATION_CHANGED")
    private val selection = host.selector.select(entry.key, initialBinding.id)
    private val sourceScope = notificationScope()
    private val sourceProvider = sourceScope?.let { KernelPrimitiveRegistry.provider(NOTIFICATION_READ) }
    private val revoked = AtomicBoolean(false)

    fun notificationResult(parameters: JsonValue, output: ByteArray): (RemoteCapabilityBinding) -> Unit {
        // 空结果的唯一交付形状与原请求的包范围都需要校验。
        val packages = JsonFields.strings(JsonFields.obj(parameters), "packageIds")
            .takeIf { Json.parse(output.decodeToString()) == emptyRecords }
        return contentCheck(packages)
    }

    fun contentCheck(emptyResultPackages: List<String>? = null): (RemoteCapabilityBinding) -> Unit = { binding ->
        if (revoked.get()) throw CapabilityDenied("LOCAL_AUTHORIZATION_CHANGED")
        if (!binding.isCurrent()) throw CapabilityDenied("REMOTE_AUTHORIZATION_CHANGED")
        val grant = grants.currentKernelGrant(binding.id) ?: throw CapabilityDenied("REMOTE_AUTHORIZATION_CHANGED")
        var authorized = false
        try {
            requireCurrentSelection(binding)
            if (grant.revision != revision) throw CapabilityDenied("LOCAL_AUTHORIZATION_CHANGED")
            if (isBackground() && !host.allowsRemoteBackground(entry, grant)) throw CapabilityDenied("BACKGROUND_PERMISSION_REQUIRED")
            requireCurrentReadScope(emptyResultPackages)
            authorized = true
        } finally {
            // 本机复核失败后，历史结果不能因权限恢复重新出现。
            if (!authorized) revoked.set(true)
        }
        if (!binding.isCurrent()) throw CapabilityDenied("REMOTE_AUTHORIZATION_CHANGED")
    }

    private fun requireCurrentReadScope(emptyResultPackages: List<String>?) {
        requireRecordProviders(primitives) { provider -> allowsEmptyNotificationResult(provider, emptyResultPackages) }
        if (notificationScope() != sourceScope) throw CapabilityDenied("POLICY_REVISION_STALE")
        if (grants.state.value?.revision != revision) throw CapabilityDenied("LOCAL_AUTHORIZATION_CHANGED")
    }

    private fun requireCurrentSelection(binding: RemoteCapabilityBinding) {
        if (host.remoteEmergencyStopped() || !host.isEnabled(pluginId) || entry !in host.entries(pluginId) ||
            !host.capabilityPolicy(pluginId, entry.key).enabled || selection.identity != entry.identity ||
            host.selector.select(entry.key, binding.id) != selection) {
            throw CapabilityDenied("LOCAL_AUTHORIZATION_CHANGED")
        }
    }

    private fun notificationScope() = if (NOTIFICATION_READ in primitives) NotificationControlRegistry.policyPort().snapshot() else null

    private fun allowsEmptyNotificationResult(provider: KernelPrimitiveProvider, packages: List<String>?): Boolean =
        packages != null && sourceScope?.installed == true && sourceScope.granted && provider === sourceProvider &&
            host.deviceOperation(entry)?.first == BuiltInDeviceCapability.NOTIFICATION &&
            provider is NotificationEmptyReadScope && provider.hasAuthorizedEmptyScope(packages)
}

internal fun requireRecordProviders(
    primitives: Set<String>,
    allowsEmptyNotificationResult: (KernelPrimitiveProvider) -> Boolean = { false },
) {
    for (primitive in primitives) {
        val provider = KernelPrimitiveRegistry.provider(primitive) ?: throw CapabilityDenied("PROVIDER_UNAVAILABLE")
        val unavailable = provider.availability() ?: continue
        if (primitive == NOTIFICATION_READ && unavailable == "NOTIFICATION_LISTENER_UNAVAILABLE" && allowsEmptyNotificationResult(provider)) continue
        throw CapabilityDenied(unavailable)
    }
}
