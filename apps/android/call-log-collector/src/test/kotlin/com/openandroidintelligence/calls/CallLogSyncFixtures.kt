package com.openandroidintelligence.calls

import com.openandroidintelligence.capability.AuthorizedAutoSendScope
import com.openandroidintelligence.capability.AuthorizedAutoSendSubscription
import com.openandroidintelligence.capability.CallDirection
import com.openandroidintelligence.capability.CallNumberPresentation
import com.openandroidintelligence.capability.CapabilityEvent
import com.openandroidintelligence.capability.CapabilityReadResult
import com.openandroidintelligence.capability.CallsCapabilityProvider
import com.openandroidintelligence.capability.CallsMetadata
import com.openandroidintelligence.capability.CallsPayload
import com.openandroidintelligence.capability.MobileDataCapability
import com.openandroidintelligence.capability.NormalizedContent
import com.openandroidintelligence.core.model.CapabilityDurableEvent
import com.openandroidintelligence.core.model.CapabilityOutbox
import com.openandroidintelligence.sync.CapabilityDispatchResult
import com.openandroidintelligence.sync.CapabilityEventEgressGate
import com.openandroidintelligence.sync.CapabilityPendingDispatcher
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow

private val codec: CallLogEventCodec = DeterministicCallLogEventCodec()

internal fun coordinator(
    provider: CallsCapabilityProvider = provider(emptyFlow()),
    outbox: RecordingOutbox = RecordingOutbox(),
    state: CallLogSyncStateStore = RecordingState(),
    dispatcher: RecordingDispatcher = RecordingDispatcher(),
    gate: CapabilityEventEgressGate = CapabilityEventEgressGate { true },
    eventCodec: CallLogEventCodec = codec,
    auditSink: CallLogAuditSink = CallLogAuditSink {},
    clock: () -> Long = { 0L },
) = CallLogAutoSyncCoordinator(
    provider = provider,
    outbox = outbox,
    stateStore = state,
    codec = eventCodec,
    dispatcher = dispatcher,
    currentPolicyGate = gate,
    auditSink = auditSink,
    elapsedRealtimeMs = clock,
)

internal fun provider(events: Flow<CapabilityEvent<CallsPayload>>) = object : CallsCapabilityProvider {
    override suspend fun read(scope: com.openandroidintelligence.capability.AuthorizedReadScope): CapabilityReadResult<CallsPayload> =
        error("read is not used")

    override fun observeAutoSend(scope: AuthorizedAutoSendScope): Flow<CapabilityEvent<CallsPayload>> = events
}

internal fun event(id: Long, startedAt: Long, revision: ULong = 7u): CapabilityEvent<CallsPayload> = CapabilityEvent(
    capability = MobileDataCapability.CALLS,
    eventId = "call:3:$id",
    record = payload(id, startedAt),
    policyRevision = revision,
)

internal fun payload(id: Long, startedAt: Long) = CallsPayload(
    metadata = CallsMetadata(
        recordId = "call:$id",
        observedAtEpochMs = startedAt,
        direction = CallDirection.INCOMING,
        startedAtEpochMs = startedAt,
        endedAtEpochMs = startedAt + 2_000,
        durationSeconds = 2,
        numberPresentation = CallNumberPresentation.RESTRICTED,
    ),
    counterpartyNumber = NormalizedContent.Withheld,
)

internal fun durable(
    id: Long,
    startedAt: Long,
    epoch: ULong = 3u,
    revision: ULong = 7u,
) = CapabilityDurableEvent(
    eventId = "call:$epoch:$id",
    capability = "calls.metadata",
    recordId = "call:$id",
    policyRevision = revision,
    eventWire = codec.encode("call:$epoch:$id", payload(id, startedAt), epoch, revision),
)

internal fun copy(
    event: CapabilityDurableEvent,
    eventId: String = event.eventId,
    capability: String = event.capability,
    recordId: String = event.recordId,
    policyRevision: ULong = event.policyRevision,
    wire: ByteArray = event.eventWire,
) = CapabilityDurableEvent(eventId, capability, recordId, policyRevision, wire)

