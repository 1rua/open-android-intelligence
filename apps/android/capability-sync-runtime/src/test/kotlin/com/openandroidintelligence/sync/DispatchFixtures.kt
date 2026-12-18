package com.openandroidintelligence.sync

import com.openandroidintelligence.core.model.BridgeIdentity
import com.openandroidintelligence.core.model.BridgeSession
import com.openandroidintelligence.core.model.CapabilityDurableEvent
import com.openandroidintelligence.core.model.CapabilityOutbox
import com.openandroidintelligence.core.model.CapabilityOutboxAckRejected
import com.openandroidintelligence.core.model.EnrollmentTicket
import com.openandroidintelligence.core.model.PairedBridgeTransport
import com.openandroidintelligence.core.model.PolicyAttestation
import com.openandroidintelligence.core.model.TransportCloseReason
import com.openandroidintelligence.core.model.VerifiedPairingTransportBinding
import kotlinx.coroutines.CancellationException

internal fun dispatcher(
    outbox: CapabilityOutbox,
    transport: PairedBridgeTransport,
    egressGate: CapabilityEventEgressGate = CapabilityEventEgressGate { true },
    binding: CapabilityPairedBridgeBindingSource = CapabilityPairedBridgeBindingSource { validBinding() },
    maxAttempts: Int = 1,
) = CapabilityOutboxDispatcher("sms", outbox, transport, binding, egressGate, maxAttempts)

internal fun event(eventId: String, capability: String = "sms") = CapabilityDurableEvent(
    eventId = eventId,
    capability = capability,
    recordId = eventId,
    policyRevision = 7u,
    eventWire = eventId.encodeToByteArray(),
)

internal fun validBinding(): VerifiedPairingTransportBinding = VerifiedPairingTransportBinding.mint(
    ticket = EnrollmentTicket("ticket", "device", "bridge", 4u, 1u, 100),
    bridge = BridgeIdentity("bridge"),
    policy = PolicyAttestation(1u, "digest"),
    expectedPairingGeneration = 4u,
    nowEpochSeconds = 10,
)

internal enum class FailurePoint { OPEN, SEND, RECEIVE, ACK, CANCEL_OPEN, CANCEL_SEND, CANCEL_RECEIVE }

internal class RecordingOutbox(
    events: List<CapabilityDurableEvent> = emptyList(),
    private val rejectAcks: Boolean = false,
    private val recoveryFailure: Exception? = null,
    private val recoveryFatal: Error? = null,
    private val recoveryCancellation: Boolean = false,
    private val acknowledgeCancellation: Boolean = false,
    private val acknowledgeFailure: Exception? = null,
) : CapabilityOutbox {
    val events = events.toMutableList()

    override suspend fun enqueueAccepted(event: CapabilityDurableEvent): CapabilityDurableEvent = event

    override suspend fun acknowledge(eventId: String, eventAckWire: ByteArray) {
        if (acknowledgeCancellation) throw CancellationException("acknowledge cancelled")
        acknowledgeFailure?.let { throw it }
        if (rejectAcks || !eventAckWire.contentEquals(byteArrayOf(9))) {
            throw CapabilityOutboxAckRejected("reject")
        }
        events.removeAll { it.eventId == eventId }
    }

    override suspend fun recoverUnacknowledged(): List<CapabilityDurableEvent> {
        if (recoveryCancellation) throw CancellationException("recovery cancelled")
        recoveryFatal?.let { throw it }
        recoveryFailure?.let { throw it }
        return events.toList()
    }

    override suspend fun clear() = Unit
}

internal class RecordingTransport(
    private val failurePoint: FailurePoint? = null,
    private val onOpen: () -> Unit = {},
    private val openFailures: MutableList<Exception> = mutableListOf(),
    private val onOpenFailure: () -> Unit = {},
    private val closeFailure: Exception? = null,
    private val onClose: suspend () -> Unit = {},
    private val trace: MutableList<String>? = null,
) : PairedBridgeTransport {
    val sentEventIds = mutableListOf<String>()
    val closeReasons = mutableListOf<TransportCloseReason>()
    var opens = 0

    override suspend fun open(binding: VerifiedPairingTransportBinding): BridgeSession {
        opens += 1
        trace?.add("open")
        if (failurePoint == FailurePoint.CANCEL_OPEN) throw CancellationException("open cancelled")
        if (failurePoint == FailurePoint.OPEN) throw IllegalStateException("open failed")
        if (openFailures.isNotEmpty()) {
            onOpenFailure()
            throw openFailures.removeAt(0)
        }
        onOpen()
        return object : BridgeSession {
            override val connectionGeneration: ULong = 1u

            override suspend fun sendControl(canonicalWire: ByteArray) {
                if (failurePoint == FailurePoint.CANCEL_SEND) throw CancellationException("cancelled")
                if (failurePoint == FailurePoint.SEND) throw IllegalStateException("send failed")
                trace?.add("send:${canonicalWire.decodeToString()}")
                sentEventIds += canonicalWire.decodeToString()
            }

            override suspend fun receiveControl(): ByteArray {
                if (failurePoint == FailurePoint.CANCEL_RECEIVE) throw CancellationException("receive cancelled")
                if (failurePoint == FailurePoint.RECEIVE) throw IllegalStateException("receive failed")
                return byteArrayOf(9)
            }
        }
    }

    override suspend fun close(reason: TransportCloseReason) {
        closeReasons += reason
        trace?.add("close:$reason")
        onClose()
        closeFailure?.let { throw it }
    }
}