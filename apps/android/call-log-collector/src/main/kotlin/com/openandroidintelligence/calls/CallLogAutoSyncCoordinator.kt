package com.openandroidintelligence.calls

import com.openandroidintelligence.capability.AuthorizedAutoSendScope
import com.openandroidintelligence.capability.AuthorizedAutoSendSubscription
import com.openandroidintelligence.capability.CallsPayload
import com.openandroidintelligence.capability.CapabilityEvent
import com.openandroidintelligence.capability.MAX_CALL_LOG_BATCH_RECORDS
import com.openandroidintelligence.capability.MobileDataCapability
import com.openandroidintelligence.capability.requireAutoSendScope
import com.openandroidintelligence.core.model.CapabilityDurableEvent
import com.openandroidintelligence.core.model.CapabilityOutbox
import com.openandroidintelligence.core.model.CapabilityOutboxFull
import com.openandroidintelligence.sync.CapabilityDispatchFailure
import com.openandroidintelligence.sync.CapabilityEventEgressGate
import com.openandroidintelligence.sync.CapabilityPendingDispatcher
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

enum class CallLogSyncFailure(internal val auditResult: CallLogAuditResultCode) {
    SOURCE_DISABLED(CallLogAuditResultCode.CALL_LOG_DISABLED),
    PERMISSION_REQUIRED(CallLogAuditResultCode.CALL_LOG_PERMISSION_REQUIRED),
    PLATFORM_UNSUPPORTED(CallLogAuditResultCode.CALL_LOG_PLATFORM_UNSUPPORTED),
    CAPTURE_FAILURE(CallLogAuditResultCode.CALL_LOG_QUERY_FAILED),
    INVALID_PROVIDER_ROW(CallLogAuditResultCode.CALL_LOG_INVALID_ROW),
    OUTBOX_FULL(CallLogAuditResultCode.CALL_LOG_OUTBOX_FULL),
    OUTBOX_CORRUPTED(CallLogAuditResultCode.CALL_LOG_OUTBOX_CORRUPTED),
    SYNC_STATE_CORRUPTED(CallLogAuditResultCode.CALL_LOG_SYNC_STATE_CORRUPTED),
    CURSOR_NOT_DURABLE(CallLogAuditResultCode.CALL_LOG_CURSOR_NOT_DURABLE),
    POLICY_REVOKED(CallLogAuditResultCode.CALL_LOG_POLICY_REVOKED),
    PAIRING_UNAVAILABLE(CallLogAuditResultCode.CALL_LOG_PAIRING_UNAVAILABLE),
    UNSUPPORTED_CAPABILITY(CallLogAuditResultCode.CALL_LOG_UNSUPPORTED_CAPABILITY),
    TRANSPORT_FAILURE(CallLogAuditResultCode.CALL_LOG_TRANSPORT_FAILURE),
    ACK_REJECTED(CallLogAuditResultCode.CALL_LOG_ACK_REJECTED),
    CANCELLED(CallLogAuditResultCode.CALL_LOG_CANCELLED),
}

data class CallLogSyncRunResult(
    val captured: Int,
    val enqueued: Int,
    val acknowledged: Int,
    val retained: Int,
    val failure: CallLogSyncFailure?,
)

/**
 * Reconciles the encrypted call outbox with its durable source cursor before
 * collecting another finite provider batch. The same mutex is also the
 * revocation quiescence boundary, so no capture, cursor repair, or dispatch can
 * overlap storage/key cleanup performed by the caller.
 */