internal fun codecOverride(
    encodedWire: ByteArray? = null,
    decoded: DecodedCallLogRecord? = null,
) = object : CallLogEventCodec {
    override fun encode(eventId: String, record: CallsPayload, sourceEpoch: ULong, policyRevision: ULong): ByteArray =
        encodedWire?.copyOf() ?: codec.encode(eventId, record, sourceEpoch, policyRevision)

    override fun decode(wire: ByteArray): DecodedCallLogRecord =
        decoded ?: codec.decode(wire)
}

internal fun subscription(): AuthorizedAutoSendSubscription {
    val policy = CallLogTestFixtures.policy()
    val filter = policy.filter()
    val request = com.openandroidintelligence.capability.AgentDataRequest(
        "call-sync", MobileDataCapability.CALLS, com.openandroidintelligence.capability.DataSyncMode.AUTO_SEND, filter, policy.policyRevision,
    )
    val grant = com.openandroidintelligence.capability.CapabilityGrant(
        MobileDataCapability.CALLS, filter, true, true, true, policy.policyRevision,
    )
    val allowed = com.openandroidintelligence.capability.DefaultAgentRequestAuthorizer().authorize(
        request, grant, com.openandroidintelligence.capability.CapabilityAvailability.READY,
    ) as com.openandroidintelligence.capability.AgentRequestAuthorization.Allowed
    return allowed.access as AuthorizedAutoSendSubscription
}

internal class RecordingOutbox(
    initial: List<CapabilityDurableEvent> = emptyList(),
    private val trace: MutableList<String> = mutableListOf(),
    private val enqueueFailure: Throwable? = null,
    private val recoverFailure: Throwable? = null,
) : CapabilityOutbox {
    private val stored = LinkedHashMap(initial.associateBy { it.eventId })

    override suspend fun enqueueAccepted(event: CapabilityDurableEvent): CapabilityDurableEvent {
        enqueueFailure?.let { throw it }
        trace += "enqueue:${event.eventId}"
        return stored.getOrPut(event.eventId) { event }
    }

    override suspend fun acknowledge(eventId: String, eventAckWire: ByteArray) {
        stored.remove(eventId)
    }

    override suspend fun recoverUnacknowledged(): List<CapabilityDurableEvent> {
        recoverFailure?.let { throw it }
        trace += "reconcile"
        return stored.values.toList()
    }

    override suspend fun clear() = stored.clear()

    fun entries(): List<CapabilityDurableEvent> = stored.values.toList()
}

internal class RecordingState(
    initial: CallLogSyncState = CallLogSyncState(3u, null, 7u),
    private val trace: MutableList<String> = mutableListOf(),
    private val advanceReturns: Boolean = true,
    private val advanceThrows: Boolean = false,
    private val snapshotThrows: Boolean = false,
) : CallLogSyncStateStore {
    private var current = initial

    override fun snapshot(): CallLogSyncState? {
        if (snapshotThrows) throw CallLogSyncStateCorrupted()
        return current
    }

    override fun initialize(state: CallLogSyncState) {
        current = state
    }

    override fun advance(expectedSourceEpoch: ULong, cursor: CallLogCursor, policyRevision: ULong): Boolean {
        if (advanceThrows) throw IllegalStateException("state secret")
        if (!advanceReturns) return false
        current = current.copy(cursor = cursor)
        trace += "cursor:$expectedSourceEpoch:${cursor.startedAtEpochMs}:${cursor.providerId}"
        return true
    }

    override fun resetWithRotatedKey(state: CallLogSyncState) {
        current = state
    }
}

internal class RecordingDispatcher(
    private val trace: MutableList<String> = mutableListOf(),
    private val result: CapabilityDispatchResult = CapabilityDispatchResult(1, 0, null),
) : CapabilityPendingDispatcher {
    var calls = 0
    val blocked = mutableListOf<Set<String>>()

    override suspend fun dispatchPending(blockedEventIds: Set<String>): CapabilityDispatchResult {
        calls += 1
        blocked += blockedEventIds
        trace += "dispatch"
        return result
    }
}
