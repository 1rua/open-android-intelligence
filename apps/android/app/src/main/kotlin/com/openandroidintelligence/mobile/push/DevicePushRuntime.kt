package com.openandroidintelligence.mobile.push

import com.openandroidintelligence.gateway.schema.Json
import com.openandroidintelligence.kernel.SmsScopeMatcher
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.io.IOException
import java.util.logging.Logger

/**
 * 本机推送运行时。采集与加密队列操作由 IO 调用，账号由真实会话状态提供。
 * 安装级读取决定和推送筛选各自生效，新进程在同步账号之前不采集或投递。
 */
class DevicePushRuntime(
    store: EncryptedPushStateStore,
    private val systemAccess: PushSystemAccess,
    clock: PushClock = SystemPushClock,
    private val attemptTimeoutMs: Long = 30_000,
) {
    private val active = mutableSetOf<ActiveAttempt>()
    private val journal = PushStateJournal(store, clock) { cancel(active.toList()) }
    private val lock = journal.lock
    private val state get() = journal.state
    internal val configurationAvailable = journal.configurationAvailable
    private val drainLock = Mutex()
    private var loginEpoch = 0L
    private var remoteAccount: Triple<String, String, Long>? = null
    private val loggedIn get() = journal.healthy && remoteAccount != null

    /** Process-local hook: composition enqueues unique Android system work, never starts a poll loop. */
    @Volatile var onWorkAvailable: (() -> Unit)? = null
    @Volatile var schedulingFailed: Boolean = false
        private set

    init {
        require(attemptTimeoutMs in 1..120_000)
        synchronized(lock) {
            // 持久时间锚和单调时间用于恢复原期限，避免时钟回拨延长保留期。
            maintainLocked()
        }
    }

    fun snapshot(): PushSnapshot = synchronized(lock) {
        journal.checkConfigurationAvailable()
        snapshotLocked()
    }

    fun configure(configuration: PushConfiguration, expectedConfiguration: PushConfiguration? = null): PushSnapshot {
        val cancellations: List<ActiveAttempt>
        val snapshot: PushSnapshot
        synchronized(lock) {
            journal.checkConfigurationAvailable()
            check(expectedConfiguration == null || expectedConfiguration == state.configuration) { "PUSH_CONFIGURATION_CHANGED" }
            val nextConfig = configuration.frozen()
            val configurationChanged = nextConfig != state.configuration
            val now = now()
            var revoked = 0L
            val events = state.events.mapNotNull { queued ->
                val allowed = nextConfig.permitsQueued(queued)
                val endpoints = nextConfig.endpointsFor(queued.event.kind)
                val targets = queued.targets.filterKeys { allowed && it in endpoints }
                revoked += queued.targets.size - targets.size
                if (targets.isEmpty()) null else queued.copy(
                    retentionDeadlineEpochMs = minOf(
                        queued.retentionDeadlineEpochMs,
                        queued.event.capturedAtEpochMs + nextConfig.retentionHours * PUSH_HOUR_MS,
                    ),
                    targets = targets,
                )
            }
            var next = state.copy(configuration = nextConfig, events = events, revokedDeliveries = state.revokedDeliveries + revoked,
                lastFailureByTarget = state.lastFailureByTarget.filterKeys { key ->
                    (nextConfig.sms.endpoints + nextConfig.notifications.endpoints).any { it.remoteTarget.identity == key }
                },
                authorizationGeneration = if (configurationChanged) nextAuthorizationGeneration() else state.authorizationGeneration)
            next = prune(next, now)
            // Never silently evict unacknowledged data to save a smaller capacity setting.
            require(next.events.size <= nextConfig.maxEvents && queueBudgetSize(next) <= nextConfig.maxQueueBytes) {
                "PUSH_CAPACITY_BELOW_CURRENT_USAGE"
            }
            if (next != state) commitConfiguration(next, configurationChanged)
            cancellations = active.filter { !authorized(it.delivery, it.loginEpoch, it.readAuthorizationRevision) }
            snapshot = snapshotLocked()
        }
        cancel(cancellations)
        wakeWork()
        return snapshot
    }

    /** 急停使已经开始的采集和投递失效，即使用户随后立即恢复。 */
    internal fun onEmergencyStop() {
        val attempts = synchronized(lock) {
            loginEpoch += 1
            active.toList()
        }
        cancel(attempts)
    }

    internal fun onInstallationPolicyChanged() {
        val stale = synchronized(lock) { active.filterNot { permittedRevision(it.delivery.event.kind, it.readAuthorizationRevision) } }
        cancel(stale)
        wakeWork()
    }

    /** 活动账号与授权代次在同一把锁下更新，已入队的内容始终保留原目标。 */
    fun onRemoteAccountChanged(origin: String?, accountId: String?, epoch: Long?) {
        val next = if (origin != null && accountId != null && epoch != null) Triple(origin, accountId, epoch) else null
        val cancellations = synchronized(lock) {
            if (remoteAccount == next) return
            remoteAccount = next
            loginEpoch += 1
            maintainLocked()
            active.toList()
        }
        cancel(cancellations)
        if (next != null) wakeWork()
    }

    private fun accountPermits(endpoint: PushEndpoint): Boolean = endpoint.remoteTarget.let {
        remoteAccount == Triple(it.origin, it.accountId, it.accountEpoch)
    }

    private fun routeRevision(endpoint: PushEndpoint, kind: PushKind): Long? {
        if (!loggedIn || !accountPermits(endpoint) || endpoint !in state.configuration.endpointsFor(kind)) return null
        return systemAccess.authorizationRevision(kind)
    }

    fun isCollectionAllowed(kind: PushKind): Boolean = collectionRevision(kind) != null

    internal fun collectionRevision(kind: PushKind, packageName: String? = null): PushCollectionRevision? = synchronized(lock) {
        if (!loggedIn || !state.configuration.allowsCollection(kind, packageName, ::accountPermits)) return@synchronized null
        systemAccess.authorizationRevision(kind)?.let { PushCollectionRevision(it, loginEpoch, state.authorizationGeneration) }
    }

    fun onNotification(notification: PushNotification, expectedRevision: PushCollectionRevision? = null): PushCaptureResult = synchronized(lock) {
        checkHealthy()
        if (!loggedIn) return@synchronized PushCaptureResult(PushCaptureStatus.LOGGED_OUT)
        if (!currentCollectionRevision(PushKind.NOTIFICATION, expectedRevision)) return@synchronized PushCaptureResult(PushCaptureStatus.DISABLED)
        val settings = state.configuration.notifications
        if (!settings.enabled || settings.endpoints.isEmpty()) return@synchronized PushCaptureResult(PushCaptureStatus.DISABLED)
        if (!settings.scope.matches(notification.packageName, notification.title, notification.body)) {
            return@synchronized PushCaptureResult(PushCaptureStatus.OUT_OF_SCOPE)
        }
        val record = linkedMapOf<String, Any?>(
            "notificationKey" to notification.notificationKey,
            "packageName" to notification.packageName,
            "postedAtEpochMs" to notification.postedAtEpochMs,
            "appLabel" to notification.appLabel,
            "channelId" to notification.channelId,
            "title" to notification.title,
            "body" to notification.body,
        )
        // Changes to a notification get distinct IDs; reconnecting the same OS record does not.
        val eligible=settings.endpoints.filterTo(linkedSetOf(),::accountPermits)
        if (eligible.isEmpty()) return@synchronized PushCaptureResult(PushCaptureStatus.DISABLED)
        enqueue(PushKind.NOTIFICATION, notification.postedAtEpochMs, listOf(
            notification.packageName, notification.notificationKey, notification.postedAtEpochMs, notification.title, notification.body,
        ), record, eligible)
    }.also { if (it.status == PushCaptureStatus.ENQUEUED) wakeWork() }

    fun onSms(sms: PushSms, expectedScope: SmsPushScope? = null, expectedRevision: PushCollectionRevision? = null): PushCaptureResult = synchronized(lock) {
        checkHealthy()
        if (!loggedIn) return@synchronized PushCaptureResult(PushCaptureStatus.LOGGED_OUT)
        if (!currentCollectionRevision(PushKind.SMS, expectedRevision))
            return@synchronized PushCaptureResult(PushCaptureStatus.DISABLED)
        val settings = state.configuration.sms
        if (expectedScope != null && expectedScope != settings.scope)
            return@synchronized PushCaptureResult(PushCaptureStatus.OUT_OF_SCOPE)
        if (!settings.enabled || settings.endpoints.isEmpty()) return@synchronized PushCaptureResult(PushCaptureStatus.DISABLED)
        if (!SmsScopeMatcher.matches(settings.scope.mode, settings.scope.senderAddresses, settings.scope.keywords,
                sms.senderAddress, sms.body, sms.matchedKeywords)) {
            return@synchronized PushCaptureResult(PushCaptureStatus.OUT_OF_SCOPE)
        }
        enqueueSms(sms, settings)
    }.also { if (it.status == PushCaptureStatus.ENQUEUED) wakeWork() }

    private fun enqueueSms(sms: PushSms, settings: SmsPushSettings): PushCaptureResult {
        val eligible = settings.endpoints.filterTo(linkedSetOf(), ::accountPermits)
        if (eligible.isEmpty()) return PushCaptureResult(PushCaptureStatus.DISABLED)
        val record = linkedMapOf<String, Any?>(
            "providerId" to sms.providerId,
            "senderAddress" to sms.senderAddress,
            "receivedAtEpochMs" to sms.receivedAtEpochMs,
            "threadId" to sms.threadId,
            "subscriptionId" to sms.subscriptionId,
            "body" to sms.body,
        )
        return enqueue(PushKind.SMS, sms.receivedAtEpochMs, listOf(sms.providerId, sms.receivedAtEpochMs, sms.subscriptionId),
            record, eligible, PushSmsCursor(sms.providerId, sms.receivedAtEpochMs), settings.scope.matchedKeywordProof(sms))
    }

    fun smsCursor(): PushSmsCursor? = synchronized(lock) { checkHealthy(); state.smsCursor }

    /** A rejected native row has no payload, but its scan position must still be durable. */
    fun advanceSmsCursor(cursor: PushSmsCursor, expectedScope: SmsPushScope, expectedRevision: PushCollectionRevision? = null): Boolean = synchronized(lock) {
        checkHealthy()
        val revision = collectionRevision(PushKind.SMS)
        if (state.configuration.sms.scope != expectedScope || revision == null ||
            (expectedRevision != null && expectedRevision != revision)) return@synchronized false
        if (state.smsCursor == null || cursor > state.smsCursor!!) commit(state.copy(smsCursor = cursor))
        true
    }

    /** Safe while offline or logged out; expires content without opening a connection. */
    fun maintain(): PushSnapshot = synchronized(lock) {
        checkHealthy()
        maintainLocked()
        snapshotLocked()
    }

    private fun nextAuthorizationGeneration(): Long {
        check(state.authorizationGeneration < Long.MAX_VALUE) { "PUSH_AUTHORIZATION_GENERATION_EXHAUSTED" }
        return state.authorizationGeneration+1
    }

    /** One bounded drain, with no internal polling loop or implicit authentication fallback. */
    suspend fun deliver(
        transport: PushTransport,
        maxDeliveries: Int = 64,
    ): PushDeliveryResult = drainLock.withLock {
        require(maxDeliveries in 1..512)
        val candidates = deliveryCandidates(maxDeliveries)
        val outcomes = mutableListOf<AttemptOutcome>()
        for (delivery in candidates) {
            currentCoroutineContext().ensureActive()
            runAttempt(transport, delivery)?.let(outcomes::add)
        }
        synchronized(lock) {
            deliveryResult(outcomes.size, outcomes.count { it == AttemptOutcome.DELIVERED },
                outcomes.count { it == AttemptOutcome.FAILED }, paused = !loggedIn)
        }
    }

    private fun deliveryCandidates(limit: Int): List<PushDelivery> = synchronized(lock) {
        checkHealthy()
        maintainLocked()
        if (!loggedIn) return@synchronized emptyList()
        val allowedKinds = PushKind.entries.filter { permittedRevision(it, null) }.toSet()
        state.events.asSequence().filter { it.event.kind in allowedKinds }
            .flatMap { queued -> queued.targets.asSequence().filterNot { it.value.outcomeUnknown }
                .map { PushDelivery(queued.event, it.key, it.value.requestId) } }
            .filter { accountPermits(it.endpoint) }
            .take(limit).toList()
    }

    private suspend fun runAttempt(transport: PushTransport, delivery: PushDelivery): AttemptOutcome? = supervisorScope {
        val epoch = synchronized(lock) { loginEpoch }
        val revision = systemAccess.authorizationRevision(delivery.event.kind) ?: return@supervisorScope null
        val task = async(start = CoroutineStart.LAZY) { withTimeout(attemptTimeoutMs) { attempt(transport, delivery, epoch, revision) } }
        val running = ActiveAttempt(delivery, epoch, revision, task)
        if (!registerAttempt(running)) {
            task.cancel()
            return@supervisorScope null
        }
        try {
            task.await()
        } catch (cancelled: CancellationException) {
            currentCoroutineContext().ensureActive()
            retryAttempt(cancelled)
        } catch (failure: IllegalStateException) {
            retryAttempt(failure)
        } catch (failure: IllegalArgumentException) {
            retryAttempt(failure)
        } catch (failure: IOException) {
            retryAttempt(failure)
        } finally {
            synchronized(lock) { active -= running }
        }
    }

    private fun retryAttempt(failure: Exception): AttemptOutcome {
        Logger.getLogger(DevicePushRuntime::class.java.name).fine("PUSH_DELIVERY_RETRY:${failure.javaClass.simpleName}")
        return AttemptOutcome.FAILED
    }

    private fun registerAttempt(running: ActiveAttempt): Boolean = synchronized(lock) {
        if (!authorized(running.delivery, running.loginEpoch, running.readAuthorizationRevision)) return@synchronized false
        advanceDeliveryLocked(running.delivery)
        active += running
        true
    }

    private fun advanceDeliveryLocked(delivery: PushDelivery) {
        val queued = state.events.first { it.event.eventId == delivery.event.eventId }
        if (state.events.last() == queued && queued.targets.keys.last() == delivery.endpoint) return
        val targets = queued.targets.toMutableMap()
        val dispatch = checkNotNull(targets.remove(delivery.endpoint))
        targets[delivery.endpoint] = dispatch
        // 出站前持久化轮转顺序，离线或中断的目标不会一直占据队首。
        commit(state.copy(
            events = state.events.filter { it.event.eventId != delivery.event.eventId } + queued.copy(targets = targets),
            observedAtEpochMs = now(),
        ))
    }

    private suspend fun attempt(transport: PushTransport, delivery: PushDelivery, epoch: Long, revision: Long): AttemptOutcome {
        // 目标暂时不可达时保留原队列，直至授权撤销或到期。
        if (transport.verifyEndpoint(delivery.endpoint) != EndpointVerification.VALID) return AttemptOutcome.FAILED
        val stillAuthorized = { synchronized(lock) { authorized(delivery, epoch, revision) } }
        if (!stillAuthorized()) return AttemptOutcome.SKIPPED
        val attempt = RemotePushAttempt(lock)
        val outcome = try {
            withContext(attempt) {
                transport.send(delivery, stillAuthorized) {
                    synchronized(lock) {
                        if (!stillAuthorized()) throw RemotePushNotDispatched("PUSH_AUTHORIZATION_CHANGED")
                        markDispatchLocked(delivery)
                    }
                }
            }
        } catch (cancelled: CancellationException) {
            if (attempt.confirmedNotSent) {
                synchronized(lock) { finishLocked(delivery, PushOutcome.NOT_SENT) }
            }
            throw cancelled
        }
        return synchronized(lock) { finishLocked(delivery, outcome) }
    }

    /** 在正文提交前先把此目标封为结果未知。写失败、崩溃和失联均不能触发盲重发。 */
    private fun markDispatchLocked(delivery: PushDelivery) {
        val queued = checkNotNull(queuedFor(delivery))
        val dispatch = queued.targets.getValue(delivery.endpoint)
        check(!dispatch.outcomeUnknown)
        val updated = queued.copy(targets = queued.targets + (delivery.endpoint to dispatch.copy(outcomeUnknown = true)))
        commit(state.copy(events = state.events.map { if (it === queued) updated else it }))
    }

    private fun finishLocked(delivery: PushDelivery, outcome: PushOutcome): AttemptOutcome {
        val queued = queuedFor(delivery) ?: return AttemptOutcome.SKIPPED
        val dispatch = queued.targets.getValue(delivery.endpoint)
        if (outcome == PushOutcome.OUTCOME_UNKNOWN) return AttemptOutcome.FAILED
        if (outcome == PushOutcome.DELIVERED && !dispatch.outcomeUnknown) return AttemptOutcome.FAILED
        val targets = queued.targets.toMutableMap()
        val failures = state.lastFailureByTarget.toMutableMap()
        if (outcome == PushOutcome.NOT_SENT) {
            if (!dispatch.outcomeUnknown) return AttemptOutcome.FAILED
            targets[delivery.endpoint] = dispatch.copy(outcomeUnknown = false)
        } else {
            targets.remove(delivery.endpoint)
            if (outcome != PushOutcome.DELIVERED) {
                failures[delivery.endpoint.remoteTarget.identity] = PushFailure(delivery.event.eventId, outcome)
            }
        }
        val events = replaceTargets(queued, targets)
        commit(state.copy(events = events, lastFailureByTarget = failures, observedAtEpochMs = now()))
        return if (outcome == PushOutcome.DELIVERED) AttemptOutcome.DELIVERED else AttemptOutcome.FAILED
    }

    private fun replaceTargets(queued: QueuedPushEvent, targets: Map<PushEndpoint, PushDispatch>) =
        state.events.mapNotNull {
            if (it !== queued) it else if (targets.isEmpty()) null else queued.copy(targets = targets)
        }

    private fun enqueue(
        kind: PushKind,
        sourceAt: Long,
        sourceIdentity: List<Any?>,
        record: Map<String, Any?>,
        endpoints: Set<PushEndpoint>,
        smsCursor: PushSmsCursor? = null,
        smsMatchedKeywords: Set<String> = emptySet(),
    ): PushCaptureResult {
        maintainLocked()
        val now = now()
        val ttl = state.configuration.retentionHours * PUSH_HOUR_MS
        if (sourceAt > now + 5 * 60_000 || sourceAt <= now - ttl) return PushCaptureResult(PushCaptureStatus.OUT_OF_SCOPE)
        val id = "push_" + Json.sha256(Json.of(listOf(state.installationId, kind.name, sourceIdentity))).removePrefix("sha256:")
        val nextCursor = if (smsCursor != null && (state.smsCursor == null || smsCursor > state.smsCursor!!)) smsCursor else state.smsCursor
        if (id in state.seen) {
            if (nextCursor != state.smsCursor) commit(state.copy(smsCursor = nextCursor))
            return PushCaptureResult(PushCaptureStatus.DUPLICATE, id)
        }
        val stored = record + ("localTime" to pushEventTime(sourceAt))
        val payload = Json.canonical(Json.of(mapOf("kind" to kind.name.lowercase(), "record" to stored)))
        val expiry = minOf(now + ttl, sourceAt + ttl)
        val event = QueuedPushEvent(PushEvent(id, kind, now, expiry, payload), endpoints.associateWith { PushDispatch() },
            smsMatchedKeywords = smsMatchedKeywords.toSet())
        // 正文按用户选择到期。去重哈希留到源事件超出最长采集范围，防止延长期限后重发。
        val seenUntil = sourceAt + MAX_PUSH_RETENTION_HOURS * PUSH_HOUR_MS
        val next = state.copy(events = state.events + event, seen = state.seen + (id to seenUntil), smsCursor = nextCursor)
        if (!hasQueueCapacity(next)) {
            return rejectCapacity(next, event)
        }
        commit(next)
        return PushCaptureResult(PushCaptureStatus.ENQUEUED, id)
    }

    private fun rejectCapacity(next: PushStoredState, event: QueuedPushEvent): PushCaptureResult {
        val id = event.event.eventId
        val rejected = state.copy(capacityRejections = state.capacityRejections + 1)
        val alone = next.copy(events = listOf(event), seen = mapOf(id to next.seen.getValue(id)))
        if (hasQueueCapacity(alone)) {
            // 临时满队等待已有正文出队，不能越过此条短信。
            commit(rejected)
            return PushCaptureResult(PushCaptureStatus.QUEUE_FULL, id)
        }
        val failures = event.targets.keys.associate { it.remoteTarget.identity to PushFailure(id, PushOutcome.TOO_LARGE) }
        // 即使空队也无法容纳，记录逐目标失败后才能推进游标。
        commit(rejected.copy(smsCursor = next.smsCursor, lastFailureByTarget = rejected.lastFailureByTarget + failures))
        return PushCaptureResult(PushCaptureStatus.TOO_LARGE, id)
    }

    private fun maintainLocked() {
        val next = prune(state, now())
        if (next != state) commit(next)
    }

    private fun prune(value: PushStoredState, now: Long): PushStoredState {
        val events = value.events.filter { it.retentionDeadlineEpochMs > now }
        return value.copy(
            observedAtEpochMs = now,
            events = events,
            seen = value.seen.filterValues { it > now },
            lastFailureByTarget = value.lastFailureByTarget.filterValues { failure -> failure.eventId in value.seen || failure.reason == PushOutcome.TOO_LARGE },
            expiredEvents = value.expiredEvents + value.events.size - events.size,
        )
    }

    private fun currentCollectionRevision(kind: PushKind, expected: PushCollectionRevision?): Boolean =
        systemAccess.authorizationRevision(kind)?.let { expected == null || expected == PushCollectionRevision(it, loginEpoch, state.authorizationGeneration) } == true

    private fun permittedRevision(kind: PushKind, expected: Long?): Boolean =
        systemAccess.authorizationRevision(kind)?.let { expected == null || expected == it } == true

    private fun authorized(delivery: PushDelivery, epoch: Long, expectedRevision: Long? = null): Boolean =
        epoch == loginEpoch && deliveryRouteCurrent(delivery, expectedRevision) &&
            queuedFor(delivery)?.let { it.retentionDeadlineEpochMs > now() && state.configuration.permitsQueued(it) } == true

    private fun deliveryRouteCurrent(delivery: PushDelivery, expectedRevision: Long?): Boolean {
        val revision = routeRevision(delivery.endpoint, delivery.event.kind) ?: return false
        return now() < delivery.event.expiresAtEpochMs && (expectedRevision == null || revision == expectedRevision)
    }

    private fun queuedFor(delivery: PushDelivery): QueuedPushEvent? =
        state.events.firstOrNull { it.event.eventId == delivery.event.eventId && it.targets[delivery.endpoint]?.requestId == delivery.requestId }

    private fun now() = journal.now()
    private fun commit(next: PushStoredState) = journal.commit(next)

    private fun commitConfiguration(next: PushStoredState, configurationChanged: Boolean) {
        if (configurationChanged) {
            journal.commitConfiguration(next)
        } else {
            checkHealthy()
            commit(next)
        }
    }

    private fun snapshotLocked() = PushSnapshot(
        state.configuration.frozen(), state.revision, loggedIn, state.events.size,
        state.events.sumOf { it.targets.size }, encodedSize(state), state.expiredEvents,
        state.revokedDeliveries, state.capacityRejections,
        state.events.sumOf { queued -> queued.targets.values.count { it.outcomeUnknown } },
        state.lastFailureByTarget.toMap(),
    )

    private fun deliveryResult(attempted: Int, delivered: Int, failures: Int, paused: Boolean) =
        PushDeliveryResult(attempted, delivered, state.events.sumOf { it.targets.size }, failures, paused)

    private fun cancel(attempts: List<ActiveAttempt>) {
        attempts.forEach { it.job.cancel() }
    }

    private fun wakeWork() {
        onWorkAvailable?.let { schedulingFailed = pushCallbackFailed("PUSH_WORK_CALLBACK", it) }
    }

    private fun checkHealthy() = journal.checkHealthy()
    private data class ActiveAttempt(val delivery: PushDelivery, val loginEpoch: Long, val readAuthorizationRevision: Long, val job: Job)
    private enum class AttemptOutcome { SKIPPED, DELIVERED, FAILED }
}
