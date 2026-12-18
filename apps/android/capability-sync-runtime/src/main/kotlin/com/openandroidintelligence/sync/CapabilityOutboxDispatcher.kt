package com.openandroidintelligence.sync

import com.openandroidintelligence.core.model.BridgeSession
import com.openandroidintelligence.core.model.CapabilityDurableEvent
import com.openandroidintelligence.core.model.CapabilityOutbox
import com.openandroidintelligence.core.model.CapabilityOutboxAckRejected
import com.openandroidintelligence.core.model.PairedBridgeTransport
import com.openandroidintelligence.core.model.TransportCloseReason
import com.openandroidintelligence.core.model.VerifiedPairingTransportBinding
import java.io.IOException
import java.security.GeneralSecurityException
import java.util.concurrent.TimeoutException
import java.util.logging.Logger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withContext

fun interface CapabilityPairedBridgeBindingSource {
    fun currentBinding(): VerifiedPairingTransportBinding?
}

/** Evaluates the latest phone-local egress policy without exposing wire content. */
fun interface CapabilityEventEgressGate {
    fun allows(event: CapabilityDurableEvent): Boolean
}

enum class CapabilityDispatchFailure {
    PAIRING_UNAVAILABLE,
    POLICY_REVOKED,
    UNSUPPORTED_CAPABILITY,
    ACK_REJECTED,
    OUTBOX_FAILURE,
    TRANSPORT_FAILURE,
    CANCELLED,
}

data class CapabilityDispatchResult(
    val acknowledged: Int,
    val retained: Int,
    val failure: CapabilityDispatchFailure?,
)

fun interface CapabilityPendingDispatcher {
    suspend fun dispatchPending(blockedEventIds: Set<String>): CapabilityDispatchResult

    suspend fun dispatchPending(): CapabilityDispatchResult = dispatchPending(emptySet())
}

/**
 * The sole generic capability egress path. It accepts only a verified pairing
 * binding and checks phone-local policy at every point where a suspended open
 * or send could otherwise race a local revocation.
 */
