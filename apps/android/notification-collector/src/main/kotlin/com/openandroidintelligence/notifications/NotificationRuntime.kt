package com.openandroidintelligence.notifications

import com.openandroidintelligence.core.model.AuthorizationDecision
import com.openandroidintelligence.core.model.NotificationAuthorization
import com.openandroidintelligence.policy.PersistentNotificationPolicyAuthority
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** 在监听服务生命周期内把最新读取策略应用到采集器。 */
class NotificationRuntime(
    initialCollector: AndroidNotificationCollector,
    private val policyAuthority: PersistentNotificationPolicyAuthority? = null,
) {
    private val lock = Any()
    private var collector = initialCollector
    private var policyRegistration: AutoCloseable? = null

    fun currentCollector(): AndroidNotificationCollector = synchronized(lock) { collector }

    fun start() = synchronized(lock) {
        if (policyRegistration != null) return@synchronized
        val authority = policyAuthority ?: return@synchronized
        policyRegistration = authority.addListener {
            // 回调可能晚于其他提交，取锁后再选择要交给采集器的策略版本。
            synchronized(lock) { collector.applyPolicyBlocking(authority.snapshot().policy) }
        }
        reconcileStartupPolicy(authority)
    }

    fun stop() = synchronized(lock) {
        policyRegistration?.close()
        policyRegistration = null
    }

    fun replaceCollector(value: AndroidNotificationCollector) = synchronized(lock) {
        collector = value
        policyAuthority?.let { collector.applyPolicyBlocking(it.snapshot().policy) }
    }

    /**
     * The listener closes the registration gap, while this bounded loop closes
     * the snapshot/apply gap during startup. The caller holds [lock], so a
     * listener callback cannot apply an older policy between these reads.
     */
    private fun reconcileStartupPolicy(authority: PersistentNotificationPolicyAuthority) {
        repeat(MAX_STARTUP_POLICY_RECONCILIATION_ATTEMPTS) {
            val policy = authority.snapshot().policy

            try {
                collector.applyPolicyBlocking(policy)
            } catch (race: PolicyRevisionRace) {
                // A newer authority snapshot can legitimately win a concurrent
                // listener callback; retry only when its revision advanced.
                if (authority.snapshot().policy.policyRevision > policy.policyRevision) return@repeat
                throw race
            }

            val latest = authority.snapshot().policy
            if (latest.policyRevision == policy.policyRevision && latest == policy) return
        }
    }

    private companion object {
        const val MAX_STARTUP_POLICY_RECONCILIATION_ATTEMPTS = 4
    }
}

fun interface NotificationRuntimeFactory {
    fun create(): NotificationRuntime
}

/** 监听服务由系统创建，进程启动时注册真实的读取策略。 */
object NotificationRuntimeFactoryRegistry {
    private val _listenerConnected = MutableStateFlow(false)
    val listenerConnectedFlow: StateFlow<Boolean> = _listenerConnected.asStateFlow()

    @Volatile internal var activeSession: NotificationListenerSession? = null
        set(value) {
            field = value
            _listenerConnected.value = value?.isConnected() == true
        }

    /** Refresh from the connected OS listener; a created or disconnected service is unavailable. */
    fun connectedCollector(): AndroidNotificationCollector? = activeSession?.refresh()
    fun isListenerConnected(): Boolean = activeSession?.isConnected() == true
    private val defaultFactory = NotificationRuntimeFactory {
        NotificationRuntime(
            initialCollector = AndroidNotificationCollector(
                authorization = NotificationAuthorization { _, _, _ ->
                    AuthorizationDecision.deny("NO_AUTHORIZATION")
                },
            ),
        )
    }

    @Volatile
    private var factory: NotificationRuntimeFactory = defaultFactory

    fun install(value: NotificationRuntimeFactory) {
        factory = value
    }

    fun create(): NotificationRuntime = factory.create()

    fun reset() {
        factory = defaultFactory
        activeSession?.disconnect()
        activeSession = null
    }
}
