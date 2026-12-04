package com.openandroidintelligence.mobile.push

import com.openandroidintelligence.gateway.schema.Json
import com.openandroidintelligence.control.remote.ControlOperation
import com.openandroidintelligence.control.remote.RemoteControlPrincipal
import com.openandroidintelligence.kernel.NativePushDeliveryPolicy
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
    private val store: EncryptedPushStateStore,
    private val systemAccess: PushSystemAccess,
    private val clock: PushClock = SystemPushClock,
    private val attemptTimeoutMs: Long = 30_000,
) {
    private val lock = Any()
    private val drainLock = Mutex()
    private val connectionDrainLocks = java.util.concurrent.ConcurrentHashMap<Pair<String, String>, Mutex>()
    private var state = store.load()
    private var loggedIn = false
    private var loginEpoch = 0L
    private var remoteAccount: Triple<String,String,Long>? = null
    private var remoteOnly = false
    private var healthy = true
    private val startedElapsed = clock.elapsedMs()
    private val startedEpoch = maxOf(clock.epochMs(), state.observedAtEpochMs)
    private val active = mutableSetOf<ActiveAttempt>()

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
            // Keep the original event deadline on a clock rollback. A restart is not
            // revocation or proof of expiry; the persisted anchor and monotonic runtime
            // clock keep advancing without inventing a replacement retention deadline.
            maintainLocked()
        }
    }

    fun snapshot(): PushSnapshot = synchronized(lock) {
        checkHealthy()
        snapshotLocked()
    }

    /** 仅配置与白名单参与授权摘要，入队、固定reader或ACK清理不会伪装成用户撤销。 */
    private fun authorizationDigest(): String {
        val bytes = PushStateCodec.encodeAuthorization(state)
        return try { "sha256:"+java.security.MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) } }
        finally { bytes.fill(0) }
    }

    fun configure(configuration: PushConfiguration, expectedConfiguration: PushConfiguration? = null): PushSnapshot {
        val cancellations: List<ActiveAttempt>
        val notifyCleanup: Boolean
        val snapshot: PushSnapshot
        synchronized(lock) {
            checkHealthy()
            check(expectedConfiguration == null || expectedConfiguration == state.configuration) { "PUSH_CONFIGURATION_CHANGED" }
            val nextConfig = configuration.frozen()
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
                remoteRecipients = if (nextConfig == state.configuration) state.remoteRecipients else emptyMap(),
                authorizationGeneration = if (nextConfig == state.configuration) state.authorizationGeneration else nextAuthorizationGeneration())
            next = prune(next, now)
            // Never silently evict unacknowledged data to save a smaller capacity setting.
            require(next.events.size <= nextConfig.maxEvents && queueBudgetSize(next) <= nextConfig.maxQueueBytes) {
                "PUSH_CAPACITY_BELOW_CURRENT_USAGE"
            }
            if (next != state) commit(next)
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

    /** Call on every authentication/session ownership change, including a true -> true switch. */
    fun onLoginStateChanged(hasLoggedInAccount: Boolean) {
        val cancellations = synchronized(lock) {
            loggedIn = hasLoggedInAccount
            loginEpoch += 1
            val attempts = active.toList()
            maintainLocked()
            attempts
        }
        cancel(cancellations)
        if (hasLoggedInAccount) wakeWork()
    }

    internal fun onInstallationPolicyChanged() {
        val stale = synchronized(lock) { active.filterNot { permittedRevision(it.delivery.event.kind, it.readAuthorizationRevision) } }
        cancel(stale)
        wakeWork()
    }

    /** Remote 单活动账号的持久代次变化会取消旧尝试，但不改投已经入队的目标。 */
    fun onRemoteAccountChanged(origin: String?, accountId: String?, epoch: Long?) {
        val next=if (origin != null && accountId != null && epoch != null) Triple(origin,accountId,epoch) else null
        synchronized(lock) {
            if (remoteOnly && remoteAccount == next) return
            val changed=remoteOnly
            remoteOnly=true;remoteAccount=next
            val remaining=state.remoteRecipients.filterKeys { endpoint -> endpoint.remoteTarget?.let {
                next == Triple(it.origin,it.accountId,it.accountEpoch)
            } == true }
            if (changed || remaining != state.remoteRecipients) commit(state.copy(remoteRecipients=if (changed) emptyMap() else remaining,authorizationGeneration=if (changed) nextAuthorizationGeneration() else state.authorizationGeneration))
        }
        onLoginStateChanged(next != null)
    }

    private fun accountPermits(endpoint: PushEndpoint): Boolean = !remoteOnly || endpoint.remoteTarget?.let {
        remoteAccount == Triple(it.origin,it.accountId,it.accountEpoch)
    } == true

    fun isCollectionAllowed(kind: PushKind): Boolean = collectionRevision(kind) != null

    internal fun collectionRevision(kind: PushKind, packageName: String? = null): PushCollectionRevision? = synchronized(lock) {
        if (!healthy || !loggedIn || !state.configuration.allowsCollection(kind, packageName, ::accountPermits)) return@synchronized null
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

    /** 在主动通知前原子保存防重栅栏；崩溃后只等待原事件的ACK，不能重发prompt。 */
    internal fun prepareRemoteDelivery(delivery: PushDelivery): RemotePushDispatch = synchronized(lock) {
        checkHealthy()
        check(delivery.endpoint.remoteTarget != null && authorized(delivery,loginEpoch)) { "PUSH_AUTHORIZATION_CHANGED" }
        state.remoteReceipts.values.firstOrNull { it.endpoint == delivery.endpoint && it.eventId == delivery.event.eventId }?.let {
            return@synchronized RemotePushDispatch(it,false)
        }
        val id="delivery_"+java.util.UUID.randomUUID().toString().replace("-","")
        val record=RemotePushReceiptRecord(id,delivery.endpoint,delivery.event.eventId,Json.sha256(Json.parse(delivery.event.payloadJson)),
            delivery.event.expiresAtEpochMs,kind=delivery.event.kind)
        val events=state.events.map { queued -> if (queued.event.eventId != record.eventId) queued
            else queued.copy(targets=queued.targets+(delivery.endpoint to id)) }
        commit(state.copy(events=events,remoteReceipts=state.remoteReceipts+(id to record)))
        RemotePushDispatch(record,true)
    }

    internal fun remoteReceipt(deliveryId: String): RemotePushReceiptRecord? = synchronized(lock) {
        checkHealthy();state.remoteReceipts[deliveryId]?.takeIf { it.expiresAt > now() }
    }

    /** 消费已移除队列行，但回执交付仍须服从当前账号、系统权限、范围与目标白名单。 */
    internal fun consumedReceiptCurrent(delivery: PushDelivery,deliveryId: String,expectedRevision: Long? = null): Boolean = synchronized(lock) {
        deliveryRouteCurrent(delivery, expectedRevision) && hasActiveRecipient(delivery.endpoint) &&
            state.remoteReceipts[deliveryId]?.isConsumedFor(delivery) == true
    }

    internal fun remoteDispatchState(deliveryId: String,next: String) = synchronized(lock) {
        checkHealthy()
        require(next in setOf("dispatched","accepted","outcome_unknown"))
        val receipt=state.remoteReceipts[deliveryId] ?: error("PUSH_DELIVERY_NOT_FOUND")
        if (!receipt.consumed) commit(state.copy(remoteReceipts=state.remoteReceipts+(deliveryId to receipt.copy(dispatchState=next))))
    }

    internal fun revokeRemoteReceipts(revocation: PushRevocation) = synchronized(lock) {
        checkHealthy()
        check(state.events.none { it.event.eventId in revocation.eventIds && revocation.endpoint in it.targets }) { "PUSH_REVOCATION_NOT_COMMITTED" }
        val remaining=state.remoteReceipts.filterValues { it.endpoint != revocation.endpoint || it.eventId !in revocation.eventIds }
        if (remaining != state.remoteReceipts) commit(state.copy(remoteReceipts=remaining))
    }

    /** 无授权时只生成本机确认上下文；公开引用或同账号来访不会写入收件绑定。 */
    internal fun recipientApproval(operation: ControlOperation.Delivery,reader: RemoteControlPrincipal): RemotePushRecipientApproval? = synchronized(lock) {
        val receipt=verifyRemoteReceipt(operation.deliveryId,operation.eventId,operation.payloadDigest,reader)
        val revision = requireRemoteEnabled(receipt)
        val existing=state.remoteRecipients[receipt.endpoint]
        if (existing?.active == true) {
            check(existing.principalKey == reader.storageKey && existing.configurationDigest == authorizationDigest()) { "PUSH_RECIPIENT_MISMATCH" }
            return@synchronized null
        }
        check(!operation.acknowledge && !receipt.consumed) { "PUSH_RECIPIENT_CONFIRMATION_REQUIRED" }
        RemotePushRecipientApproval(receipt.deliveryId,receipt.eventId,receipt.payloadDigest,receipt.endpoint,reader,authorizationDigest(),revision)
    }

    /** pending不授信；authority复核后的active提交是本机批准的线性化点。 */
    internal fun approveRemoteRecipient(approval: RemotePushRecipientApproval,requireCurrent: () -> Unit) = synchronized(lock) {
        requireCurrent()
        check(authorizationDigest() == approval.configurationDigest) { "PUSH_AUTHORIZATION_CHANGED" }
        val receipt=verifyRemoteReceipt(approval.deliveryId,approval.eventId,approval.payloadDigest,approval.reader)
        check(receipt.endpoint == approval.endpoint && !receipt.consumed) { "PUSH_RECEIPT_SCOPE_MISMATCH" }
        check(requireRemoteEnabled(receipt) == approval.readAuthorizationRevision) { "PUSH_AUTHORIZATION_CHANGED" }
        val binding=RemotePushRecipientBinding(approval.reader.storageKey,approval.configurationDigest)
        val old=state.remoteRecipients[approval.endpoint]
        check(old?.active != true || old == binding) { "PUSH_RECIPIENT_MISMATCH" }
        if (old == binding) return@synchronized
        // 先持久化不授信的候选。崩溃或后续复核失败时无需依赖回滚写入恢复安全。
        commit(state.copy(remoteRecipients=state.remoteRecipients+(approval.endpoint to binding.copy(active=false))))
        requireCurrent()
        check(authorizationDigest() == approval.configurationDigest) { "PUSH_AUTHORIZATION_CHANGED" }
        check(requireRemoteEnabled(receipt) == approval.readAuthorizationRevision) { "PUSH_AUTHORIZATION_CHANGED" }
        // 同锁串行于本机撤销和账号/配置代次变更。此提交成功即批准完成；
        // 此后的外部断连由每次调用的current门禁拒绝，不对成功许可做后验回滚。
        commit(state.copy(remoteRecipients=state.remoteRecipients+(approval.endpoint to binding)))
    }

    internal fun revokeRemoteRecipients() = synchronized(lock) {
        checkHealthy()
        commit(state.copy(remoteRecipients=emptyMap(),authorizationGeneration=nextAuthorizationGeneration()))
    }

    /** 身份失效只撤销收件许可，原目标配置、事件和未ACK回执保持原归属。 */
    internal fun invalidateRemoteRecipients(targetCurrent: (RemotePushTarget) -> Boolean) = synchronized(lock) {
        checkHealthy()
        val remaining=state.remoteRecipients.filterKeys { it.remoteTarget?.let(targetCurrent) == true }
        if (remaining != state.remoteRecipients) commit(state.copy(remoteRecipients=emptyMap(),authorizationGeneration=nextAuthorizationGeneration()))
    }

    /** 读取只绑定原事件的实际收件主体，不等同消费。 */
    internal fun readRemoteDelivery(deliveryId: String,eventId: String,payloadDigest: String,reader: RemoteControlPrincipal,
        requireCurrent: () -> Unit = {}): String = synchronized(lock) {
        requireCurrent()
        val receipt=requireRemoteRecipient(deliveryId,eventId,payloadDigest,reader)
        val revision = requireRemoteEnabled(receipt)
        check(!receipt.consumed) { "PUSH_ALREADY_CONSUMED" }
        val queued=state.events.firstOrNull { it.event.eventId == eventId && receipt.endpoint in it.targets } ?: error("PUSH_DELIVERY_REVOKED")
        check(receipt.readerKey == null || receipt.readerKey == reader.storageKey) { "PUSH_RECEIPT_READER_MISMATCH" }
        if (receipt.readerKey == null) commit(state.copy(remoteReceipts=state.remoteReceipts+(deliveryId to receipt.copy(readerKey=reader.storageKey))))
        requireCurrent()
        check(requireRemoteEnabled(receipt) == revision) { "PUSH_AUTHORIZATION_CHANGED" }
        queued.event.payloadJson
    }

    /** ACK与删除唯一正文在同一个加密状态提交中完成；重复ACK只返回原消费状态。 */
    internal fun acknowledgeRemoteDelivery(deliveryId: String,eventId: String,payloadDigest: String,reader: RemoteControlPrincipal,
        requireCurrent: () -> Unit = {}): RemotePushReceiptRecord = synchronized(lock) {
        requireCurrent()
        val receipt=requireRemoteRecipient(deliveryId,eventId,payloadDigest,reader)
        val revision = requireRemoteEnabled(receipt)
        check(receipt.readerKey == reader.storageKey) { "PUSH_RECEIPT_READER_MISMATCH" }
        if (receipt.consumed) return@synchronized receipt
        val events=state.events.mapNotNull { row ->
            if (row.event.eventId != eventId) row else (row.targets-receipt.endpoint).takeIf { it.isNotEmpty() }?.let { row.copy(targets=it) }
        }
        val consumed=receipt.copy(consumed=true)
        commit(state.copy(events=events,remoteReceipts=state.remoteReceipts+(deliveryId to consumed)))
        requireCurrent()
        check(requireRemoteEnabled(consumed) == revision) { "PUSH_AUTHORIZATION_CHANGED" }
        consumed
    }

    /** 缓冲历史、流和产物出队时复核，不通过再次读取来制造隐含授权或重复副作用。 */
    internal fun requireRemoteDeliveryContent(operation: ControlOperation.Delivery, reader: RemoteControlPrincipal,
        expected: NativePushDeliveryPolicy) = synchronized(lock) {
        val receipt = requireRemoteRecipient(operation.deliveryId, operation.eventId, operation.payloadDigest, reader)
        check(receipt.readerKey == reader.storageKey && (operation.acknowledge || !receipt.consumed)) { "PUSH_DELIVERY_CONTENT_UNAVAILABLE" }
        val revision = requireRemoteEnabled(receipt)
        check(policyForRevision(revision) == expected) { "PUSH_AUTHORIZATION_CHANGED" }
    }

    internal fun remoteDeliveryEnabled(operation: ControlOperation.Delivery, reader: RemoteControlPrincipal): Boolean = synchronized(lock) {
        remoteDeliveryRevision(operation, reader) != null
    }

    internal fun remoteDeliveryPolicy(operation: ControlOperation.Delivery, reader: RemoteControlPrincipal): NativePushDeliveryPolicy = synchronized(lock) {
        val revision = remoteDeliveryRevision(operation, reader) ?: return@synchronized NativePushDeliveryPolicy("unavailable", false)
        policyForRevision(revision)
    }

    private fun policyForRevision(revision: Long) = NativePushDeliveryPolicy("${authorizationDigest()}:$revision", true)

    private fun remoteDeliveryRevision(operation: ControlOperation.Delivery, reader: RemoteControlPrincipal): Long? = runCatching {
        requireRemoteEnabled(verifyRemoteReceipt(operation.deliveryId, operation.eventId, operation.payloadDigest, reader))
    }.getOrNull()

    private fun nextAuthorizationGeneration(): Long {
        check(state.authorizationGeneration < Long.MAX_VALUE) { "PUSH_AUTHORIZATION_GENERATION_EXHAUSTED" }
        return state.authorizationGeneration+1
    }

    private fun requireRemoteRecipient(id: String,eventId: String,digest: String,reader: RemoteControlPrincipal): RemotePushReceiptRecord {
        val receipt=verifyRemoteReceipt(id,eventId,digest,reader)
        val binding=state.remoteRecipients[receipt.endpoint]
        check(binding != null && binding.active && binding.principalKey == reader.storageKey && binding.configurationDigest == authorizationDigest()) { "PUSH_RECIPIENT_CONFIRMATION_REQUIRED" }
        return receipt
    }

    private fun requireRemoteEnabled(receipt: RemotePushReceiptRecord): Long {
        val kind = checkNotNull(receipt.kind)
        check(loggedIn && accountPermits(receipt.endpoint) && receipt.endpoint in state.configuration.endpointsFor(kind)) { "PUSH_AUTHORIZATION_CHANGED" }
        if (!receipt.consumed) {
            val queued = state.events.firstOrNull { it.event.eventId == receipt.eventId && receipt.endpoint in it.targets }
            check(queued != null && queued.retentionDeadlineEpochMs > now() && state.configuration.permitsQueued(queued)) { "PUSH_DELIVERY_REVOKED" }
        }
        return checkNotNull(systemAccess.authorizationRevision(kind)) { "PUSH_AUTHORIZATION_CHANGED" }
    }

    private fun verifyRemoteReceipt(id: String,eventId: String,digest: String,reader: RemoteControlPrincipal): RemotePushReceiptRecord {
        checkHealthy()
        val receipt=state.remoteReceipts[id] ?: error("PUSH_DELIVERY_NOT_FOUND")
        val target=receipt.endpoint.remoteTarget ?: error("PUSH_REMOTE_TARGET_REQUIRED")
        check(receipt.eventId == eventId && receipt.payloadDigest == digest && receipt.expiresAt > now() && accountPermits(receipt.endpoint) &&
            reader.origin.value == target.origin && reader.accountId == target.accountId && reader.hostDeviceId == target.phoneHostDeviceId &&
            reader.hostKeyFingerprint == target.phoneHostKeyFingerprint) { "PUSH_RECEIPT_SCOPE_MISMATCH" }
        return receipt
    }


    /** One bounded drain, with no internal polling loop or implicit authentication fallback. */
    suspend fun deliver(
        transport: PushTransport,
        maxDeliveries: Int = 64,
        endpointAvailable: (PushEndpoint) -> Boolean = { true },
        connectionScope: Pair<String, String>? = null,
    ): PushDeliveryResult = (connectionScope?.let {
        connectionDrainLocks.computeIfAbsent(it) { Mutex() }
    } ?: drainLock).withLock {
        require(maxDeliveries in 1..512)
        val candidates = deliveryCandidates(maxDeliveries, endpointAvailable, connectionScope)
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

    private fun deliveryCandidates(
        limit: Int,
        endpointAvailable: (PushEndpoint) -> Boolean,
        connectionScope: Pair<String, String>?,
    ): List<PushDelivery> = synchronized(lock) {
        checkHealthy()
        maintainLocked()
        if (!loggedIn) return@synchronized emptyList()
        val allowedKinds = PushKind.entries.filter { permittedRevision(it, null) }.toSet()
        state.events.asSequence().filter { it.event.kind in allowedKinds }
            .flatMap { queued -> queued.targets.keys.asSequence().map { PushDelivery(queued.event, it) } }
            .filter { accountPermits(it.endpoint) && it.endpoint.inScope(connectionScope) && endpointAvailable(it.endpoint) }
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
        when (transport.verifyEndpoint(delivery.endpoint)) {
            // Remote discovery describes reachability, not the user's local policy. Even a
            // replaced generation keeps its exact queued targets until user removal or expiry.
            EndpointVerification.UNAVAILABLE, EndpointVerification.REVOKED -> return AttemptOutcome.RETRY
            EndpointVerification.VALID -> Unit
        }
        val stillAuthorized = { synchronized(lock) { authorized(delivery, epoch, revision) } }
        if (!stillAuthorized()) return AttemptOutcome.SKIPPED
        val pendingId = synchronized(lock) { queuedFor(delivery)?.targets?.get(delivery.endpoint) }
        val receipt = if (pendingId == null) transport.send(delivery, stillAuthorized)
            else transport.poll(delivery, pendingId, stillAuthorized)
        if (!receipt.matches(delivery, pendingId)) return AttemptOutcome.RETRY
        return synchronized(lock) { applyReceipt(delivery, receipt, epoch, revision) }
    }

    private fun applyReceipt(delivery: PushDelivery, receipt: PushReceipt, epoch: Long, revision: Long): AttemptOutcome {
        // 接收者可能在会话通知返回之前完成 ACK，正文在此前已经原子清理。
        if (receipt.state == PushReceiptState.CONSUMED && epoch == loginEpoch &&
            consumedReceiptCurrent(delivery, receipt.deliveryId, revision)) return AttemptOutcome.ACKNOWLEDGED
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
            PushReceiptState.MISSING -> {
                targets[delivery.endpoint] = null
                AttemptOutcome.RETRY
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
        if (next.events.size > state.configuration.maxEvents || next.seen.size > MAX_PUSH_SEEN_EVENTS ||
            queueBudgetSize(next) > state.configuration.maxQueueBytes || !hasRevocationCapacity(next)
        ) {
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

    private fun deliveryRouteCurrent(delivery: PushDelivery, expectedRevision: Long?): Boolean =
        healthy && loggedIn && accountPermits(delivery.endpoint) && permittedRevision(delivery.event.kind, expectedRevision) &&
            now() < delivery.event.expiresAtEpochMs && delivery.endpoint in state.configuration.endpointsFor(delivery.event.kind)

    private fun hasActiveRecipient(endpoint: PushEndpoint): Boolean =
        state.remoteRecipients[endpoint]?.let { it.active && it.configurationDigest == authorizationDigest() } == true

    private fun queuedFor(delivery: PushDelivery): QueuedPushEvent? =
        state.events.firstOrNull { it.event.eventId == delivery.event.eventId && delivery.endpoint in it.targets }

    private fun now() = maxOf(clock.epochMs(), state.observedAtEpochMs,
        startedEpoch + (clock.elapsedMs() - startedElapsed).coerceAtLeast(0))

    private fun commit(next: PushStoredState) {
        try { state = store.save(state.revision, next) } catch (failure: Exception) {
            healthy = false
            loggedIn = false
            cancel(active.toList())
            throw failure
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
        val notify = onRevocationAvailable ?: return
        try { notify(); revocationCallbackFailed = false } catch (_: Exception) { revocationCallbackFailed = true }
    }

    private fun wakeWork() {
        val wake = onWorkAvailable ?: return
        try { wake(); schedulingFailed = false } catch (_: Exception) { schedulingFailed = true }
    }

    private fun checkHealthy() { if (!healthy) throw PushStateUnavailable() }
    private data class ActiveAttempt(val delivery: PushDelivery, val loginEpoch: Long, val readAuthorizationRevision: Long, val job: Job)
    private enum class AttemptOutcome { SKIPPED, ACCEPTED, ACKNOWLEDGED, RETRY }
}
