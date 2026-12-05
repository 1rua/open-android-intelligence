package com.openandroidintelligence.kernel

import com.openandroidintelligence.control.ScreenReadQuery
import com.openandroidintelligence.control.ScreenEffectAuthority
import com.openandroidintelligence.control.remote.*
import java.util.logging.Level
import java.util.logging.Logger
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** 已编译进手机的原生目录；屏幕高频操作不经过插件 ABI 或 WASM。 */
class NativePhoneControlKernel(
    private val grants: PairingGrantStateHolder,
    private val authorization: CapabilityAuthorizationController,
    private val hostEnvelope: () -> Set<String>,
    private val phoneLimits: () -> Set<String>,
    private val policy: (String, PairingGrantState) -> CapabilityPolicy,
    private val emergencyStopped: () -> Boolean,
) {
    data class Assessment(val decision: CapabilityAuthorization, val revision: Long)

    fun primitives(operation: ControlOperation): Set<String> = when (operation) {
        is ControlOperation.DumpTree -> setOf("kernel.screen.read")
        ControlOperation.CaptureSom -> setOf("kernel.screen.read", "kernel.screen.capture")
        is ControlOperation.Screen -> setOf("kernel.screen.control")
        else -> throw ControlRequestException("CONTROL_OPERATION_UNSUPPORTED")
    }
    private fun scope(primitive: String, digest: String) = CapabilityRequestScope("native.remote.$primitive",
        if (primitive == "kernel.screen.control") DeviceOperation.CONTROL else DeviceOperation.READ, digest)
    fun evaluate(context: PhoneExecutionContext, binding: RemoteCapabilityBinding, operation: ControlOperation): Assessment {
        val snapshot = checkBinding(binding, operation)
        return evaluateWithSnapshot(context, binding, operation, snapshot) { Assessment(it, snapshot.revision) }
    }

    private fun <T : Any> evaluateWithSnapshot(context: PhoneExecutionContext, binding: RemoteCapabilityBinding,
        operation: ControlOperation, snapshot: PairingGrantState, use: (CapabilityAuthorization) -> T): T {
        val policies = primitives(operation).associateWith { policy(it, snapshot) }
        val key = binding.requestKey(context.scope.requestId)
        return grants.withCurrentGrantSnapshot(snapshot) {
            requireRemoteBinding(binding)
            use(evaluatePolicies(key, context.parameterDigest, policies, snapshot.revision))
        } ?: throw ControlRequestException("LOCAL_AUTHORIZATION_CHANGED")
    }

    private fun evaluatePolicies(key: String, digest: String, policies: Map<String, CapabilityPolicy>,
        revision: Long): CapabilityAuthorization {
        var awaiting = false
        var approval: LocalCapabilityApproval? = null
        for ((primitive, local) in policies) when (val decision = authorization.evaluate(key, scope(primitive, digest), local, revision)) {
            is CapabilityAuthorization.Denied -> return decision
            CapabilityAuthorization.AwaitingConfirmation -> awaiting = true
            is CapabilityAuthorization.Allowed -> approval = approval ?: decision.approval
        }
        return if (awaiting) CapabilityAuthorization.AwaitingConfirmation else CapabilityAuthorization.Allowed(approval)
    }
    fun approve(context: PhoneExecutionContext, binding: RemoteCapabilityBinding, operation: ControlOperation, revision: Long) {
        val snapshot = checkBinding(binding, operation, revision)
        grants.withCurrentGrantSnapshot(snapshot) {
            requireRemoteBinding(binding)
            primitives(operation).forEach { primitive -> authorization.approve(binding.requestKey(context.scope.requestId),
                scope(primitive, context.parameterDigest), 0, snapshot.revision, 5 * 60_000) }
        } ?: throw ControlRequestException("LOCAL_AUTHORIZATION_CHANGED")
    }
    suspend fun execute(context: PhoneExecutionContext, binding: RemoteCapabilityBinding, operation: ControlOperation,
        revision: Long,
        confirmationUi: PhoneLocalControlUi? = null,
        resolveDeliveryBinding: (ControlAccessBinding) -> RemoteCapabilityBinding): PhoneControlResult {
        fun <T : Any> withAllowed(use: (CapabilityAuthorization.Allowed) -> T): T {
            val snapshot = checkBinding(binding, operation, revision)
            return evaluateWithSnapshot(context, binding, operation, snapshot) { decision ->
                use(decision as? CapabilityAuthorization.Allowed ?: throw ControlRequestException("LOCAL_AUTHORIZATION_CHANGED"))
            }
        }
        fun revalidate() { withAllowed { Unit } }
        currentCoroutineContext().ensureActive()
        context.requirePresentationCurrent()
        val decision = withAllowed { it }
        val provider = NativePhoneScreenRegistry.current ?: throw ControlRequestException("SCREEN_PROVIDER_UNAVAILABLE")
        requireAvailable(provider)
        val ui = executionUi(operation, confirmationUi, decision)
        val requestId = context.scope.key.storageKey
        return try {
            ui?.executing(requestId, context.requirePresentationCurrent)
            // Android 同步提交在安装授权锁内，手势异步回调和观察留在锁外。
            val authority = ScreenEffectAuthority { submit -> withAllowed { submit() } }
            val result = provider.execute(context, operation, ::revalidate, authority) { mayObserve(binding, revision) }
            currentCoroutineContext().ensureActive()
            // 原生端口确认的动作事实独立于当前的观察许可。
            if (!result.confirmsScreenEffect(operation)) revalidate()
            val observation = observationFor(operation, result) ?: return result
            result.copy(requireContentAccess = { access ->
                requireObservationAccess(binding.access, access, provider)
                requireObservation(resolveDeliveryBinding(access), observation, revision, operation is ControlOperation.Screen)
                requireAvailable(provider)
            })
        } finally {
            // 手动确认的窗口由发起确认的装配清理，包括批准后尚未来得及进入内核的情况。
            if (confirmationUi == null) ui?.finish(requestId)
        }
    }

    private fun requireAvailable(provider: NativePhoneScreenPort) {
        provider.availability()?.let { throw ControlRequestException(it) }
    }

    private fun executionUi(operation: ControlOperation, confirmationUi: PhoneLocalControlUi?,
        decision: CapabilityAuthorization.Allowed): PhoneLocalControlUi? {
        // 纯免确认读树不挂窗。SoM 与控屏仍须保留保护几何和急停。
        if (operation is ControlOperation.DumpTree && confirmationUi == null && decision.approval == null) return null
        return PhoneLocalControlUiRegistry.current?.takeIf { confirmationUi == null || it === confirmationUi }
            ?: throw ControlRequestException("LOCAL_CONFIRMATION_UI_UNAVAILABLE")
    }

    private fun PhoneControlResult.confirmsScreenEffect(operation: ControlOperation): Boolean =
        operation is ControlOperation.Screen && result.values["performed"] == ControlValue.Boolean(true)

    private fun observationFor(operation: ControlOperation, result: PhoneControlResult): ControlOperation? = when (operation) {
        is ControlOperation.DumpTree, ControlOperation.CaptureSom -> operation
        is ControlOperation.Screen -> when {
            result.artifacts.isNotEmpty() -> ControlOperation.CaptureSom
            result.ui?.values?.get("snapshotId") is ControlValue.Text -> readTree
            else -> null
        }
        else -> null
    }

    private fun requireObservationAccess(owner: ControlAccessBinding, access: ControlAccessBinding, provider: NativePhoneScreenPort) {
        if (access.principal != owner.principal || access.authorizationEpoch != owner.authorizationEpoch ||
            NativePhoneScreenRegistry.current !== provider) throw ControlRequestException("LOCAL_AUTHORIZATION_CHANGED")
    }

    private fun requireObservation(binding: RemoteCapabilityBinding, operation: ControlOperation, revision: Long, automatic: Boolean) {
        val snapshot = checkBinding(binding, operation, revision)
        for (primitive in primitives(operation)) {
            val local = policy(primitive, snapshot)
            if (!local.enabled || automatic && local.mode == CapabilityAuthorizationMode.MANUAL) {
                throw ControlRequestException("LOCAL_AUTHORIZATION_CHANGED")
            }
        }
        if (grants.state.value !== snapshot) throw ControlRequestException("LOCAL_AUTHORIZATION_CHANGED")
    }

    // 操控批准只覆盖操作本身，随后读树需要独立免确认许可。
    private fun mayObserve(binding: RemoteCapabilityBinding, revision: Long): Boolean = try {
        requireObservation(binding, readTree, revision, automatic = true)
        true
    } catch (failure: ControlRequestException) {
        Logger.getLogger(NativePhoneControlKernel::class.java.name).log(Level.FINE, failure.code)
        false
    }

    fun cancel(context: PhoneExecutionContext, binding: RemoteCapabilityBinding) = authorization.cancel(binding.requestKey(context.scope.requestId))
    fun finish(context: PhoneExecutionContext, binding: RemoteCapabilityBinding) = authorization.finish(binding.requestKey(context.scope.requestId))
    private fun checkBinding(binding: RemoteCapabilityBinding, operation: ControlOperation,
        revision: Long? = null): PairingGrantState {
        requireRemoteBinding(binding)
        val snapshot = grants.currentGrantSnapshot(binding.id) ?: throw ControlRequestException("REMOTE_AUTHORIZATION_CHANGED")
        if (revision != null && snapshot.revision != revision) throw ControlRequestException("LOCAL_AUTHORIZATION_CHANGED")
        val grant = snapshot.asKernelGrant()
        primitives(operation).forEach { primitive ->
            if (primitive !in hostEnvelope() || primitive !in phoneLimits() || !grant.permits(primitive)) throw ControlRequestException("CAPABILITY_DENIED")
        }
        return snapshot
    }

    private fun requireRemoteBinding(binding: RemoteCapabilityBinding) {
        if (!binding.isCurrent() || emergencyStopped()) throw ControlRequestException("REMOTE_AUTHORIZATION_CHANGED")
    }

    private val readTree = ControlOperation.DumpTree(ScreenReadQuery())
}
