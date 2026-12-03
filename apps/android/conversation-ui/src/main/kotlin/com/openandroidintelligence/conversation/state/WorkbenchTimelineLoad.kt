package com.openandroidintelligence.conversation.state

import com.openandroidintelligence.conversation.ports.TimelinePage
import kotlinx.coroutines.CancellationException

/** 读取端口可能返回不同类型的失败，调用点统一呈现普通失败。 */
internal inline fun <T> timelineLoadResult(load: () -> T): Result<T> =
    runCatching(load).propagateTimelineInterruptions()

internal fun <T> Result<T>.propagateTimelineInterruptions(): Result<T> = onFailure { failure ->
    if (failure is CancellationException || failure !is Exception) throw failure
}

internal fun TimelinePage.deletedTimelineIds(): Set<String> =
    deletedMessageIds + messages.filter { it.isDeleted }.map { it.id }
