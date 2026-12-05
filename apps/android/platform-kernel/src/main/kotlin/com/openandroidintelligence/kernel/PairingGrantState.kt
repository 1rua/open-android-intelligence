package com.openandroidintelligence.kernel

import com.openandroidintelligence.plugin.pkg.PluginIdentity
import java.net.URI
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.Base64
import java.util.UUID
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** The platform primitive IDs currently surfaced by the pairing settings UI. */
object PairingGrantCapabilities {
    const val SMS = "org.openandroidintelligence.sms.query@1.0.0"
    const val NOTIFICATIONS = "org.openandroidintelligence.notifications.query@1.0.0"
}

/** Authenticated transport relationship; never a partition of capability policy storage. */
data class PairingGrantBinding(
    val gatewayId: String,
    val accountId: String,
    val installationId: String,
) {
    init {
        val validGateway = runCatching {
            val uri = URI(gatewayId)
            (uri.scheme == "https" || uri.scheme == "http") && !uri.host.isNullOrBlank()
        }.getOrDefault(false)
        require(validGateway) { "pairing grant gateway must be http or https" }
        require(accountId.isNotBlank()) { "pairing grant account must not be blank" }
        require(installationId.isNotBlank()) { "pairing grant installation must not be blank" }
    }

    /** Opaque transport/journal key. Kept for migration and request ownership, not policy storage. */
    val storageKey: String = Base64.getUrlEncoder().withoutPadding().encodeToString(
        listOf(gatewayId, accountId, installationId)
            .joinToString("\u0000")
            .toByteArray(StandardCharsets.UTF_8),
    )

    /** A local identity for the binding; it is not a Gateway wire identity. */
    val pairingId: String = "pairing_" + sha256Hex(storageKey).take(32)
}

/** Installation-wide decisions projected onto a transport binding; pairingId is never a storage scope. */
data class PairingGrantState(
    val pairingId: String,
    val granted: Set<String> = emptySet(),
    val revision: Long = 0L,
    val authorizationModelVersion: Int = CURRENT_AUTHORIZATION_MODEL,
    val explicitDisabled: Set<String> = emptySet(),
    val capabilityPolicies: Map<String, CapabilityPolicy> = emptyMap(),
    val localError: String? = null,
    /** 决策最后变更时的安装版本，供已完成任务按原读取范围复核。 */
    val decisionRevisions: Map<String, Long> = emptyMap(),
) {
    val migrationRequired: Boolean get() = authorizationModelVersion != CURRENT_AUTHORIZATION_MODEL

    init {
        require(pairingId.isNotBlank()) { "pairing grant ID must not be blank" }
        require(revision >= 0L) { "pairing grant revision must not be negative" }
        require(decisionRevisions.values.all { it in 1..revision }) { "LOCAL_POLICY_CORRUPTED" }
        require(authorizationModelVersion in 0..CURRENT_AUTHORIZATION_MODEL) { "unknown local authorization model" }
    }

    fun decisionRevision(keys: Iterable<String>): Long = keys.maxOfOrNull { decisionRevisions[it] ?: 0L } ?: 0L

    internal fun revisedFrom(previous: PairingGrantState): PairingGrantState {
        val nextRevision = Math.addExact(previous.revision, 1L)
        val keys = (granted - previous.granted) + (previous.granted - granted) +
            (explicitDisabled - previous.explicitDisabled) + (previous.explicitDisabled - explicitDisabled) +
            (capabilityPolicies.keys + previous.capabilityPolicies.keys).filter { capabilityPolicies[it] != previous.capabilityPolicies[it] }
        return copy(revision = nextRevision, decisionRevisions = previous.decisionRevisions + keys.associateWith { nextRevision })
    }

    fun asKernelGrant(): PairingGrant = PairingGrant(
        pairingId = pairingId,
        granted = if (localError == null) granted else emptySet(),
        revision = revision,
        backgroundSync = "kernel.background.run" in granted && "kernel.background.run" !in explicitDisabled,
        defaultEnabled = !migrationRequired && localError == null,
        disabled = stablePluginCapabilityDenials(explicitDisabled),
    )

    fun permits(capability: String): Boolean = asKernelGrant().permits(capability)

    fun capabilityPolicy(key: String): CapabilityPolicy =
        if (localError != null || migrationRequired) CapabilityPolicy(enabled = false)
        else capabilityPolicies[key] ?: CapabilityPolicy()

    fun withStablePluginCapabilityDenials(): PairingGrantState {
        val disabled = stablePluginCapabilityDenials(explicitDisabled)
        return if (disabled == explicitDisabled) this else copy(explicitDisabled = disabled)
    }

    companion object {
        const val CURRENT_AUTHORIZATION_MODEL = 5

        /** Legacy representation accepted only by migration readers, never an execution permit. */
        fun legacy(pairingId: String, revision: Long = 0L) = PairingGrantState(
            pairingId = pairingId, revision = revision, authorizationModelVersion = 1,
        )
    }
}

