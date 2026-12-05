package com.openandroidintelligence.mobile.push

import java.io.IOException
import java.util.logging.Logger
import kotlinx.coroutines.CancellationException

/** 按持久会话身份投递引用，收件状态由本机账本和 ACK 决定。 */
class RemotePushTransport(
    private val runtime: DevicePushRuntime,
    private val withSession: suspend (RemotePushTarget, suspend (RemotePushSession) -> PushReceipt) -> PushReceipt?,
    private val identityCurrent: (RemotePushTarget) -> Boolean,
) : PushTransport {
    override suspend fun verifyEndpoint(endpoint: PushEndpoint): EndpointVerification {
        val target = endpoint.remoteTarget
        // 回执轮询只读本机账本，目标暂时断线也可核对已有回执。
        return if (identityCurrent(target)) EndpointVerification.VALID else EndpointVerification.UNAVAILABLE
    }

    override suspend fun send(delivery: PushDelivery,stillAuthorized: () -> Boolean): PushReceipt {
        val target = delivery.endpoint.remoteTarget
        check(stillAuthorized() && identityCurrent(target)) { "PUSH_AUTHORIZATION_CHANGED" }
        return withSession(target) { session ->
            check(session.target.sameIdentity(target) && session.isCurrent()) { "PUSH_SESSION_UNAVAILABLE" }
            sendReference(delivery, target, session, stillAuthorized)
        } ?: error("PUSH_SESSION_UNAVAILABLE")
    }

    private suspend fun sendReference(
        delivery: PushDelivery,
        target: RemotePushTarget,
        session: RemotePushSession,
        stillAuthorized: () -> Boolean,
    ): PushReceipt {
        fun beforeSend() {
            if (!stillAuthorized() || !session.isCurrent() || !identityCurrent(target)) {
                throw RemotePushNotDispatched("PUSH_AUTHORIZATION_CHANGED")
            }
        }
        val ledger = runtime.remoteLedger
        val receipt = ledger.prepare(delivery, stillAuthorized)
        // 会话历史只接收非秘密引用，取件和确认仍需独立授权。
        val reference = RemotePushReference(target.phoneHostDeviceId, receipt.deliveryId, receipt.eventId,
            receipt.payloadDigest, receipt.expiresAt)
        beforeSend()
        if (ledger.beginDispatch(receipt.deliveryId, stillAuthorized)) {
            dispatchReference(session, reference, ::beforeSend)
        }
        return poll(delivery, receipt.deliveryId, stillAuthorized)
    }

    private suspend fun dispatchReference(session: RemotePushSession, reference: RemotePushReference, beforeSend: () -> Unit) {
        val ledger = runtime.remoteLedger
        val state = try {
            session.notifyReference(reference.deliveryId, reference, beforeSend)
            RemotePushDispatchState.ACCEPTED
        } catch (cancelled: CancellationException) {
            finishCancelledDispatch(reference, cancelled)
        } catch (failure: IllegalStateException) {
            unknownDispatch(failure)
        } catch (failure: IllegalArgumentException) {
            unknownDispatch(failure)
        } catch (failure: IOException) {
            unknownDispatch(failure)
        }
        ledger.finishDispatch(reference.deliveryId, state)
    }

    private fun finishCancelledDispatch(reference: RemotePushReference, cancelled: CancellationException): Nothing {
        val state = if (cancelled.provesReferenceNotSent(reference)) {
            RemotePushDispatchState.NOT_SENT
        } else {
            RemotePushDispatchState.OUTCOME_UNKNOWN
        }
        try {
            runtime.remoteLedger.finishDispatch(reference.deliveryId, state)
        } catch (failure: IOException) {
            cancelled.addSuppressed(failure)
        } catch (failure: IllegalStateException) {
            if (failure !== cancelled) cancelled.addSuppressed(failure)
        }
        throw cancelled
    }

    private fun unknownDispatch(failure: Exception): RemotePushDispatchState {
        Logger.getLogger("RemotePushTransport").warning("PUSH_OUTCOME_UNKNOWN:${failure.javaClass.simpleName}")
        return RemotePushDispatchState.OUTCOME_UNKNOWN
    }

    override suspend fun poll(delivery: PushDelivery,deliveryId: String,stillAuthorized: () -> Boolean): PushReceipt {
        val target = delivery.endpoint.remoteTarget
        fun requireCurrent() {
            val queuedAuthorized=stillAuthorized()
            if (!identityCurrent(target) || (!queuedAuthorized && !runtime.remoteLedger.consumedReceiptCurrent(delivery, deliveryId)))
                throw CancellationException("PUSH_AUTHORIZATION_CHANGED")
        }
        requireCurrent()
        val record = runtime.remoteLedger.receipt(deliveryId)
            ?: return PushReceipt(delivery.endpoint, delivery.event.eventId, deliveryId, PushReceiptState.RETRY)
        check(record.endpoint == delivery.endpoint && record.eventId == delivery.event.eventId &&
            record.kind == delivery.event.kind) { "PUSH_RECEIPT_SCOPE_MISMATCH" }
        requireCurrent()
        return PushReceipt(record.endpoint, record.eventId, record.deliveryId, record.receiptState())
    }

    private fun RemotePushReceiptRecord.receiptState(): PushReceiptState = when {
        consumed -> PushReceiptState.CONSUMED
        dispatchState == RemotePushDispatchState.ACCEPTED -> PushReceiptState.ACCEPTED
        else -> PushReceiptState.RETRY
    }

    /** 本机撤销已经原子移除正文，未发给远端正文，无远端缓冲需要再清理。 */
    suspend fun revoke(revocation: PushRevocation) {
        runtime.remoteLedger.revoke(revocation)
    }
}
