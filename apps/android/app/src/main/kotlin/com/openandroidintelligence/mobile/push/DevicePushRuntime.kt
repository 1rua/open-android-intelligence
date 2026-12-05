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
    internal val remoteLedger = RemotePushLedger(journal, ::routeRevision)

    /** Process-local hook: composition enqueues unique Android system work, never starts a poll loop. */
    @Volatile var onWorkAvailable: (() -> Unit)? = null
    /** Cleanup metadata is already durable when this lock-free callback fires. */
    @Volatile var onRevocationAvailable: (() -> Unit)? = null
    @Volatile var revocationCallbackFailed: Boolean = false
        private set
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
        val notifyCleanup: Boolean
        val snapshot: PushSnapshot
        synchronized(lock) {
            journal.checkConfigurationAvailable()
            check(expectedConfiguration == null || expectedConfiguration == state.configuration) { "PUSH_CONFIGURATION_CHANGED" }
            val nextConfig = configuration.frozen()
            val configurationChanged = nextConfig != state.configuration
            val now = now()
            val remoteRevocations = mutableListOf<Pair<PushEndpoint, String>>()
            var revoked = 0L
            val events = state.events.mapNotNull { queued ->
                val allowed = nextConfig.permitsQueued(queued)
                val endpoints = nextConfig.endpointsFor(queued.event.kind)
                val targets = queued.targets.filterKeys { allowed && it in endpoints }
                remoteRevocations += (queued.targets.keys - targets.keys).map { it to queued.event.eventId }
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
                smsCursor = state.smsCursor,
                revocations = mergeRevocations(state.revocations, remoteRevocations),
                remoteRecipients = if (configurationChanged) emptyMap() else state.remoteRecipients,
                authorizationGeneration = if (configurationChanged) nextAuthorizationGeneration() else state.authorizationGeneration)
            next = prune(next, now)
            // Never silently evict unacknowledged data to save a smaller capacity setting.
            require(next.events.size <= nextConfig.maxEvents && queueBudgetSize(next) <= nextConfig.maxQueueBytes) {
                "PUSH_CAPACITY_BELOW_CURRENT_USAGE"
            }
            if (next != state) commitConfiguration(next, configurationChanged)
            cancellations = active.filter { !authorized(it.delivery, it.loginEpoch, it.readAuthorizationRevision) }
            snapshot = snapshotLocked()
            notifyCleanup = state.revocations.isNotEmpty()
        }
        cancel(cancellations)
        if (notifyCleanup) notifyRevocations()
        wakeWork()
        return snapshot
    }

    /** Bounded HTTP batches; available even with no events, no enabled push, or no login. */
    fun pendingRevocations(): List<PushRevocation> = synchronized(lock) {
        checkHealthy()
        state.revocations.flatMap { (endpoint, ids) ->
            ids.toList().chunked(MAX_PUSH_REVOCATION_BATCH).map { PushRevocation(endpoint, it.toSet()) }
        }
    }

    /** Call only after the authenticated Core confirms this exact batch. Concurrent additions stay pending. */
    fun acknowledgeRevocation(revocation: PushRevocation): Boolean = synchronized(lock) {
        checkHealthy()
        val batch = revocation.frozen()
        val current = state.revocations[batch.endpoint] ?: return@synchronized false
        val remaining = current - batch.eventIds
        if (remaining.size == current.size) return@synchronized false
        val next = state.revocations.toMutableMap()
        if (remaining.isEmpty()) next.remove(batch.endpoint) else next[batch.endpoint] = remaining
        commit(state.copy(revocations = next, observedAtEpochMs = now()))
        true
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
            val changed = remoteAccount != null
            remoteAccount = next
            loginEpoch += 1
            val remaining = if (changed) emptyMap() else state.remoteRecipients.filterKeys(::accountPermits)
            if (changed || remaining != state.remoteRecipients) {
                commit(state.copy(remoteRecipients = remaining,
                    authorizationGeneration = if (changed) nextAuthorizationGeneration() else state.authorizationGeneration))
            }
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

    internal fun revokeRemoteRecipients() = synchronized(lock) {
        checkHealthy()
        commit(state.copy(remoteRecipients=emptyMap(),authorizationGeneration=nextAuthorizationGeneration()))
    }

    /** 身份失效只撤销收件许可，原目标配置、事件和未ACK回执保持原归属。 */
    internal fun invalidateRemoteRecipients(targetCurrent: (RemotePushTarget) -> Boolean) = synchronized(lock) {
        checkHealthy()
        val remaining = state.remoteRecipients.filterKeys { targetCurrent(it.remoteTarget) }
        if (remaining != state.remoteRecipients) commit(state.copy(remoteRecipients=emptyMap(),authorizationGeneration=nextAuthorizationGeneration()))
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
            deliveryResult(outcomes.size, outcomes.count { it == AttemptOutcome.ACCEPTED },
                outcomes.count { it == AttemptOutcome.ACKNOWLEDGED }, outcomes.count { it == AttemptOutcome.RETRY }, paused = !loggedIn)
        }
    }

    private fun deliveryCandidates(limit: Int): List<PushDelivery> = synchronized(lock) {
        checkHealthy()
        maintainLocked()
        if (!loggedIn) return@synchronized emptyList()
        val allowedKinds = PushKind.entries.filter { permittedRevision(it, null) }.toSet()
        state.events.asSequence().filter { it.event.kind in allowedKinds }
            .flatMap { queued -> queued.targets.keys.asSequence().map { PushDelivery(queued.event, it) } }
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
        return AttemptOutcome.RETRY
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
        val receipt = targets.remove(delivery.endpoint)
        targets[delivery.endpoint] = receipt
        // The codec preserves list/map order. Persist progress before HTTP so retries,
        // unavailable routes and interrupted batches yield without losing any receipt.
        commit(state.copy(
            events = state.events.filter { it.event.eventId != delivery.event.eventId } + queued.copy(targets = targets),
            observedAtEpochMs = now(),
        ))
    }

    private suspend fun attempt(transport: PushTransport, delivery: PushDelivery, epoch: Long, revision: Long): AttemptOutcome {
        // 目标暂时不可达时保留原队列，直至授权撤销或到期。
        if (transport.verifyEndpoint(delivery.endpoint) != EndpointVerification.VALID) return AttemptOutcome.RETRY
        val stillAuthorized = { synchronized(lock) { authorized(delivery, epoch, revision) } }
        if (!stillAuthorized()) return AttemptOutcome.SKIPPED
        val pendingId = synchronized(lock) { queuedFor(delivery)?.targets?.get(delivery.endpoint) }
        val receipt = if (pendingId != null && remoteLedger.receipt(pendingId)?.canDispatch != true) {
            transport.poll(delivery, pendingId, stillAuthorized)
        } else transport.send(delivery, stillAuthorized)
        if (!receipt.matches(delivery, pendingId)) return AttemptOutcome.RETRY
        return synchronized(lock) { applyReceipt(delivery, receipt, epoch, revision) }
    }

    private fun applyReceipt(delivery: PushDelivery, receipt: PushReceipt, epoch: Long, revision: Long): AttemptOutcome {
        // 接收者可能在会话通知返回之前完成 ACK，正文在此前已经原子清理。
        if (receipt.state == PushReceiptState.CONSUMED && epoch == loginEpoch &&
            remoteLedger.consumedReceiptCurrent(delivery, receipt.deliveryId, revision)) return AttemptOutcome.ACKNOWLEDGED
        if (!authorized(delivery, epoch, revision)) return AttemptOutcome.SKIPPED
        return persistReceipt(delivery, receipt)
    }

    private fun persistReceipt(delivery: PushDelivery, receipt: PushReceipt): AttemptOutcome {
        val queued = checkNotNull(queuedFor(delivery))
        val targets = queued.targets.toMutableMap()
        val outcome = when (receipt.state) {
            PushReceiptState.CONSUMED -> {
                targets.remove(delivery.endpoint)
                AttemptOutcome.ACKNOWLEDGED
            }
            PushReceiptState.ACCEPTED -> {
                targets[delivery.endpoint] = receipt.deliveryId
                AttemptOutcome.ACCEPTED
            }
            PushReceiptState.RETRY -> return AttemptOutcome.RETRY
        }
        val events = state.events.mapNotNull {
            if (it != queued) it else targets.takeIf { updated -> updated.isNotEmpty() }?.let { queued.copy(targets = it) }
        }
        commit(state.copy(events = events, observedAtEpochMs = now()))
        return outcome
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
        val payload = Json.canonical(Json.of(mapOf("kind" to kind.name.lowercase(), "record" to record)))
        if (payload.toByteArray().size > MAX_PUSH_EVENT_BYTES) return PushCaptureResult(PushCaptureStatus.TOO_LARGE, id)
        val expiry = minOf(now + ttl, sourceAt + ttl)
        val event = QueuedPushEvent(PushEvent(id, kind, now, expiry, payload), endpoints.associateWith { null },
            smsMatchedKeywords = smsMatchedKeywords.toSet())
        val next = state.copy(events = state.events + event, seen = state.seen + (id to expiry), smsCursor = nextCursor)
        if (!hasQueueCapacity(next)) {
            commit(state.copy(capacityRejections = state.capacityRejections + 1))
            return PushCaptureResult(PushCaptureStatus.QUEUE_FULL, id)
        }
        commit(next)
        return PushCaptureResult(PushCaptureStatus.ENQUEUED, id)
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
            remoteReceipts=value.remoteReceipts.filterValues { it.expiresAt > now },
            expiredEvents = value.expiredEvents + value.events.size - events.size,
            revocations = mergeRevocations(value.revocations, value.events.filter { it.retentionDeadlineEpochMs <= now }.flatMap { queued ->
                queued.targets.keys.map { it to queued.event.eventId }
            }),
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
        state.events.firstOrNull { it.event.eventId == delivery.event.eventId && delivery.endpoint in it.targets }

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
        state.revokedDeliveries, state.capacityRejections, state.revocations.values.sumOf { it.size },
    )

    private fun deliveryResult(attempted: Int, accepted: Int, acknowledged: Int, failures: Int, paused: Boolean) =
        PushDeliveryResult(attempted, accepted, acknowledged, state.events.sumOf { it.targets.size }, failures, paused)

    private fun cancel(attempts: List<ActiveAttempt>) {
        attempts.forEach { it.job.cancel() }
    }

    private fun notifyRevocations() {
        onRevocationAvailable?.let { revocationCallbackFailed = pushCallbackFailed("PUSH_REVOCATION_CALLBACK", it) }
    }

    private fun wakeWork() {
        onWorkAvailable?.let { schedulingFailed = pushCallbackFailed("PUSH_WORK_CALLBACK", it) }
    }

    private fun checkHealthy() = journal.checkHealthy()
    private data class ActiveAttempt(val delivery: PushDelivery, val loginEpoch: Long, val readAuthorizationRevision: Long, val job: Job)
    private enum class AttemptOutcome { SKIPPED, ACCEPTED, ACKNOWLEDGED, RETRY }
}
