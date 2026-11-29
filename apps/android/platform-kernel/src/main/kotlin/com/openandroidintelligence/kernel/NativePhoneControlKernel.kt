package com.openandroidintelligence.kernel

import com.openandroidintelligence.control.ScreenReadQuery
import com.openandroidintelligence.control.remote.*
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** 已编译进手机的原生目录；屏幕高频操作不经过插件 ABI 或 WASM。 */
class NativePhoneControlKernel(
    private val grants: PairingGrantStateHolder,
    private val authorization: CapabilityAuthorizationController,
    private val hostEnvelope: () -> Set<String>,
    private val phoneLimits: () -> Set<String>,
    private val policy: (String) -> CapabilityPolicy,
    private val emergencyStopped: () -> Boolean,
) {
    fun primitives(operation: ControlOperation): Set<String> = when (operation) {
        is ControlOperation.DumpTree -> setOf("kernel.screen.read")
        ControlOperation.CaptureSom -> setOf("kernel.screen.read", "kernel.screen.capture")
        is ControlOperation.Screen -> setOf("kernel.screen.control")
        else -> throw ControlRequestException("CONTROL_OPERATION_UNSUPPORTED")
    }
    private fun scope(primitive: String, digest: String) = CapabilityRequestScope("native.remote.$primitive",
        if (primitive == "kernel.screen.control") DeviceOperation.CONTROL else DeviceOperation.READ, digest)
    private fun effectivePolicy(primitive: String): CapabilityPolicy = policy(primitive).let { local ->
        if (primitive == "kernel.screen.control") local.copy(mode = CapabilityAuthorizationMode.MANUAL) else local
    }
    fun evaluate(context: PhoneExecutionContext, binding: RemoteCapabilityBinding, operation: ControlOperation): CapabilityAuthorization {
        checkBinding(binding, operation)
        var awaiting = false
        var approval: LocalCapabilityApproval? = null
        for (primitive in primitives(operation)) when (val decision = authorization.evaluate(binding.requestKey(context.scope.requestId),
            scope(primitive, context.parameterDigest), effectivePolicy(primitive), grants.state.value?.revision ?: -1)) {
            is CapabilityAuthorization.Denied -> return decision
            CapabilityAuthorization.AwaitingConfirmation -> awaiting = true
            is CapabilityAuthorization.Allowed -> approval = approval ?: decision.approval
        }
        return if (awaiting) CapabilityAuthorization.AwaitingConfirmation else CapabilityAuthorization.Allowed(approval)
    }
    fun approve(context: PhoneExecutionContext, binding: RemoteCapabilityBinding, operation: ControlOperation) {
        checkBinding(binding, operation)
        primitives(operation).forEach { primitive -> authorization.approve(binding.requestKey(context.scope.requestId),
            scope(primitive, context.parameterDigest), 0, grants.state.value?.revision ?: error("LOCAL_POLICY_UNAVAILABLE"), 5 * 60_000) }
    }
    suspend fun execute(context: PhoneExecutionContext, binding: RemoteCapabilityBinding, operation: ControlOperation,
        confirmationUi: PhoneLocalControlUi? = null,
        resolveDeliveryBinding: (ControlAccessBinding) -> RemoteCapabilityBinding): PhoneControlResult {
        fun requireAllowed(): CapabilityAuthorization.Allowed = evaluate(context, binding, operation) as? CapabilityAuthorization.Allowed
            ?: throw ControlRequestException("LOCAL_AUTHORIZATION_CHANGED")
        fun revalidate() { requireAllowed() }
        currentCoroutineContext().ensureActive()
        context.requirePresentationCurrent()
        val decision = requireAllowed()
        val revision = checkBinding(binding, operation).revision
        val provider = NativePhoneScreenRegistry.current ?: throw ControlRequestException("SCREEN_PROVIDER_UNAVAILABLE")
        provider.availability()?.let { throw ControlRequestException(it) }
        // 纯免确认读树不挂窗。手动读树复用确认窗口，SoM 与控屏仍须保留保护几何和急停。
        val ui = if (operation is ControlOperation.DumpTree && confirmationUi == null && decision.approval == null) null
        else PhoneLocalControlUiRegistry.current?.takeIf { confirmationUi == null || it === confirmationUi }
            ?: throw ControlRequestException("LOCAL_CONFIRMATION_UI_UNAVAILABLE")
        val requestId = ui?.let { context.scope.key.storageKey }
        return try {
            if (ui != null && requestId != null) ui.executing(requestId, context.requirePresentationCurrent)
            val result = provider.execute(context, operation, ::revalidate) { mayObserve(binding, revision) }
            currentCoroutineContext().ensureActive()
            // 原生端口确认的动作事实独立于当前的观察许可。
            val performed = operation is ControlOperation.Screen && result.result.values["performed"] == ControlValue.Boolean(true)
            if (!performed) revalidate()
            val observedOperation = when (operation) {
                is ControlOperation.DumpTree, ControlOperation.CaptureSom -> operation
                is ControlOperation.Screen -> when {
                    result.artifacts.isNotEmpty() -> ControlOperation.CaptureSom
                    result.ui?.values?.get("snapshotId") is ControlValue.Text -> readTree
                    else -> null
                }
                else -> null
            }
            if (observedOperation == null) result else result.copy(requireContentAccess = { access ->
                if (access.principal != binding.access.principal || access.authorizationEpoch != binding.access.authorizationEpoch ||
                    NativePhoneScreenRegistry.current !== provider) throw ControlRequestException("LOCAL_AUTHORIZATION_CHANGED")
                val current = resolveDeliveryBinding(access)
                val grant = checkBinding(current, observedOperation)
                if (grant.revision != revision || primitives(observedOperation).any { primitive ->
                        val local = policy(primitive)
                        !local.enabled || operation is ControlOperation.Screen && local.mode == CapabilityAuthorizationMode.MANUAL
                    }) throw ControlRequestException("LOCAL_AUTHORIZATION_CHANGED")
                provider.availability()?.let { throw ControlRequestException(it) }
            })
        } finally {
            // 手动确认的窗口由发起确认的装配清理，包括批准后尚未来得及进入内核的情况。
            if (confirmationUi == null && requestId != null) ui.finish(requestId)
        }
    }

    // 操控批准只覆盖操作本身，随后读树需要独立免确认许可。
    private fun mayObserve(binding: RemoteCapabilityBinding, revision: Long): Boolean = runCatching {
        checkBinding(binding, readTree).revision == revision &&
            policy("kernel.screen.read").let { it.enabled && it.mode != CapabilityAuthorizationMode.MANUAL }
    }.getOrDefault(false)

    fun cancel(context: PhoneExecutionContext, binding: RemoteCapabilityBinding) = authorization.cancel(binding.requestKey(context.scope.requestId))
    fun finish(context: PhoneExecutionContext, binding: RemoteCapabilityBinding) = authorization.finish(binding.requestKey(context.scope.requestId))
    private fun checkBinding(binding: RemoteCapabilityBinding, operation: ControlOperation): PairingGrant {
        if (!binding.isCurrent() || emergencyStopped()) throw ControlRequestException("REMOTE_AUTHORIZATION_CHANGED")
        val grant = grants.currentKernelGrant(binding.id) ?: throw ControlRequestException("REMOTE_AUTHORIZATION_CHANGED")
        primitives(operation).forEach { primitive ->
            if (primitive !in hostEnvelope() || primitive !in phoneLimits() || !grant.permits(primitive)) throw ControlRequestException("CAPABILITY_DENIED")
        }
        return grant
    }

    private val readTree = ControlOperation.DumpTree(ScreenReadQuery())
}