class CallLogAutoSyncCoordinator(
    private val provider: com.openandroidintelligence.capability.CallsCapabilityProvider,
    private val outbox: CapabilityOutbox,
    private val stateStore: CallLogSyncStateStore,
    private val codec: CallLogEventCodec,
    private val dispatcher: CapabilityPendingDispatcher,
    private val currentPolicyGate: CapabilityEventEgressGate,
    private val auditSink: CallLogAuditSink = CallLogAuditSink {},
    private val elapsedRealtimeMs: () -> Long =
        { System.nanoTime() / 1_000_000L },
) {
    private val runMutex = Mutex()

    suspend fun runOnce(
        subscription: AuthorizedAutoSendSubscription,
    ): CallLogSyncRunResult = runMutex.withLock {
        val started = elapsedRealtimeMs()
        val batch = Batch()
        val result = try {
            synchronize(subscription, batch)
        } catch (failure: CancellationException) {
            batch.failed(diagnosed(failure, CallLogSyncFailure.CANCELLED))
        }
        bestEffortAudit {
            auditSink.record(
                CallLogAuditEvent(
                    policyRevision = subscription.request.policyRevision,
                    resultCode = result.failure?.auditResult ?: CallLogAuditResultCode.COMPLETE,
                    readCount = result.captured,
                    acceptedCount = result.enqueued,
                    acknowledgedCount = result.acknowledged,
                    latencyBucket = callLogLatencyBucket((elapsedRealtimeMs() - started).coerceAtLeast(0L)),
                ),
            )
        }
        result
    }

    suspend fun withSyncQuiesced(block: suspend () -> Unit) {
        runMutex.withLock { block() }
    }

    private class Batch {
        var captured = 0
        var enqueued = 0
        var pending = 0
        val blocked = linkedSetOf<String>()

        fun failed(failure: CallLogSyncFailure) =
            CallLogSyncRunResult(captured, enqueued, 0, pending + enqueued, failure)
    }

    private suspend fun synchronize(
        subscription: AuthorizedAutoSendSubscription,
        batch: Batch,
    ): CallLogSyncRunResult {
        val scope = callOr(null) { subscription.requireAutoSendScope(MobileDataCapability.CALLS) }
            ?: return batch.failed(CallLogSyncFailure.POLICY_REVOKED)
        val state = callOr(null) { stateStore.snapshot() }
            ?: return batch.failed(CallLogSyncFailure.SYNC_STATE_CORRUPTED)
        if (state.policyRevision != scope.policyRevision) return batch.failed(CallLogSyncFailure.POLICY_REVOKED)

        val pending = callOr(null) { outbox.recoverUnacknowledged() }
            ?: return batch.failed(CallLogSyncFailure.OUTBOX_CORRUPTED)
        batch.pending = pending.size
        val repair = reconcile(state, pending, batch)
        if (repair == CallLogSyncFailure.CURSOR_NOT_DURABLE) return dispatch(batch, repair, repair)
        if (repair != null) return batch.failed(repair)
        val collectionFailure = collect(scope, state, batch)
        return dispatch(batch, collectionFailure, CallLogSyncFailure.TRANSPORT_FAILURE)
    }

    private suspend fun dispatch(
        batch: Batch,
        priorFailure: CallLogSyncFailure?,
        dispatchError: CallLogSyncFailure,
    ): CallLogSyncRunResult {
        val result = callOr(null) { dispatcher.dispatchPending(batch.blocked) }
            ?: return batch.failed(dispatchError)
        return CallLogSyncRunResult(
            batch.captured, batch.enqueued, result.acknowledged, result.retained,
            selectTerminalFailure(priorFailure, result.failure),
        )
    }

    private fun reconcile(
        state: CallLogSyncState,
        pending: List<CapabilityDurableEvent>,
        batch: Batch,
    ): CallLogSyncFailure? {
        var previous: CallLogCursor? = null
        for (event in pending) {
            val record = callOr(null) { decodeVerified(event, state) }
                ?: return CallLogSyncFailure.OUTBOX_CORRUPTED
            if (previous != null && record.cursor <= previous) return CallLogSyncFailure.OUTBOX_CORRUPTED
            if (!callOr(false) { currentPolicyGate.allows(event) }) return CallLogSyncFailure.POLICY_REVOKED
            if (state.cursor == null || record.cursor > state.cursor) batch.blocked += event.eventId
            previous = record.cursor
        }
        // 未持久化的尾部禁止发送，已确认游标之前的部分可以继续分发。
        if (batch.blocked.isEmpty()) return null
        if (!advance(state, checkNotNull(previous))) return CallLogSyncFailure.CURSOR_NOT_DURABLE
        batch.blocked.clear()
        return null
    }

    private fun advance(state: CallLogSyncState, cursor: CallLogCursor) = callOr(false) {
        stateStore.advance(state.sourceEpoch, cursor, state.policyRevision)
    }

    private fun decodeVerified(event: CapabilityDurableEvent, state: CallLogSyncState): DecodedCallLogRecord {
        val decoded = codec.decode(event.eventWire)
        require(event.capability == CALL_LOG_CAPABILITY)
        require(event.eventId == "call:${decoded.sourceEpoch}:${decoded.cursor.providerId}")
        require(event.recordId == decoded.recordId)
        require(decoded.recordId == "call:${decoded.cursor.providerId}")
        require(event.policyRevision == decoded.policyRevision)
        require(decoded.captureRevision == decoded.policyRevision)
        require(decoded.sourceEpoch == state.sourceEpoch)
        require(decoded.policyRevision == state.policyRevision)
        return decoded
    }

    private suspend fun collect(
        scope: AuthorizedAutoSendScope,
        state: CallLogSyncState,
        batch: Batch,
    ): CallLogSyncFailure? = callOperation({ failure ->
        if (failure is CallLogProviderException) failure.failure.toSyncFailure()
        else diagnosed(failure, CallLogSyncFailure.CAPTURE_FAILURE)
    }) {
        try {
            provider.observeAutoSend(scope).take(MAX_CALL_LOG_BATCH_RECORDS).collect { event ->
                batch.captured++
                val durable = encodeVerified(event, state)
                if (!callOr(false) { currentPolicyGate.allows(durable) }) {
                    throw CallLogCollectionHalted(CallLogSyncFailure.POLICY_REVOKED)
                }
                accept(durable, batch)
                if (!advance(state, event.record.metadata.toCallLogCursor())) {
                    batch.blocked += durable.eventId
                    throw CallLogCollectionHalted(CallLogSyncFailure.CURSOR_NOT_DURABLE)
                }
            }
            null
        } catch (halted: CallLogCollectionHalted) {
            halted.reason
        }
    }

    private fun encodeVerified(event: CapabilityEvent<CallsPayload>, state: CallLogSyncState): CapabilityDurableEvent {
        require(event.capability == MobileDataCapability.CALLS)
        require(event.policyRevision == state.policyRevision)
        val cursor = event.record.metadata.toCallLogCursor()
        val eventId = "call:${state.sourceEpoch}:${cursor.providerId}"
        require(event.eventId == eventId)
        require(event.record.metadata.recordId == "call:${cursor.providerId}")
        val durable = CapabilityDurableEvent(
            eventId = eventId,
            capability = CALL_LOG_CAPABILITY,
            recordId = event.record.metadata.recordId,
            policyRevision = state.policyRevision,
            eventWire = codec.encode(eventId, event.record, state.sourceEpoch, state.policyRevision),
        )
        require(decodeVerified(durable, state).cursor == cursor)
        return durable
    }

    private suspend fun accept(event: CapabilityDurableEvent, batch: Batch) {
        val accepted = callOperation({ failure ->
            if (failure is CapabilityOutboxFull) throw CallLogCollectionHalted(CallLogSyncFailure.OUTBOX_FULL)
            diagnosed(failure, null)
        }) { outbox.enqueueAccepted(event) }
        if (accepted != event) {
            batch.blocked += event.eventId
            throw CallLogCollectionHalted(CallLogSyncFailure.OUTBOX_CORRUPTED)
        }
        batch.enqueued++
    }
}

