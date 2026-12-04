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
        val target = endpoint.remoteTarget ?: return EndpointVerification.UNAVAILABLE
        // 回执轮询只读本机账本，目标暂时断线也可核对已有回执。
        return if (identityCurrent(target)) EndpointVerification.VALID else EndpointVerification.UNAVAILABLE
    }

    override suspend fun send(delivery: PushDelivery,stillAuthorized: () -> Boolean): PushReceipt {
        val target = delivery.endpoint.remoteTarget ?: error("PUSH_REMOTE_TARGET_REQUIRED")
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
                throw CancellationException("PUSH_AUTHORIZATION_CHANGED")
            }
        }
        beforeSend()
        val dispatch=runtime.prepareRemoteDelivery(delivery)
        if (dispatch.shouldNotify) {
            // 会话历史只能得到非秘密引用；它本身不授予读取或ACK权限。
            val notification=RemotePushReference(target.phoneHostDeviceId,dispatch.receipt.deliveryId,dispatch.receipt.eventId,
                dispatch.receipt.payloadDigest,dispatch.receipt.expiresAt)
            dispatchReference(session, notification, ::beforeSend)
        } else if (dispatch.receipt.dispatchState in setOf("prepared","dispatched")) {
            runtime.remoteDispatchState(dispatch.receipt.deliveryId,"outcome_unknown")
        }
        return poll(delivery,dispatch.receipt.deliveryId,stillAuthorized)
    }

    private suspend fun dispatchReference(session: RemotePushSession, reference: RemotePushReference, beforeSend: () -> Unit) {
        var accepted = false
        runtime.remoteDispatchState(reference.deliveryId, "dispatched")
        try {
            session.notifyReference(reference.deliveryId, reference, beforeSend)
            accepted = true
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: IllegalStateException) {
            logDispatchFailure(failure)
        } catch (failure: IllegalArgumentException) {
            logDispatchFailure(failure)
        } catch (failure: IOException) {
            logDispatchFailure(failure)
        } finally {
            runtime.remoteDispatchState(reference.deliveryId, if (accepted) "accepted" else "outcome_unknown")
        }
    }

    private fun logDispatchFailure(failure: Exception) {
        Logger.getLogger("RemotePushTransport").warning("PUSH_OUTCOME_UNKNOWN:${failure.javaClass.simpleName}")
    }

    override suspend fun poll(delivery: PushDelivery,deliveryId: String,stillAuthorized: () -> Boolean): PushReceipt {
        val target=delivery.endpoint.remoteTarget ?: error("PUSH_REMOTE_TARGET_REQUIRED")
        fun requireCurrent() {
            val queuedAuthorized=stillAuthorized()
            if (!identityCurrent(target) || (!queuedAuthorized && !runtime.consumedReceiptCurrent(delivery,deliveryId)))
                throw CancellationException("PUSH_AUTHORIZATION_CHANGED")
        }
        requireCurrent()
        val record=runtime.remoteReceipt(deliveryId) ?: return PushReceipt(delivery.endpoint,delivery.event.eventId,deliveryId,PushReceiptState.RETRY)
        check(record.endpoint == delivery.endpoint && record.eventId == delivery.event.eventId) { "PUSH_RECEIPT_SCOPE_MISMATCH" }
        requireCurrent()
        return PushReceipt(record.endpoint,record.eventId,record.deliveryId,
            if (record.consumed) PushReceiptState.CONSUMED else PushReceiptState.ACCEPTED)
    }
    /** 本机撤销已经原子移除正文，未发给远端正文，无远端缓冲需要再清理。 */
    suspend fun revoke(revocation: PushRevocation) {
        check(revocation.endpoint.remoteTarget != null) { "PUSH_REMOTE_TARGET_REQUIRED" }
        runtime.revokeRemoteReceipts(revocation)
    }
}
