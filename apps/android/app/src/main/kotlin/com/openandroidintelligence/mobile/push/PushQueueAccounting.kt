package com.openandroidintelligence.mobile.push

import com.openandroidintelligence.gateway.schema.Json

// 提前预留真实目标与收件元数据；防重栅栏写入不能挤掉未确认正文。
private fun receiptReserve(value: PushStoredState): Int = value.events.sumOf { queued ->
    queued.targets.entries.sumOf { (endpoint,id) ->
        (if (id == null) 516 else 512-id.toByteArray().size) +
            (if (id == null) Json.canonical(endpoint.remoteTarget.encodeStored()).toByteArray().size + 768 else 0)
    }
}

// 撤销元数据单独预留空间；正文队列达到上限后仍能撤销所有目标。
internal fun queueBudgetSize(value: PushStoredState): Int = encodedSize(value.copy(revocations = emptyMap())) + receiptReserve(value)

internal fun hasQueueCapacity(value: PushStoredState): Boolean =
    value.events.size <= value.configuration.maxEvents && value.seen.size <= MAX_PUSH_SEEN_EVENTS &&
        queueBudgetSize(value) <= value.configuration.maxQueueBytes && hasRevocationCapacity(value)

internal fun hasRevocationCapacity(value: PushStoredState): Boolean {
    val all = mergeRevocations(value.revocations, value.events.flatMap { queued ->
        queued.targets.keys.map { it to queued.event.eventId }
    })
    if (all.size > MAX_PUSH_REVOCATION_ROUTES || all.values.sumOf { it.size } > MAX_PUSH_REVOCATION_IDS) return false
    return encodedSize(value.copy(revocations = all)) + receiptReserve(value) <= MAX_PUSH_STATE_BYTES
}

internal fun mergeRevocations(
    existing: Map<PushEndpoint, Set<String>>,
    additions: List<Pair<PushEndpoint, String>>,
): Map<PushEndpoint, Set<String>> {
    if (additions.isEmpty()) return existing
    val result = existing.mapValuesTo(linkedMapOf()) { it.value.toMutableSet() }
    additions.forEach { (endpoint, eventId) -> result.getOrPut(endpoint) { linkedSetOf() }.add(eventId) }
    return result.mapValues { it.value.toSet() }
}

internal fun encodedSize(value: PushStoredState): Int {
    val bytes = PushStateCodec.encode(value)
    return try { bytes.size } finally { bytes.fill(0) }
}