private fun CallLogProviderFailure.toSyncFailure(): CallLogSyncFailure = when (this) {
    CallLogProviderFailure.SOURCE_DISABLED -> CallLogSyncFailure.SOURCE_DISABLED
    CallLogProviderFailure.PERMISSION_REQUIRED -> CallLogSyncFailure.PERMISSION_REQUIRED
    CallLogProviderFailure.PLATFORM_UNSUPPORTED -> CallLogSyncFailure.PLATFORM_UNSUPPORTED
    CallLogProviderFailure.INVALID_ROW -> CallLogSyncFailure.INVALID_PROVIDER_ROW
    CallLogProviderFailure.QUERY_FAILED -> CallLogSyncFailure.CAPTURE_FAILURE
    CallLogProviderFailure.POLICY_STALE -> CallLogSyncFailure.POLICY_REVOKED
}

private fun CapabilityDispatchFailure.toCallLogSyncFailure(): CallLogSyncFailure = when (this) {
    CapabilityDispatchFailure.PAIRING_UNAVAILABLE -> CallLogSyncFailure.PAIRING_UNAVAILABLE
    CapabilityDispatchFailure.POLICY_REVOKED -> CallLogSyncFailure.POLICY_REVOKED
    CapabilityDispatchFailure.UNSUPPORTED_CAPABILITY -> CallLogSyncFailure.UNSUPPORTED_CAPABILITY
    CapabilityDispatchFailure.ACK_REJECTED -> CallLogSyncFailure.ACK_REJECTED
    CapabilityDispatchFailure.OUTBOX_FAILURE -> CallLogSyncFailure.OUTBOX_CORRUPTED
    CapabilityDispatchFailure.TRANSPORT_FAILURE -> CallLogSyncFailure.TRANSPORT_FAILURE
    CapabilityDispatchFailure.CANCELLED -> CallLogSyncFailure.CANCELLED
}

private fun selectTerminalFailure(
    collectionFailure: CallLogSyncFailure?,
    dispatchFailure: CapabilityDispatchFailure?,
): CallLogSyncFailure? {
    val mappedDispatch = dispatchFailure?.toCallLogSyncFailure()
    return when (mappedDispatch) {
        CallLogSyncFailure.CANCELLED -> CallLogSyncFailure.CANCELLED
        CallLogSyncFailure.OUTBOX_CORRUPTED -> CallLogSyncFailure.OUTBOX_CORRUPTED
        else -> collectionFailure ?: mappedDispatch
    }
}

private const val CALL_LOG_CAPABILITY = "calls.metadata"

private class CallLogCollectionHalted(val reason: CallLogSyncFailure) : RuntimeException(null, null, false, false)
