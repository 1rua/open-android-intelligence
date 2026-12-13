package com.openandroidintelligence.mobile.push

// 失败摘要仅随当前目标存在，独立于正文容量，受整体加密状态上限约束。
internal fun queueBudgetSize(value: PushStoredState): Int = encodedSize(value.copy(lastFailureByTarget = emptyMap()))

internal fun hasQueueCapacity(value: PushStoredState): Boolean =
    value.events.size <= value.configuration.maxEvents && value.seen.size <= MAX_PUSH_SEEN_EVENTS &&
        queueBudgetSize(value) <= value.configuration.maxQueueBytes

internal fun encodedSize(value: PushStoredState): Int {
    val bytes = PushStateCodec.encode(value)
    return try { bytes.size } finally { bytes.fill(0) }
}
