package com.openandroidintelligence.conversation.workbench

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import com.openandroidintelligence.conversation.model.StreamPresentationOrigin
import com.openandroidintelligence.conversation.model.ToolCallPairing
import kotlinx.coroutines.delay

/** 未挂载到视口的卡片入场资格保留时长，超过后过期以免用户后续滚回时闪烁。 */
internal const val PendingToolRevealExpireMillis = 600L

/**
 * 会话级过程卡与独立工具卡入场追踪器。
 *
 * 展示项更新时同步登记过程段的首次来源，让首帧能拿到入场资格。
 * 单次消费与独立到期防止快照、重复更新或滚动回收时重播。
 */
@Stable
class ToolCardRevealTracker(
    private val clockMillis: () -> Long = { System.nanoTime() / 1_000_000L },
) {
    private data class ObservedReveal(
        val key: String,
        val animateEligible: Boolean,
        val nativeStepId: String? = null,
        val explicitLive: Boolean = false,
    )

    private var baselineEstablished = false
    private val knownKeys = hashSetOf<String>()
    private val knownNativeStepIds = hashSetOf<String>()
    private val pendingExpireAtMillis = linkedMapOf<String, Long>()

    /** 仅在待播队列从空转为非空时递增，驱动单条过期清理协程而不取消在途计时。 */
    internal var pendingWakeToken: Int = 0
        private set

    /**
     * 同步当前时间线中过程段与工具的入场身份。
     *
     * @param displayItems 当前帧的展示项列表。
     * @param ready 时间线是否已完成首次数据就绪（如 `Loadable.Ready` / `Loadable.Empty`）。未就绪时不建立基线。
     */
    fun sync(
        displayItems: List<TimelineDisplayItem>,
        ready: Boolean = true,
    ) {
        if (!ready) return

        val now = clockMillis()
        pruneExpiredAt(now)
        val wasEmpty = pendingExpireAtMillis.isEmpty()
        val establishingBaseline = !baselineEstablished
        baselineEstablished = true

        collectRevealKeys(displayItems).forEach { item ->
            val isNewKey = knownKeys.add(item.key)
            val isNewNativeStep = item.nativeStepId == null || knownNativeStepIds.add(item.nativeStepId)
            val isFreshCard = isNewKey && isNewNativeStep

            if (isFreshCard && item.animateEligible && (!establishingBaseline || item.explicitLive)) {
                pendingExpireAtMillis.putIfAbsent(item.key, now + PendingToolRevealExpireMillis)
            } else if (!item.animateEligible) {
                pendingExpireAtMillis.remove(item.key)
            }
        }
        if (wasEmpty && pendingExpireAtMillis.isNotEmpty()) {
            pendingWakeToken++
        }
    }

    /**
     * 一次性消费指定卡片的入场显现资格。仅当资格存在且未过期时返回 `true`。
     */
    fun consumeEntranceAnimation(revealKey: String): Boolean {
        if (revealKey.isBlank()) return false
        knownKeys.add(revealKey)
        val expireAt = pendingExpireAtMillis.remove(revealKey) ?: return false
        return expireAt > clockMillis()
    }

    internal fun consumeProcessEntranceAnimation(segmentKey: String): Boolean =
        consumeEntranceAnimation(processRevealKey(segmentKey))

    /** 清理已到期的离屏待播 key，防止用户后续滚动到底部时补播旧动画。 */
    internal fun pruneExpired() {
        pruneExpiredAt(clockMillis())
    }

    /** 计算距离下一条待播 key 过期还需等待的毫秒数；队列为空时返回 `null`。 */
    internal fun nextExpirationDelayMillis(): Long? {
        val now = clockMillis()
        pruneExpiredAt(now)
        val earliest = pendingExpireAtMillis.values.minOrNull() ?: return null
        return (earliest - now).coerceAtLeast(1L)
    }

    internal fun snapshotPendingKeys(): Set<String> {
        pruneExpired()
        return if (pendingExpireAtMillis.isEmpty()) emptySet() else pendingExpireAtMillis.keys.toSet()
    }

    private fun pruneExpiredAt(now: Long) {
        if (pendingExpireAtMillis.isEmpty()) return
        val iterator = pendingExpireAtMillis.entries.iterator()
        while (iterator.hasNext()) {
            if (iterator.next().value <= now) {
                iterator.remove()
            }
        }
    }

    private fun collectRevealKeys(displayItems: List<TimelineDisplayItem>): List<ObservedReveal> {
        val result = mutableListOf<ObservedReveal>()
        displayItems.forEach { item ->
            if (item is TimelineDisplayItem.Execution) {
                val run = item.run
                if (run.stepCount > 0) {
                    val origin = run.processOrigin
                    result += ObservedReveal(
                        key = processRevealKey(run.segmentKey),
                        animateEligible = when (origin) {
                            StreamPresentationOrigin.LIVE -> true
                            StreamPresentationOrigin.SNAPSHOT -> false
                            null -> run.isStreaming
                        },
                        explicitLive = origin == StreamPresentationOrigin.LIVE,
                    )
                }
                // 独立工具入口仍可查询工具级资格。过程卡展开时不消费子卡的资格。
                run.steps.forEach { step ->
                    if (step is ExecutionStep.ToolCall && step.hasVisibleCard) {
                        result += ObservedReveal(
                            key = step.stepKey,
                            animateEligible = !run.hasCompletedFinalAnswer && !step.isSnapshot,
                            nativeStepId = ToolCallPairing.normalizeCallId(step.nativeStepId),
                        )
                    }
                }
            }
        }
        return result
    }
}

private fun processRevealKey(segmentKey: String): String = "turn-process-summary:$segmentKey"

/** 统一计算直渲有序块内工具调用卡片的稳定入场追踪 key。 */
internal fun orderedToolCallRevealKey(
    entryKey: String,
    item: OrderedTimelineBlock.ToolCall,
    blockIndex: Int,
): String = item.nativeStepId?.let { "$entryKey:$it" } ?: "$entryKey#$blockIndex"

/** 当前时间线宿主注入的入场追踪器。 */
val LocalToolCardRevealTracker = staticCompositionLocalOf<ToolCardRevealTracker?> { null }

/**
 * 记住并同步当前会话的 [ToolCardRevealTracker]，切换 [threadId] 时重建基线。
 *
 * 仅在 [displayItems] 或 [ready] 实际变化时执行同步遍历，并按单 key 独立到期时间戳清理离屏待播资格。
 */
@Composable
fun rememberToolCardRevealTracker(
    threadId: String?,
    displayItems: List<TimelineDisplayItem>,
    ready: Boolean = true,
): ToolCardRevealTracker {
    val tracker = remember(threadId) { ToolCardRevealTracker() }
    remember(tracker, displayItems, ready) {
        tracker.sync(displayItems = displayItems, ready = ready)
    }
    val wakeToken = tracker.pendingWakeToken
    LaunchedEffect(tracker, wakeToken) {
        if (wakeToken == 0) return@LaunchedEffect
        while (true) {
            val waitMillis = tracker.nextExpirationDelayMillis() ?: break
            delay(waitMillis)
            tracker.pruneExpired()
        }
    }
    return tracker
}