class CapabilityOutboxDispatcher(
    private val expectedCapability: String,
    private val outbox: CapabilityOutbox,
    private val transport: PairedBridgeTransport,
    private val bindingSource: CapabilityPairedBridgeBindingSource,
    private val egressGate: CapabilityEventEgressGate,
    private val maxAttempts: Int,
) : CapabilityPendingDispatcher {
    init {
        require(expectedCapability.isNotBlank()) { "expected capability must not be blank" }
        require(maxAttempts in 1..10) { "dispatch attempts must be between 1 and 10" }
    }

    override suspend fun dispatchPending(blockedEventIds: Set<String>): CapabilityDispatchResult {
        val pending = attempt({ outbox.recoverUnacknowledged() }) { failure ->
            // 恢复尚未取得有序快照，不能推测剩余记录数。
            val reason = if (failure is CancellationException) {
                CapabilityDispatchFailure.CANCELLED
            } else {
                CapabilityDispatchFailure.OUTBOX_FAILURE
            }
            return CapabilityDispatchResult(0, 0, reason)
        }
        return dispatchBatch(pending, blockedEventIds)
    }

    private suspend fun dispatchBatch(
        pending: List<CapabilityDurableEvent>,
        blockedEventIds: Set<String>,
    ): CapabilityDispatchResult {
        val batch = Batch(pending.size)
        for (event in pending) {
            if (event.capability != expectedCapability) {
                batch.retainUnsupported()
                continue
            }
            val outcome = if (event.eventId in blockedEventIds) DeliveryOutcome.RETAINED else deliver(event, batch)
            when (outcome) {
                DeliveryOutcome.DELIVERED -> batch.acknowledged++
                DeliveryOutcome.ACKNOWLEDGED_CANCELLED -> return batch.cancelled(acknowledgedNow = true)
                DeliveryOutcome.CANCELLED -> return batch.cancelled(acknowledgedNow = false)
                DeliveryOutcome.RETAINED -> {
                    batch.retained++
                    break
                }
            }
        }
        return batch.result()
    }

    private class Batch(private val count: Int) {
        var acknowledged = 0
        var retained = 0
        private var failure: CapabilityDispatchFailure? = null

        fun record(reason: CapabilityDispatchFailure) {
            if (failure == null) failure = reason
        }

        fun retainUnsupported() {
            retained++
            record(CapabilityDispatchFailure.UNSUPPORTED_CAPABILITY)
        }

        fun cancelled(acknowledgedNow: Boolean): CapabilityDispatchResult {
            if (acknowledgedNow) acknowledged++
            return CapabilityDispatchResult(acknowledged, count - acknowledged, CapabilityDispatchFailure.CANCELLED)
        }

        fun result() = CapabilityDispatchResult(acknowledged, retained, failure)
    }

    private suspend fun deliver(event: CapabilityDurableEvent, batch: Batch): DeliveryOutcome {
        repeat(maxAttempts) {
            // 每次重试都必须重新验证本机授权和已配对身份。
            if (!egressGate.allows(event)) {
                batch.record(CapabilityDispatchFailure.POLICY_REVOKED)
                return DeliveryOutcome.RETAINED
            }
            val binding = bindingSource.currentBinding()
            if (binding == null) {
                batch.record(CapabilityDispatchFailure.PAIRING_UNAVAILABLE)
                return DeliveryOutcome.RETAINED
            }
            val session = attempt({ transport.open(binding) }) { failure ->
                failedAttempt(batch, failure, CapabilityDispatchFailure.TRANSPORT_FAILURE)?.let { return it }
                return@repeat
            }
            send(event, session, batch)?.let { return it }
        }
        return DeliveryOutcome.RETAINED
    }

    private suspend fun send(event: CapabilityDurableEvent, session: BridgeSession, batch: Batch): DeliveryOutcome? {
        // 打开连接可能挂起。保留打开后的复核和发送前的最后一次独立授权检查。
        if (!egressGate.allows(event) || !egressGate.allows(event)) {
            batch.record(CapabilityDispatchFailure.POLICY_REVOKED)
            return if (cleanup(TransportCloseReason.POLICY_REVOKED)) DeliveryOutcome.CANCELLED else DeliveryOutcome.RETAINED
        }
        val ack = attempt({
            session.sendControl(event.eventWire)
            session.receiveControl()
        }) { failure ->
            return failedAttempt(batch, failure, CapabilityDispatchFailure.TRANSPORT_FAILURE)
        }
        attempt({ outbox.acknowledge(event.eventId, ack) }) { failure ->
            val reason = if (failure is CapabilityOutboxAckRejected) {
                CapabilityDispatchFailure.ACK_REJECTED
            } else {
                CapabilityDispatchFailure.OUTBOX_FAILURE
            }
            return failedAttempt(batch, failure, reason)
        }
        // 确认已落盘，清理时发生的取消不能使该记录重新入队。
        return if (cleanup(TransportCloseReason.PROCESS_STOPPED)) {
            DeliveryOutcome.ACKNOWLEDGED_CANCELLED
        } else {
            DeliveryOutcome.DELIVERED
        }
    }

    private suspend fun failedAttempt(batch: Batch, failure: Exception, reason: CapabilityDispatchFailure): DeliveryOutcome? {
        if (failure is CancellationException) {
            cleanup(TransportCloseReason.PROCESS_STOPPED)
            return DeliveryOutcome.CANCELLED
        }
        batch.record(reason)
        return if (cleanup(TransportCloseReason.FAILURE)) DeliveryOutcome.CANCELLED else null
    }

    private suspend fun cleanup(reason: TransportCloseReason): Boolean {
        val caller = currentCoroutineContext()[Job]
        return withContext(NonCancellable) {
            val cancelled = attempt({
                transport.close(reason)
                false
            }) { failure ->
                // 关闭失败不能覆盖已有确认结果，只记录异常类型，不记录事件正文。
                Logger.getLogger("CapabilityOutbox").fine("CLOSE_FAILED:" + failure.javaClass.simpleName)
                failure is CancellationException
            }
            cancelled || caller?.isCancelled == true
        }
    }

    private enum class DeliveryOutcome { DELIVERED, ACKNOWLEDGED_CANCELLED, RETAINED, CANCELLED }
}

/** 只转换存储或传输出错的已知异常，调用方区分取消与可重试故障。 */
private inline fun <T> attempt(block: () -> T, failed: (Exception) -> T): T = try {
    block()
} catch (failure: IllegalStateException) {
    failed(failure)
} catch (failure: IllegalArgumentException) {
    failed(failure)
} catch (failure: IOException) {
    failed(failure)
} catch (failure: TimeoutException) {
    failed(failure)
} catch (failure: GeneralSecurityException) {
    failed(failure)
} catch (failure: SecurityException) {
    failed(failure)
}
