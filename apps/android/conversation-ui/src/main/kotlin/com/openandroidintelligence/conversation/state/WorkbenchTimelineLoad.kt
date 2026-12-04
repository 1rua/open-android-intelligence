package com.openandroidintelligence.conversation.state

import com.openandroidintelligence.conversation.ports.TimelinePage
import com.openandroidintelligence.gateway.diagnostics.GatewayLog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext

/** 读取端口可能返回不同类型的失败，调用点统一呈现普通失败。 */
internal inline fun <T> timelineLoadResult(load: () -> T): Result<T> =
    runCatching(load).propagateTimelineInterruptions()

internal fun <T> Result<T>.propagateTimelineInterruptions(): Result<T> = onFailure { failure ->
    if (failure is CancellationException || failure !is Exception) throw failure
}

/** 只有已确认损坏的本地时间线可在在线时跳过，继续读取宿主历史。 */
internal suspend fun AwaitableWorkbenchPersistence.loadHistoryTimeline(
    conversationId: String,
    dispatcher: CoroutineDispatcher,
    canReadRemote: () -> Boolean,
): TimelinePage? = timelineLoadResult {
    withContext(dispatcher) { loadTimeline(conversationId) }
}.getOrElse { failure ->
    if (!failure.isMirrorHistoryCorruption() || !canReadRemote()) throw failure
    GatewayLog.w("OaiWorkbench", "stage=timeline.local_read code=MIRROR_CORRUPTED")
    null
}

internal fun Throwable.isMirrorHistoryCorruption(): Boolean =
    this is IllegalStateException && message == "MIRROR_CORRUPTED"

internal fun TimelinePage.deletedTimelineIds(): Set<String> =
    deletedMessageIds + messages.filter { it.isDeleted }.map { it.id }