interface PairingGrantStore {
    fun load(binding: PairingGrantBinding): PairingGrantState

    fun save(binding: PairingGrantBinding, state: PairingGrantState)

}

/** Deterministic store used by JVM tests and by no Android UI code. */
class InMemoryPairingGrantStore : PairingGrantStore {
    private var global = PairingGrantState(INSTALLATION_POLICY_ID)
    @Synchronized override fun load(binding: PairingGrantBinding): PairingGrantState =
        global.copy(pairingId = binding.pairingId)
    @Synchronized override fun save(binding: PairingGrantBinding, state: PairingGrantState) {
        require(state.pairingId == binding.pairingId) { "pairing grant binding mismatch" }
        global = state.withStablePluginCapabilityDenials().copy(pairingId = INSTALLATION_POLICY_ID)
    }
}

const val INSTALLATION_POLICY_ID = "android-installation-capability-policy"
private val LOCAL_POLICY_BINDING = PairingGrantBinding("https://android.invalid", "local-policy", "installation")

/**
 * Owns the current local grant and exposes it both to Compose and to the kernel.
 * Every mutation is persisted before it becomes observable and is audited once.
 */
class PairingGrantStateHolder(
    private val store: PairingGrantStore,
    private val audit: AndroidAuditStore,
) {
    private val _state = MutableStateFlow<PairingGrantState?>(
        loadPolicy(LOCAL_POLICY_BINDING).copy(pairingId = INSTALLATION_POLICY_ID),
    )
    val state: StateFlow<PairingGrantState?> = _state.asStateFlow()

    private data class BoundGrant(val binding: PairingGrantBinding, val state: PairingGrantState,
        val current: () -> Boolean)

    @Volatile private var boundGrant: BoundGrant? = null
    private val verifiedBindings = java.util.concurrent.ConcurrentHashMap<String, PairingGrantBinding>()
    private val connectionChecks = java.util.concurrent.ConcurrentHashMap<String, () -> Boolean>()
    private val remoteConnections = java.util.concurrent.ConcurrentHashMap<String, RemoteCapabilityBinding>()
    private val remoteBackgroundCalls = java.util.concurrent.ConcurrentHashMap<String, RemoteBackgroundBinding>()
    private fun current(check: () -> Boolean): Boolean = runCatching(check).getOrDefault(false)
    val authorization = CapabilityAuthorizationController()

    @Synchronized
    fun bind(nextBinding: PairingGrantBinding, connectionCurrent: () -> Boolean = { true }) {
        boundGrant = null
        _state.value = _state.value?.copy(pairingId = INSTALLATION_POLICY_ID)
        val loaded = recoverInterruptedPolicyWrite(loadPolicy(nextBinding), nextBinding)
        if (loaded.localError == null) {
            boundGrant = BoundGrant(nextBinding, loaded, connectionCurrent)
            _state.value = loaded
        } else _state.value = loaded.copy(pairingId = INSTALLATION_POLICY_ID)
    }

    // 恢复当前格式中断的写入，保留只读和关闭决定，自动模式降为手动。
    private fun recoverInterruptedPolicyWrite(state: PairingGrantState, binding: PairingGrantBinding): PairingGrantState {
        if (state.localError != "LOCAL_AUTHORIZATION_UPDATE_INCOMPLETE") return state
        val policies = state.capabilityPolicies.mapValues { (_, policy) ->
            if (policy.mode == CapabilityAuthorizationMode.AUTOMATIC) policy.copy(mode = CapabilityAuthorizationMode.MANUAL)
            else policy
        }
        val recovered = state.copy(localError = null, capabilityPolicies = policies).revisedFrom(state)
        return try {
            audit.record("platform", binding.accountId, binding.pairingId,
                "capability.policy.recovered", AuditOutcome.ALLOWED, "policy-recovery-${recovered.revision}")
            store.save(binding, recovered)
            recovered
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (failure: IllegalStateException) {
            java.util.logging.Logger.getLogger(PairingGrantStateHolder::class.java.name)
                .log(java.util.logging.Level.WARNING, "LOCAL_AUTHORIZATION_RECOVERY_FAILED", failure)
            state
        }
    }

    fun capabilityPolicy(key: String): CapabilityPolicy =
        _state.value?.capabilityPolicy(key) ?: CapabilityPolicy(enabled = false)

    @Synchronized
    fun updateCapabilityPolicy(key: String, policy: CapabilityPolicy): PairingGrantState {
        require(key.isNotBlank())
        return update { it.copy(capabilityPolicies = it.capabilityPolicies + (key to policy)) }
    }

    @Synchronized
    fun updateCapabilityPolicies(policies: Map<String, CapabilityPolicy>): PairingGrantState =
        update { it.copy(capabilityPolicies = it.capabilityPolicies + policies.toMap()) }

    /** 只修改给定键，null 移除条目。版本已变化时返回 null，保留现有决策。 */
    @Synchronized
    fun compareAndSetCapabilityPolicies(
        expectedRevision: Long,
        changes: Map<String, CapabilityPolicy?>,
    ): PairingGrantState? {
        if (_state.value?.revision != expectedRevision) return null
        return update { current ->
            val policies = current.capabilityPolicies.toMutableMap()
            for ((key, policy) in changes) {
                if (policy == null) policies.remove(key) else policies[key] = policy
            }
            current.copy(capabilityPolicies = policies.toMap())
        }
    }

    fun recordRequestDecision(requestId: String, accountId: String, pairingId: String, action: String, allowed: Boolean) {
        audit.record("platform", accountId, pairingId, action,
            if (allowed) AuditOutcome.ALLOWED else AuditOutcome.DENIED, requestId)
    }

    fun revokeTemporaryApprovals() { authorization.revokeAll() }

    @Synchronized
    fun updatePrimitive(primitive: String, enabled: Boolean): PairingGrantState =
        update { current ->
            val nextGranted = if (enabled) current.granted + primitive else current.granted - primitive
            current.copy(granted = nextGranted,
                explicitDisabled = if (enabled) current.explicitDisabled - primitive else current.explicitDisabled + primitive)
        }

    @Synchronized
    fun updatePrimitives(primitives: Set<String>, enabled: Boolean): PairingGrantState = update { current ->
        current.copy(granted = if (enabled) current.granted + primitives else current.granted - primitives,
            explicitDisabled = if (enabled) current.explicitDisabled - primitives else current.explicitDisabled + primitives)
    }

    /** Reopening this author never changes another author's deny or the independent background choice. */
    @Synchronized
    fun updatePluginCapabilities(identity: PluginIdentity, declared: Set<String>, enabled: Boolean): PairingGrantState = update { current ->
        val decision = pluginCapabilityDecisionKey(identity)
        val scoped = declared.map { identityGrantKey(identity, it) }
            .filterTo(linkedSetOf()) { pluginCapabilityDecisionKey(it) == decision }
        val oldDecisions = current.explicitDisabled.filter { pluginCapabilityDecisionKey(it) == decision }.toSet()
        current.copy(
            granted = if (enabled) current.granted else current.granted.filterNot {
                pluginCapabilityDecisionKey(it) == decision
            }.toSet(),
            explicitDisabled = if (enabled) current.explicitDisabled - oldDecisions
                else current.explicitDisabled + scoped + decision,
        )
    }

    /** The shared background primitive only aggregates independently allowed plugin authors. */
    @Synchronized
    fun updatePluginBackground(identity: PluginIdentity, enabled: Boolean): PairingGrantState = update { current ->
        val background = "kernel.background.run"
        val scoped = identityGrantKey(identity, background)
        val granted = if (enabled) current.granted + scoped else current.granted - scoped
        val disabled = if (enabled) current.explicitDisabled - scoped else current.explicitDisabled + scoped
        val anyAllowedAuthor = granted.any {
            it.startsWith("plugin:") && it.endsWith(":$background") && it !in disabled
        }
        current.copy(
            granted = if (anyAllowedAuthor) granted + background else granted - background,
            explicitDisabled = disabled,
        )
    }

    fun currentBinding(): PairingGrantBinding? = boundGrant?.binding

    /** Only the authenticated connection composition can register these transport relationships. */
    fun attachConnection(binding: PairingGrantBinding, connectionCurrent: () -> Boolean = { true }): String {
        check(_state.value?.migrationRequired == false && _state.value?.localError == null) { "LOCAL_AUTHORIZATION_MODEL_UNSUPPORTED" }
        val registrationId = UUID.randomUUID().toString()
        connectionChecks[registrationId] = connectionCurrent
        verifiedBindings[registrationId] = binding
        return registrationId
    }

    fun detachConnection(binding: PairingGrantBinding, registrationId: String? = null) {
        if (registrationId != null) {
            if (verifiedBindings.remove(registrationId, binding)) connectionChecks.remove(registrationId)
        } else verifiedBindings.entries.filter { it.value == binding }.forEach {
            if (verifiedBindings.remove(it.key, it.value)) connectionChecks.remove(it.key)
        }
    }
    fun isConnectionCurrent(binding: PairingGrantBinding): Boolean =
        boundGrant?.let { it.binding == binding && current(it.current) } == true ||
            verifiedBindings.entries.any { it.value == binding && connectionChecks[it.key]?.let(::current) == true }

    fun currentKernelGrant(pairingId: String): PairingGrant? =
        currentGrantSnapshot(pairingId)?.copy(pairingId = pairingId)?.asKernelGrant()

    internal fun currentGrantSnapshot(pairingId: String): PairingGrantState? =
        _state.value?.takeIf { snapshot ->
            remoteBackgroundCalls.values.any { it.id == pairingId && it.isCurrent() && it.localGrantRevision == snapshot.revision } ||
            remoteConnections.values.any { it.id == pairingId && it.isCurrent() } ||
            boundGrant?.let { it.binding.pairingId == pairingId && current(it.current) } == true ||
            verifiedBindings.entries.any { it.value.pairingId == pairingId && connectionChecks[it.key]?.let(::current) == true }
        }

    /** 安装授权变更与当前快照内的同步操作按同一把锁排序。操作不得等待异步回执。 */
    @Synchronized
    fun <T : Any> withCurrentGrantSnapshot(snapshot: PairingGrantState, evaluate: () -> T): T? =
        if (_state.value === snapshot) evaluate() else null

    /** 复用安装级用户决策，仅为已认证 Remote 连接提供内核投影。 */
    fun attachRemoteConnection(binding: RemoteCapabilityBinding): AutoCloseable {
        check(binding.isCurrent()) { "REMOTE_AUTHORIZATION_CHANGED" }
        val registration = UUID.randomUUID().toString()
        remoteConnections[registration] = binding
        return AutoCloseable { remoteConnections.remove(registration, binding) }
    }

    /** 安装级本机后台许可在每个内核调用边界重新复核，不模拟永远在线的 Remote 连接。 */
    fun attachRemoteBackground(binding: RemoteBackgroundBinding): AutoCloseable {
        check(binding.isCurrent() && binding.localGrantRevision == _state.value?.revision) { "REMOTE_BACKGROUND_AUTHORIZATION_CHANGED" }
        val registration = UUID.randomUUID().toString()
        remoteBackgroundCalls[registration] = binding
        return AutoCloseable { remoteBackgroundCalls.remove(registration, binding) }
    }

    @Synchronized
    fun unbind() {
        boundGrant = null
        _state.value = _state.value?.copy(pairingId = INSTALLATION_POLICY_ID)
    }

    @Synchronized
    fun clearCurrent() {
        unbind()
    }

    @Synchronized
    fun clearFor(target: PairingGrantBinding) {
        detachConnection(target)
        if (boundGrant?.binding == target) unbind()
    }

    private fun loadPolicy(binding: PairingGrantBinding): PairingGrantState = try {
        store.load(binding).also {
            check(it.pairingId == binding.pairingId && !it.migrationRequired) { "LOCAL_AUTHORIZATION_MODEL_UNSUPPORTED" }
        }.withStablePluginCapabilityDenials()
    } catch (failure: Exception) {
        PairingGrantState(binding.pairingId, localError = failure.message?.takeIf {
            it.matches(Regex("[A-Z0-9_]{1,128}"))
        } ?: "LOCAL_AUTHORIZATION_STATE_UNAVAILABLE")
    }

    private fun update(
        transform: (PairingGrantState) -> PairingGrantState,
    ): PairingGrantState {
        val bound = boundGrant
        val currentBinding = bound?.binding ?: LOCAL_POLICY_BINDING
        val current = (_state.value ?: store.load(currentBinding)).copy(pairingId = currentBinding.pairingId)
        check(current.localError == null) { current.localError ?: "LOCAL_AUTHORIZATION_STATE_UNAVAILABLE" }
        val next = transform(current).withStablePluginCapabilityDenials()
        if (next == current) return current
        val persisted = next.revisedFrom(current)
        // Commit a durable deny barrier before auditing. A crash or audit failure must never
        // resurrect the previous automatic grant or complete an unconfirmed permission expansion.
        val barrier = persisted.copy(localError = "LOCAL_AUTHORIZATION_UPDATE_INCOMPLETE")
        store.save(currentBinding, barrier)
        authorization.revokeAll()
        if (bound != null) boundGrant = BoundGrant(currentBinding, barrier, bound.current)
        _state.value = if (bound == null) barrier.copy(pairingId = INSTALLATION_POLICY_ID) else barrier
        try {
            audit.record(
                pluginId = "platform",
                accountId = currentBinding.accountId,
                pairingId = currentBinding.pairingId,
                action = "capability.policy.changed",
                outcome = AuditOutcome.ALLOWED,
                correlationId = "grant-${persisted.revision}-${UUID.randomUUID()}",
            )
        } catch (cause: Exception) {
            throw IllegalStateException("LOCAL_AUTHORIZATION_AUDIT_FAILED", cause)
        }
        store.save(currentBinding, persisted)
        authorization.revokeAll()
        if (bound != null) boundGrant = BoundGrant(currentBinding, persisted, bound.current)
        _state.value = if (bound == null) persisted.copy(pairingId = INSTALLATION_POLICY_ID) else persisted
        return persisted
    }
}

private fun sha256Hex(value: String): String = MessageDigest.getInstance("SHA-256")
    .digest(value.toByteArray(StandardCharsets.UTF_8))
    .joinToString("") { byte -> "%02x".format(byte.toInt() and 0xff) }
