package com.openandroidintelligence.mobile.push

import com.openandroidintelligence.control.remote.ControlOperation
import com.openandroidintelligence.control.remote.RemoteControlPrincipal
import com.openandroidintelligence.kernel.NativePushDeliveryPolicy
import java.security.MessageDigest

/** 持久化投递栅栏，并在同一加密账本中绑定收件授权和 ACK。 */
internal class RemotePushLedger(
    private val journal: PushStateJournal,
    private val routeRevision: (PushEndpoint, PushKind) -> Long?,
) {
    private val state get() = journal.state
    private fun now() = journal.now()
    private fun commit(next: PushStoredState) = journal.commit(next)

    /** 队列和原投递编号一次落盘。已有编号但回执缺失时保留队列等待到期。 */
    fun prepare(delivery: PushDelivery, stillAuthorized: () -> Boolean): RemotePushReceiptRecord = synchronized(journal.lock) {
        journal.checkHealthy()
        check(stillAuthorized()) { "PUSH_AUTHORIZATION_CHANGED" }
        val queued = state.events.first { it.event.eventId == delivery.event.eventId }
        val existing = queued.targets[delivery.endpoint]
        if (existing != null) {
            return@synchronized checkNotNull(state.remoteReceipts[existing]) { "PUSH_DELIVERY_NOT_FOUND" }
        }
        val record = delivery.newRemotePushReceipt()
        val events = state.events.map {
            if (it != queued) it else it.copy(targets = it.targets + (record.endpoint to record.deliveryId))
        }
        commit(state.copy(events = events, remoteReceipts = state.remoteReceipts + (record.deliveryId to record)))
        record
    }

    /** 成功持久化后才允许调用发送端。进程中断后该状态只查回执。 */
    fun beginDispatch(deliveryId: String, stillAuthorized: () -> Boolean): Boolean = synchronized(journal.lock) {
        journal.checkHealthy()
        val record = receipt(deliveryId) ?: return@synchronized false
        if (!record.canDispatch || !stillAuthorized()) return@synchronized false
        saveDispatch(record, RemotePushDispatchState.DISPATCHED)
        true
    }

    fun finishDispatch(deliveryId: String, result: RemotePushDispatchState) = synchronized(journal.lock) {
        journal.checkHealthy()
        val record = receipt(deliveryId) ?: return@synchronized
        if (!record.consumed && record.dispatchState == RemotePushDispatchState.DISPATCHED) saveDispatch(record, result)
    }

    private fun saveDispatch(record: RemotePushReceiptRecord, result: RemotePushDispatchState) {
        commit(state.copy(remoteReceipts = state.remoteReceipts + (record.deliveryId to record.copy(dispatchState = result))))
    }

    fun receipt(deliveryId: String): RemotePushReceiptRecord? = synchronized(journal.lock) {
        journal.checkHealthy()
        state.remoteReceipts[deliveryId]?.takeIf { it.expiresAt > now() }
    }

    /** 消费移除了队列行，仍需检查原目标、期限和收件授权。 */
    fun consumedReceiptCurrent(delivery: PushDelivery, deliveryId: String, expectedRevision: Long? = null): Boolean =
        synchronized(journal.lock) {
            val revision = routeRevision(delivery.endpoint, delivery.event.kind)
            revision != null && (expectedRevision == null || expectedRevision == revision) &&
                state.remoteReceipts[deliveryId]?.let { it.expiresAt > now() && it.isConsumedFor(delivery) } == true &&
                state.remoteRecipients[delivery.endpoint]?.let { it.active && it.configurationDigest == authorizationDigest() } == true
        }

    fun revoke(revocation: PushRevocation) = synchronized(journal.lock) {
        journal.checkHealthy()
        check(state.events.none { it.event.eventId in revocation.eventIds && revocation.endpoint in it.targets }) { "PUSH_REVOCATION_NOT_COMMITTED" }
        val remaining = state.remoteReceipts.filterValues { it.endpoint != revocation.endpoint || it.eventId !in revocation.eventIds }
        if (remaining != state.remoteReceipts) commit(state.copy(remoteReceipts = remaining))
    }

    /** 入队、固定收件人或 ACK 都不会改变授权摘要。 */
    private fun authorizationDigest(): String {
        val bytes = PushStateCodec.encodeAuthorization(state)
        return try {
            "sha256:" + MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        } finally { bytes.fill(0) }
    }

    /** 无授权时只生成本机确认上下文；公开引用或同账号来访不会写入收件绑定。 */
    internal fun recipientApproval(operation: ControlOperation.Delivery,reader: RemoteControlPrincipal): RemotePushRecipientApproval? = synchronized(journal.lock) {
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
    internal fun approveRemoteRecipient(approval: RemotePushRecipientApproval,requireCurrent: () -> Unit) = synchronized(journal.lock) {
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

    /** 读取只绑定原事件的实际收件主体，不等同消费。 */
    internal fun readRemoteDelivery(deliveryId: String,eventId: String,payloadDigest: String,reader: RemoteControlPrincipal,
        requireCurrent: () -> Unit = {}): String = synchronized(journal.lock) {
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
        requireCurrent: () -> Unit = {}): RemotePushReceiptRecord = synchronized(journal.lock) {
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
        expected: NativePushDeliveryPolicy) = synchronized(journal.lock) {
        val receipt = requireRemoteRecipient(operation.deliveryId, operation.eventId, operation.payloadDigest, reader)
        check(receipt.readerKey == reader.storageKey && (operation.acknowledge || !receipt.consumed)) { "PUSH_DELIVERY_CONTENT_UNAVAILABLE" }
        val revision = requireRemoteEnabled(receipt)
        check(policyForRevision(revision) == expected) { "PUSH_AUTHORIZATION_CHANGED" }
    }

    internal fun remoteDeliveryEnabled(operation: ControlOperation.Delivery, reader: RemoteControlPrincipal): Boolean = synchronized(journal.lock) {
        remoteDeliveryRevision(operation, reader) != null
    }

    internal fun remoteDeliveryPolicy(operation: ControlOperation.Delivery, reader: RemoteControlPrincipal): NativePushDeliveryPolicy = synchronized(journal.lock) {
        val revision = remoteDeliveryRevision(operation, reader) ?: return@synchronized NativePushDeliveryPolicy("unavailable", false)
        policyForRevision(revision)
    }

    private fun policyForRevision(revision: Long) = NativePushDeliveryPolicy("${authorizationDigest()}:$revision", true)

    private fun remoteDeliveryRevision(operation: ControlOperation.Delivery, reader: RemoteControlPrincipal): Long? = runCatching {
        requireRemoteEnabled(verifyRemoteReceipt(operation.deliveryId, operation.eventId, operation.payloadDigest, reader))
    }.getOrNull()

    private fun requireRemoteRecipient(id: String,eventId: String,digest: String,reader: RemoteControlPrincipal): RemotePushReceiptRecord {
        val receipt=verifyRemoteReceipt(id,eventId,digest,reader)
        val binding=state.remoteRecipients[receipt.endpoint]
        check(binding != null && binding.active && binding.principalKey == reader.storageKey && binding.configurationDigest == authorizationDigest()) { "PUSH_RECIPIENT_CONFIRMATION_REQUIRED" }
        return receipt
    }

    private fun requireRemoteEnabled(receipt: RemotePushReceiptRecord): Long {
        val revision = checkNotNull(routeRevision(receipt.endpoint, receipt.kind)) { "PUSH_AUTHORIZATION_CHANGED" }
        if (!receipt.consumed) {
            val queued = state.events.firstOrNull {
                it.event.eventId == receipt.eventId && it.targets[receipt.endpoint] == receipt.deliveryId
            }
            check(queued != null && queued.retentionDeadlineEpochMs > now() && state.configuration.permitsQueued(queued)) { "PUSH_DELIVERY_REVOKED" }
        }
        return revision
    }

    private fun verifyRemoteReceipt(id: String,eventId: String,digest: String,reader: RemoteControlPrincipal): RemotePushReceiptRecord {
        journal.checkHealthy()
        val receipt=state.remoteReceipts[id] ?: error("PUSH_DELIVERY_NOT_FOUND")
        val target = receipt.endpoint.remoteTarget
        check(!receipt.dispatchState.canDispatch) { "PUSH_DELIVERY_NOT_DISPATCHED" }
        check(receipt.eventId == eventId && receipt.payloadDigest == digest && receipt.expiresAt > now() &&
            reader.origin.value == target.origin && reader.accountId == target.accountId && reader.hostDeviceId == target.phoneHostDeviceId &&
            reader.hostKeyFingerprint == target.phoneHostKeyFingerprint) { "PUSH_RECEIPT_SCOPE_MISMATCH" }
        return receipt
    }
}
